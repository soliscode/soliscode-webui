/**
 * SolisChart: the `chart` view type (components/frontend/charts.md). A thin React wrapper around
 * Apache ECharts that owns the instance lifecycle, binds series to a {@link PanelStore}'s columns,
 * streams updates per frame off the React tree, derives its theme from the token system, and resizes
 * with its Dockview panel. React renders only the container div; all high-rate work runs in a single
 * mount effect (no re-render per tick).
 *
 * ECharts is tree-shaken: `echarts/core` plus the used charts (line/bar/gauge/pie), components
 * (grid/tooltip/dataZoom/legend), and the canvas renderer — registered once at module load.
 */
import { deriveEChartsTheme, type TokenMap } from '@soliscode/theme';
import type { PanelRow, PanelStore } from '@soliscode/connection';
import {
  BarChart,
  GaugeChart,
  HeatmapChart,
  LineChart,
  PieChart,
  ScatterChart,
} from 'echarts/charts';
import {
  DataZoomComponent,
  GraphicComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
  VisualMapContinuousComponent,
} from 'echarts/components';
import * as echarts from 'echarts/core';
import type { EChartsType } from 'echarts/core';
import { CanvasRenderer } from 'echarts/renderers';
import type { ReactElement } from 'react';
import { useEffect, useRef } from 'react';

import type { ChartViewConfig } from './chart-config.js';
import {
  buildChartOption,
  buildSeries,
  GAUGE_SERIES_ID,
  GAUGE_UNLABELLED_CENTER,
  gaugeLabelPatch,
  gaugeLabelWidth,
  HEATMAP_NO_DATA_ID,
  HEATMAP_SERIES_ID,
  HISTOGRAM_NO_DATA_ID,
  HISTOGRAM_SERIES_ID,
  PIE_SERIES_ID,
  type ChartSeriesOption,
} from './chart-options.js';
import {
  createFlushScheduler,
  createGaugeFeed,
  createHeatmapFeed,
  createHistogramFeed,
  createPieFeed,
  createScatterFeed,
  createSeriesFeeds,
  createSeriesKeyController,
  type FlushScheduler,
  type GaugeLabelSource,
  type Raf,
  type SeriesInstance,
  type SeriesFeed,
  type SeriesKeyController,
} from './chart-stream.js';

echarts.use([
  LineChart,
  BarChart,
  // The gauge (#123) + pie (#124): bundle-size line items every app pays (components/charts.md).
  GaugeChart,
  PieChart,
  // Scatter (#280) and the histogram's no-data text: bundle-size line items every app pays.
  ScatterChart,
  GraphicComponent,
  // The heatmap (#126) and its colour key: bundle-size line items every app pays.
  HeatmapChart,
  VisualMapContinuousComponent,
  GridComponent,
  TooltipComponent,
  DataZoomComponent,
  LegendComponent,
  CanvasRenderer,
]);

/**
 * The T30 note's reporter (features/charts.md, #280): `shown` of the store's `total` rows, and the
 * not-drawn counts SUMMED across the feeds (one note per chart, however many series). Calls
 * `onRowNote` only when the note changes — with `undefined` once the drawing is the whole population
 * again — so a chart that repaints every frame does not re-render the shell every frame.
 */
export function createRowNoteReporter(
  store: Pick<PanelStore, 'size' | 'total'>,
  feeds: readonly Pick<SeriesFeed, 'notDrawn'>[],
  kind: ChartRowNote['kind'],
  onRowNote: (note: ChartRowNote | undefined) => void
): () => void {
  let last = '';
  return () => {
    const shown = store.size();
    const total = Math.max(shown, store.total());
    const notDrawn = feeds.reduce((sum, feed) => sum + (feed.notDrawn?.() ?? 0), 0);
    const note: ChartRowNote | undefined =
      total > shown || notDrawn > 0 ? { kind, shown, total, notDrawn } : undefined;
    const key = JSON.stringify(note ?? null);
    if (key !== last) {
      last = key;
      onRowNote(note);
    }
  };
}

/**
 * The T30 note's kind for a chart type, or undefined for a type that draws no population (features/
 * charts.md T30): scatter counts points, histogram values, heatmap rows (heatmap.md T31).
 */
export function rowNoteKind(chartType: string): ChartRowNote['kind'] | undefined {
  switch (chartType) {
    case 'scatter':
      return 'points';
    case 'histogram':
      return 'values';
    case 'heatmap':
      return 'rows';
    default:
      return undefined;
  }
}

/**
 * The chart's T30 note reporter: a real one for a type that draws a population and has a callback to
 * report to, else a no-op. The mount's ONLY note gate, kept pure so a test pins it per type.
 */
export function noteReporterFor(
  chartType: string,
  store: Pick<PanelStore, 'size' | 'total'>,
  feeds: readonly Pick<SeriesFeed, 'notDrawn'>[],
  onRowNote: ((note: ChartRowNote | undefined) => void) | undefined
): () => void {
  const kind = rowNoteKind(chartType);
  return onRowNote !== undefined && kind !== undefined
    ? createRowNoteReporter(store, feeds, kind, onRowNote)
    : (): void => undefined;
}

/** The registered name of the token-derived ECharts theme (charts.md §Theming). */
const ACTIVE_THEME = 'sc-active';

/**
 * The theme surface the chart needs: the concrete-resolved token map (ECharts can't read `var()`,
 * theme-engine.md) and a change subscription. `ThemeEngine` from `@soliscode/theme` satisfies it.
 */
export interface ChartThemeSource {
  tokens(): Readonly<TokenMap>;
  onChange(listener: () => void): () => void;
}

/** The subset of the shell's panel host the chart uses to persist zoom / hidden-series view state. */
export interface ChartPanelHost {
  readonly initialViewState: unknown;
  setViewState(state: unknown): void;
}

/**
 * Live panel visibility (layout-manager.md `PanelHostProps.visibility`). When provided, the chart pauses
 * painting while its panel is hidden and catches up on re-show (charts.md). The layout's `PanelVisibility`
 * satisfies it structurally; omit it to always paint (standalone use / tests).
 */
export interface ChartVisibility {
  readonly visible: boolean;
  onChange(listener: (visible: boolean) => void): () => void;
}

/** Persisted chart view state (charts.md): the dataZoom window and which series are HIDDEN. */
export interface ChartViewState {
  /**
   * The user's explicit zoom. `startValue`/`endValue` are ABSOLUTE axis values (T23/#137): a
   * percentage means a different window as the data grows, and a different one again the instant an
   * active range changes the extent — so clearing a range would make the view jump. `start`/`end`
   * percentages are still READ (legacy state keeps working) and are used when the absolute pair is
   * unavailable.
   */
  zoom?: { start: number; end: number; startValue?: number; endValue?: number };
  /**
   * The x-axis range the chart is showing (T22/T23, #137), as the declared SPAN — never a computed
   * min/max, which would be meaningless a minute later. Tri-state on purpose:
   * `undefined` ⇒ use the metadata default; a number ⇒ this span; `null` ⇒ the user zoomed away
   * from the range and wants no range at all.
   */
  rangeSpan?: number | null;
  /**
   * Series the user explicitly toggled OFF (#111). A HIDDEN-list, deliberately: the original
   * `visibleSeries` allowlist hid every series NOT on it, so a list captured against a transient
   * or re-pointed legend (a theme-switch rebuild at mount; a linking resubscribe swapping the
   * key set) permanently bricked the chart — every future series was "not on the list".
   * Unknown/new series now default VISIBLE. Captures intersect the CURRENT series names, so a
   * hidden series that is temporarily evicted loses its entry on the next capture (it returns
   * visible) — the accepted trade against a stale entry hiding a returning series forever.
   */
  hiddenSeries?: string[];
}

/** Parse opaque persisted view state into a {@link ChartViewState}, ignoring anything malformed. */
export function parseChartViewState(raw: unknown): ChartViewState {
  if (typeof raw !== 'object' || raw === null) {
    return {};
  }
  const obj = raw as Record<string, unknown>;
  const state: ChartViewState = {};
  const zoom = obj['zoom'];
  if (typeof zoom === 'object' && zoom !== null) {
    const z = zoom as Record<string, unknown>;
    if (typeof z['start'] === 'number' && typeof z['end'] === 'number') {
      state.zoom = {
        start: z['start'],
        end: z['end'],
        ...(typeof z['startValue'] === 'number' && typeof z['endValue'] === 'number'
          ? { startValue: z['startValue'], endValue: z['endValue'] }
          : {}),
      };
    }
  }
  const range = obj['rangeSpan'];
  if (range === null || (typeof range === 'number' && Number.isFinite(range) && range > 0)) {
    state.rangeSpan = range;
  }
  const hidden = obj['hiddenSeries'];
  if (Array.isArray(hidden) && hidden.every((v): v is string => typeof v === 'string')) {
    state.hiddenSeries = hidden;
  }
  // A legacy `visibleSeries` ALLOWLIST is deliberately DROPPED (not migrated): its semantics hid
  // every series not on the list — exactly the poisoned state this parse heals (#111) — and the
  // list cannot distinguish "user hid these" from "captured against a transient legend".
  return state;
}

export interface SolisChartProps {
  /**
   * The per-panel row model this chart binds its series to. SolisChart manages the store's feed
   * lifecycle: the seriesKey fan-out evicts individual feeds via the per-feed handle, and the chart
   * disposes the whole store on unmount. Pass a **dedicated** store and do not register your own
   * `onChange` on it (it would be cleared on unmount); the caller still owns the connection
   * subscription that feeds the store its deltas.
   */
  store: PanelStore;
  /** The normalized chart view config (stable across renders — drives a full re-init when changed). */
  config: ChartViewConfig;
  /** Token-derived theme + change events; omit to render with ECharts' default theme. */
  theme?: ChartThemeSource;
  /** Persists zoom / hidden-series view state across sessions (the shell's panel host). */
  host?: ChartPanelHost;
  /** Live panel visibility; when hidden the chart pauses painting (keep-alive). Omit to always paint. */
  visibility?: ChartVisibility;
  /** Extra class on the container (always carries `sc-chart`). */
  className?: string;
  /**
   * The region's NAME + a claim on drawing it (#132). A self-labelling type (today: gauge) draws
   * the name on its canvas and CLAIMS it, which is what puts the framework's caption band into
   * accessible-name-only mode; releasing the claim (error/placeholder, unmount) gives the visible
   * band back, so a region never goes anonymous.
   */
  regionLabel?: RegionLabel;
  /**
   * A live source of harvested history rows per `seriesKey` value (#136) — a one-shot backfill the
   * caller fetches from the bound table's history source. Read at controller-build time and re-read
   * on change (the {@link RegionLabel} thunk pattern), never captured: a chart that re-inits (config
   * or theme change) rebuilds its feeds and re-seeds from the same source, and a backfill that lands
   * after mount seeds the feeds already built.
   */
  history?: ChartHistorySource;
  /**
   * The shell's range control (features/charts.md T24, #137). The CHART owns the range state — it is
   * where a zoom clears it and where view state is persisted — so this is a bridge, not a value: the
   * chart binds its setter on mount and reports the active span whenever it changes. Give it a
   * STABLE identity (it sits in the mount effect's dependencies); a fresh object per render would
   * re-init the chart on every paint.
   */
  rangeBridge?: ChartRangeBridge;
  /**
   * The T30 note (features/charts.md, #280): called for a scatter or histogram whenever the drawing
   * stops or starts being the whole population, with `undefined` when it is the whole population.
   * Called only when a count changes, never per frame. Give it a STABLE identity, like
   * {@link rangeBridge}.
   */
  onRowNote?: (note: ChartRowNote | undefined) => void;
  /** Injected in tests; defaults to `requestAnimationFrame`. */
  raf?: Raf;
}

/**
 * What a row-window chart (scatter, histogram, heatmap) did not draw (features/charts.md T30): `shown` of
 * the `total` rows in the population, and `notDrawn` points (scatter: row × series), values (histogram)
 * or rows (heatmap: no coordinate, no finite value, or a cell already taken — heatmap.md T31).
 */
export interface ChartRowNote {
  kind: 'points' | 'values' | 'rows';
  shown: number;
  total: number;
  notDrawn: number;
}

/**
 * The two-way seam between a chart and the shell-rendered range control (T24/#137). The chart calls
 * {@link bind} on mount (and with `undefined` on unmount, so a click on a torn-down chart is a
 * no-op) and {@link report} whenever the active span changes — on selection, and when a user zoom
 * clears the range. `null` means "no active range" (the control's "All").
 */
export interface ChartRangeBridge {
  bind(select: ((span: number | null) => void) | undefined): void;
  report(active: number | null): void;
}

/** The live history backfill a chart reads (#136); see {@link SolisChartProps.history}. */
export interface ChartHistorySource {
  get(): ReadonlyMap<string, readonly PanelRow[]>;
  onChange(cb: () => void): () => void;
}

/** The chart's view of the shell's `RegionLabelAccessor` (layout-manager.md §PanelHostProps). */
export interface RegionLabel {
  get(): string | undefined;
  onChange(repaint: () => void): () => void;
  claim(): () => void;
}

const defaultRaf: Raf = (cb) => {
  if (typeof requestAnimationFrame === 'function') {
    requestAnimationFrame(() => {
      cb();
    });
  } else {
    setTimeout(cb, 16);
  }
};

/** The legend item names ECharts resolved for the current option (its declared series). */
function legendNames(chart: EChartsType): string[] {
  // getOption() returns a normalized option whose component blocks are arrays; the chart's own types
  // don't narrow to this shape, so read it through an explicit projection.
  const option = chart.getOption() as unknown as { legend?: { data?: string[] }[] };
  return option.legend?.[0]?.data ?? [];
}

/**
 * The current dataZoom window. Percentages always; ABSOLUTE axis values too when ECharts resolved
 * them (T23/#137) — those are what survive a change in the data extent, so they are preferred on
 * restore and the percentages are the fallback for state saved before this existed.
 */
function readZoom(chart: EChartsType): ChartViewState['zoom'] {
  const option = chart.getOption() as unknown as {
    dataZoom?: { start?: number; end?: number; startValue?: number; endValue?: number }[];
  };
  const dz = option.dataZoom?.[0];
  if (dz === undefined || typeof dz.start !== 'number' || typeof dz.end !== 'number') {
    return undefined;
  }
  return {
    start: dz.start,
    end: dz.end,
    ...(typeof dz.startValue === 'number' && typeof dz.endValue === 'number'
      ? { startValue: dz.startValue, endValue: dz.endValue }
      : {}),
  };
}

/**
 * The range the chart should be showing (features/charts.md T22/T23, #137). Tri-state, and the
 * middle state is the whole point: `undefined` in view state means "never chosen, use the metadata
 * default", while `null` means the user zoomed AWAY from the range and must not have it handed back
 * on the next mount.
 */
export function activeRangeSpan(
  saved: number | null | undefined,
  declared: number | undefined
): number | undefined {
  return saved === undefined ? declared : (saved ?? undefined);
}

/**
 * The absolute clip a trailing range resolves to, anchored CHART-WIDE at the newest x across every
 * series (T23) — never per series. Anchoring per series would let a STALLED series draw its own
 * trailing window at its own old x while the axis spanned the union of both, which is "the last 5
 * minutes" of nothing. Undefined when there is no range, or no data to anchor on yet.
 */
export function resolveRangeClip(
  span: number | undefined,
  newestPerSeries: readonly (number | undefined)[]
): { min: number; max: number } | undefined {
  if (span === undefined) {
    return undefined;
  }
  let newest: number | undefined;
  for (const x of newestPerSeries) {
    if (x !== undefined && (newest === undefined || x > newest)) {
      newest = x;
    }
  }
  return newest === undefined ? undefined : { min: newest - span, max: newest };
}

/** The option shape {@link hiddenFromOption} inspects (a getOption() subset; exported for tests). */
export interface LegendOptionView {
  legend?: { selected?: Record<string, boolean> }[];
  series?: { id?: string; name?: string }[];
}

/**
 * The series names currently toggled OFF, restricted to the CURRENT series names (#111): a stale
 * off-entry for a departed series must not persist forever. The name source is the SERIES list,
 * not `legend.data` — the fan-out (`seriesKey`) legend auto-derives its names and ECharts never
 * writes them back into the option, so `legend.data` is empty exactly where the demo's charts
 * live (review of !303). Undefined when the selection map is unset (nothing ever toggled) OR
 * when no series currently exist — a transient legend (mid-repoint, pre-snapshot) can say
 * nothing about the user's intent, and `undefined` is the callers' "don't overwrite" signal.
 */
export function hiddenFromOption(option: LegendOptionView): string[] | undefined {
  const selected = option.legend?.[0]?.selected;
  if (selected === undefined) {
    return undefined;
  }
  const names = new Set(
    (option.series ?? []).map((s) => s.name ?? s.id ?? '').filter((n) => n !== '')
  );
  if (names.size === 0) {
    return undefined;
  }
  return Object.keys(selected).filter((name) => selected[name] === false && names.has(name));
}

function readHidden(chart: EChartsType): string[] | undefined {
  return hiddenFromOption(chart.getOption() as unknown as LegendOptionView);
}

/**
 * The chart view. Mounts ECharts into a container div, streams the store's series buffers into it one
 * `setOption` per frame, re-inits on theme change (ECharts themes are init-time), and resizes with the
 * panel. Returns a container the panel sizes; everything else lives in the mount effect.
 */
export function SolisChart({
  store,
  config,
  theme,
  host,
  visibility,
  className,
  regionLabel,
  history,
  rangeBridge,
  onRowNote,
  raf,
}: SolisChartProps): ReactElement {
  const containerRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    const el = containerRef.current;
    if (el === null) {
      return undefined;
    }
    const schedule = raf ?? defaultRaf;
    // Live visibility: when the panel is hidden the chart pauses painting (keep-alive) — buffers keep
    // accumulating via the store.series feeds, and for a seriesKey view reconcile still runs so late
    // keys are captured; only the flush (paint) is gated. Absent ⇒ always visible.
    const isVisible = (): boolean => visibility === undefined || visibility.visible;
    // A `seriesKey` view fans series out dynamically (one per distinct key value, append-mode LTTB);
    // otherwise the declared series are static. The controller's feed array IS the scheduler's feed
    // array — it grows as keys appear and the scheduler iterates it live.
    // A non-cartesian gauge (#123) mounts its single-value feed; cartesian configs build series
    // feeds (which dereference xAxis.column) or the seriesKey fan-out controller as before.
    // requestPaintRef is DECLARED BEFORE the feeds that close over it — the bundled output's
    // declaration order is load-bearing (a later declaration TDZ'd in the built dist).
    let requestPaintRef: () => void = () => undefined;
    // Branch on the TYPE, not the binding (review): a gauge with a missing/dropped binding gets
    // NO feeds (an awaiting dial) — it must never fall into the cartesian machinery, whose
    // per-series builder throws on an unknown type.
    const isGauge = config.chartType === 'gauge';
    const isPie = config.chartType === 'pie';
    const isHistogram = config.chartType === 'histogram';
    const isScatter = config.chartType === 'scatter';
    const isHeatmap = config.chartType === 'heatmap';
    const isNonCartesian = isGauge || isPie || isHistogram || isHeatmap;
    const gaugeBinding = isGauge ? config.gauge : undefined;
    const pieBinding = isPie ? config.pie : undefined;
    const histogramBinding = isHistogram ? config.histogram : undefined;
    const heatmapBinding = isHeatmap ? config.heatmap : undefined;
    const controller: SeriesKeyController | null =
      !isNonCartesian && config.seriesKey !== undefined && config.seriesKey !== ''
        ? createSeriesKeyController(store, config)
        : null;
    // The dial DRAWS the region's name (#132) — it is the label's live source, re-read on every
    // render rather than captured, so a rename lands without rebuilding the feed. The truncation
    // bound comes from the dial's own geometry, which is why the feed needs the rendered box.
    const gaugeLabel: GaugeLabelSource | undefined =
      isGauge && regionLabel !== undefined
        ? {
            get: () => regionLabel.get(),
            widthFor: (widthPx, heightPx) =>
              gaugeLabelWidth(config.titlePosition, widthPx, heightPx),
          }
        : undefined;
    const feeds = isNonCartesian
      ? gaugeBinding !== undefined
        ? [
            createGaugeFeed(
              store,
              gaugeBinding,
              GAUGE_SERIES_ID,
              () => {
                requestPaintRef();
              },
              gaugeLabel
            ),
          ]
        : pieBinding !== undefined
          ? [
              createPieFeed(
                store,
                pieBinding,
                PIE_SERIES_ID,
                // A THUNK, not a snapshot: the feed re-reads the ramp on setWindow, and build()
                // (which a theme switch re-runs) calls setWindow — so held slice positions
                // re-color to the fresh theme's ramp instead of going stale (review).
                () => (theme !== undefined ? deriveEChartsTheme(theme.tokens()).color : []),
                () => {
                  requestPaintRef();
                }
              ),
            ]
          : histogramBinding !== undefined
            ? [
                createHistogramFeed(
                  store,
                  histogramBinding,
                  HISTOGRAM_SERIES_ID,
                  HISTOGRAM_NO_DATA_ID,
                  () =>
                    theme !== undefined
                      ? deriveEChartsTheme(theme.tokens()).textStyle.color
                      : undefined,
                  () => {
                    requestPaintRef();
                  }
                ),
              ]
            : heatmapBinding !== undefined
              ? [
                  createHeatmapFeed(
                    store,
                    heatmapBinding,
                    HEATMAP_SERIES_ID,
                    HEATMAP_NO_DATA_ID,
                    // A thunk, re-read on every paint, so a theme switch re-colours the ramp (T15).
                    () => {
                      const derived =
                        theme !== undefined ? deriveEChartsTheme(theme.tokens()) : undefined;
                      return {
                        text: derived?.textStyle.color,
                        hue: derived?.color[0] ?? '#3b82f6',
                      };
                    },
                    () => {
                      requestPaintRef();
                    }
                  ),
                ]
              : []
      : isScatter
        ? // Rows-as-points (T28): a third branch at mount, never the x-keyed static feeds or the fan-out.
          config.series.flatMap((template) => {
            const feed = createScatterFeed(
              store,
              template,
              template.id,
              {
                x: config.xAxis.column,
                xMicrosToMillis: config.xAxis.microsToMillis,
                label: config.scatter?.label,
              },
              () => {
                requestPaintRef();
              }
            );
            return feed === null ? [] : [feed];
          })
        : controller !== null
          ? controller.feeds
          : createSeriesFeeds(store, config);

    // The T30 note: only a row-window chart draws a population, so only it reports one. Recomputed on
    // every store change (the feeds' own listeners ran first: they registered earlier).
    const reportNote = noteReporterFor(config.chartType, store, feeds, onRowNote);
    const offNote = store.onChange(reportNote);
    reportNote();

    let chart: EChartsType | null = null;
    let scheduler: FlushScheduler | null = null;
    // The chart owns its view state in memory; the host persists it (replace-not-merge, charts.md).
    let viewState = parseChartViewState(host?.initialViewState);

    const persist = (): void => {
      host?.setViewState(viewState);
    };

    // Request one coalesced flush and surface a paint count on the container (a cheap observability hook
    // — it stays frozen while the panel is hidden, which the e2e asserts). Only called when visible.
    let paints = 0;
    const requestPaint = (): void => {
      paints += 1;
      el.dataset.scPaints = String(paints);
      scheduler?.request();
    };
    requestPaintRef = (): void => {
      if (isVisible()) {
        requestPaint();
      }
    };

    // The active range (T22/T23): the user's choice if they made one, else the metadata default.
    // `null` is a choice — "I zoomed away from the range" — so it must not fall back to the default.
    // A persisted selection the metadata no longer offers is IGNORED (T24): `ranges` can be
    // republished, and a saved span the control cannot show would strand it on an invisible state.
    const offered = config.xAxis.rangeSpans;
    const savedSpan =
      typeof viewState.rangeSpan === 'number' &&
      offered !== undefined &&
      !offered.includes(viewState.rangeSpan)
        ? undefined
        : viewState.rangeSpan;
    let activeSpan: number | undefined = activeRangeSpan(savedSpan, config.xAxis.rangeSpan);

    /**
     * Push the active range onto every feed as an absolute clip, anchored CHART-WIDE at the newest x
     * across series (T23). Per series, a stalled series would draw its own trailing window at its own
     * old x while the axis spanned the union — not "the last 5 minutes" of anything. `setClip` is
     * idempotent by value, so an idle chart does not repaint itself forever.
     */
    const applyRange = (): void => {
      const clip = resolveRangeClip(
        activeSpan,
        feeds.map((feed) => feed.newestX?.())
      );
      for (const feed of feeds) {
        feed.setClip?.(clip);
      }
    };

    // A PROGRAMMATIC dataZoom dispatch (restoring saved zoom at mount) fires the same event a user
    // gesture does. Without this guard every reload would read it as "the user zoomed" and clear the
    // range — the feature would work exactly once per panel (T23).
    let programmaticZoom = false;

    /**
     * Select a range (or `null` for "All") from the shell's control (T24). Zoom and range are
     * mutually exclusive, so this RESETS the live dataZoom as well as dropping the persisted one —
     * without that the chart stays visibly zoomed inside its new window. The reset rides the same
     * programmatic guard, or it would immediately look like a user zoom and clear the range again.
     */
    const selectRange = (span: number | null): void => {
      activeSpan = span ?? undefined;
      // setViewState REPLACES the stored object, so carry the rest of it across rather than
      // silently un-hiding every series the user turned off — while DROPPING the zoom, which a
      // range supersedes (T23).
      const next: ChartViewState = { ...viewState, rangeSpan: span };
      delete next.zoom;
      viewState = next;
      if (chart !== null && !isNonCartesian) {
        programmaticZoom = true;
        try {
          chart.dispatchAction({ type: 'dataZoom', start: 0, end: 100 });
        } finally {
          programmaticZoom = false;
        }
      }
      applyRange();
      rangeBridge?.report(span);
      requestPaintRef();
      persist();
    };

    const onZoom = (): void => {
      if (chart === null || programmaticZoom) {
        return;
      }
      const zoom = readZoom(chart);
      if (zoom !== undefined) {
        // Zoom is the more specific act and wins: it clears the range. Absolute zoom values mean the
        // view does NOT jump when the clip lifts and the full retention comes back.
        activeSpan = undefined;
        viewState = { ...viewState, zoom, rangeSpan: null };
        applyRange();
        rangeBridge?.report(null);
        requestPaintRef();
        persist();
      }
    };

    const onLegend = (): void => {
      if (chart === null) {
        return;
      }
      // A transient capture (no current series) yields undefined — never overwrite the user's
      // saved hidden set with it (a save at such an instant is how the old allowlist bricked
      // charts, #111).
      const hiddenSeries = readHidden(chart);
      if (hiddenSeries === undefined) {
        return;
      }
      viewState = { ...viewState, hiddenSeries };
      persist();
    };

    const seriesSkeletons = (instances: readonly SeriesInstance[]): ChartSeriesOption[] => {
      const out: ChartSeriesOption[] = [];
      for (const instance of instances) {
        const series = buildSeries(config.chartType, instance.template, {
          id: instance.id,
          name: instance.name,
        });
        if (series !== null) {
          out.push(series);
        }
      }
      return out;
    };

    // Re-apply the persisted HIDDEN set to the given instances, so a hidden key stays hidden
    // when it (re)appears. Unknown names default VISIBLE — hidden-list semantics (#111); the
    // legend auto-derives names for the seriesKey path.
    const applyHiddenSeries = (c: EChartsType, instances: readonly SeriesInstance[]): void => {
      const hidden = viewState.hiddenSeries;
      if (hidden === undefined || hidden.length === 0) {
        return;
      }
      const selected: Record<string, boolean> = {};
      for (const instance of instances) {
        selected[instance.name] = !hidden.includes(instance.name);
      }
      c.setOption({ legend: [{ selected }] });
    };

    // Register the ECharts series for newly-instantiated fan-out instances (skeleton with `type` — the
    // data flush only carries `{id,data}`, so the skeleton MUST precede it).
    const registerSeries = (c: EChartsType, instances: readonly SeriesInstance[]): void => {
      const newSeries = seriesSkeletons(instances);
      if (newSeries.length === 0) {
        return;
      }
      c.setOption({ series: newSeries }, { lazyUpdate: true });
      applyHiddenSeries(c, instances);
    };

    // Sync the ECharts series to the live fan-out set, REMOVING evicted ones (`replaceMerge` drops any
    // series id absent from the supplied list). `replaceMerge` resets the kept series' data, so
    // `controller.setWindow` re-windows every live feed — which marks them all dirty — and we flush
    // synchronously to re-supply in the same tick (no blank frame). It's a real paint, so it bumps the
    // `scPaints` counter like {@link requestPaint} (but flushes now rather than on the next frame).
    const syncLiveSeries = (c: EChartsType): void => {
      if (controller === null) {
        return;
      }
      const liveInstances = controller.instances();
      c.setOption({ series: seriesSkeletons(liveInstances) }, { replaceMerge: ['series'] });
      applyHiddenSeries(c, liveInstances);
      controller.setWindow(el.clientWidth);
      paints += 1;
      el.dataset.scPaints = String(paints);
      scheduler?.flush();
    };

    // The dial's label-dependent geometry (#132, gauge.md T20). Applied to the LIVE chart because
    // the option builder sees only `config`, while whether the region currently has a name is
    // runtime state: a title added or removed by a METADATA_UPDATE flips this mid-life, and the
    // unlabelled centre must come back when it does — otherwise the dial keeps a label's offset
    // with nothing in it.
    const applyGaugeGeometry = (c: EChartsType): void => {
      if (!isGauge || gaugeBinding === undefined) {
        return;
      }
      const named = gaugeLabel?.get() !== undefined;
      const geometry = named
        ? gaugeLabelPatch(config.titlePosition)
        : {
            center: GAUGE_UNLABELLED_CENTER,
            // Any offset: with no name the title text is EMPTY and nothing paints. This exists
            // only to undo a previously-applied labelled offset, which a merge cannot unset.
            title: { offsetCenter: [0, '20%'] as [number, string] },
          };
      c.setOption({ series: [{ id: GAUGE_SERIES_ID, ...geometry }] });
    };

    const build = (): void => {
      if (theme !== undefined) {
        echarts.registerTheme(ACTIVE_THEME, deriveEChartsTheme(theme.tokens()));
      }
      const c = echarts.init(el, theme !== undefined ? ACTIVE_THEME : null, { renderer: 'canvas' });
      // Debug seam (dev/e2e only — a page opts in by setting the flag BEFORE mount): exposes the
      // live instance for state inspection; the canvas renderer is otherwise a black box.
      if ((globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG === true) {
        (el as HTMLElement & { __scChart?: EChartsType }).__scChart = c;
      }
      c.setOption(buildChartOption(config));
      // The label-dependent half of the dial's geometry (#132): the builder emits the UNLABELLED
      // base because "does this region have a name" is runtime state it can't see, so the patch is
      // applied here — at build and again whenever the name appears or disappears.
      applyGaugeGeometry(c);
      const width = el.clientWidth;
      if (controller !== null) {
        // Width first so feeds created by reconcile size correctly. Reconcile the live set (add new
        // keys / evict departed ones in the data plane) THEN register the resulting live instances on
        // this fresh chart — so a theme re-init also drops any series evicted while it ran.
        controller.setWindow(width);
        controller.reconcile();
        registerSeries(c, controller.instances());
      } else {
        // Seed the first paint from rows already buffered when the static feeds were created.
        for (const feed of feeds) {
          feed.setWindow(width, el.clientHeight);
        }
      }
      // The controller path applies hiddenSeries per instance in registerSeries; restore it here
      // only for the static path (its series exist now after setOption(baseOption)).
      // Skipped for the gauge like the zoom dispatch below (#123 review): a dropped-binding
      // gauge still has gaugeBinding === undefined, and its option has no legend to select in.
      if (!isNonCartesian && controller === null && viewState.hiddenSeries !== undefined) {
        const hidden = viewState.hiddenSeries;
        const selected: Record<string, boolean> = {};
        for (const name of legendNames(c)) {
          selected[name] = !hidden.includes(name);
        }
        c.setOption({ legend: [{ selected }] });
      }
      // A reused view id's stale zoom must not dispatch against an option with no dataZoom (#123).
      if (!isNonCartesian && viewState.zoom !== undefined) {
        const saved = viewState.zoom;
        programmaticZoom = true;
        try {
          c.dispatchAction(
            saved.startValue !== undefined && saved.endValue !== undefined
              ? { type: 'dataZoom', startValue: saved.startValue, endValue: saved.endValue }
              : { type: 'dataZoom', start: saved.start, end: saved.end }
          );
        } finally {
          programmaticZoom = false;
        }
      }
      c.on('datazoom', onZoom);
      c.on('legendselectchanged', onLegend);
      chart = c;
      scheduler = createFlushScheduler(c, feeds, schedule);
      // Skip the initial paint when mounted/re-init while hidden (e.g. opened in a background tab);
      // onShow catches it up. The structural setup above (init + skeletons) still runs.
      if (isVisible()) {
        requestPaint();
      }
    };

    build();

    // The dial is now DRAWING the region's name, so claim it: the framework's caption band drops to
    // accessible-name-only for as long as this holds (#132). Only claimed when a gauge actually has
    // a binding to draw — a dropped-binding dial renders the awaiting state and leaves the visible
    // band alone, so the region is never anonymous.
    const releaseClaim =
      isGauge && gaugeBinding !== undefined && regionLabel !== undefined
        ? regionLabel.claim()
        : undefined;
    // A live rename (or a name appearing/disappearing) repaints through the shell's chrome set —
    // never the readopt path, which would re-init the chart over a word. setWindow re-reads the
    // name AND its width bound in one call, and the geometry patch follows the name's presence.
    const offLabel = regionLabel?.onChange(() => {
      if (chart !== null) {
        applyGaugeGeometry(chart);
      }
      for (const feed of feeds) {
        feed.setWindow(el.clientWidth, el.clientHeight);
      }
      if (isVisible()) {
        requestPaint();
      }
    });

    // Theme switch: ECharts themes are init-time, so capture state, dispose, and re-init (charts.md).
    const offTheme = theme?.onChange(() => {
      if (chart !== null) {
        delete (el as HTMLElement & { __scChart?: EChartsType }).__scChart; // stale after dispose
        const zoom = readZoom(chart);
        const hiddenSeries = readHidden(chart);
        // Only overwrite captured fields when present, so a seeded zoom/selection survives a
        // switch made while the chart is unzoomed / has no explicit selection. readHidden is
        // name-intersected, so a capture against a transient legend yields [] (nothing hidden)
        // — the exact moment the old allowlist capture bricked the chart (#111: the theme-switch
        // rebuild at mount was the poisoner).
        viewState = {
          ...viewState,
          ...(zoom !== undefined ? { zoom } : {}),
          ...(hiddenSeries !== undefined ? { hiddenSeries } : {}),
        };
        chart.dispose();
      }
      scheduler?.dispose();
      build();
    });

    // Each post-flush store notify (already rAF-coalesced) requests one chart flush. For a seriesKey
    // view, reconcile runs even while hidden — it creates the per-key feeds (so late keys keep
    // accumulating) AND evicts/disposes the feeds of keys whose row left the window (the data-plane
    // leak); registering/removing the ECharts series + the paint are gated on visibility (on re-show
    // `onShow` does a full live-set sync, so evictions while hidden are reconciled then).
    // The history backfill (#136): seed the fan-out now with whatever has been harvested, and re-seed
    // when a later harvest lands. `seedHistory` also RETAINS the rows, so a value whose series is
    // built on a later reconcile still gets its history — the fan-out discovers values lazily, so a
    // backfill routinely arrives before the series it belongs to exists.
    const seedFromHistory = (): void => {
      if (controller === null || history === undefined) {
        return;
      }
      controller.seedHistory(history.get());
      // Seeding moves the series' extent, so the range's anchor moves with it. Without this a
      // harvest that lands AFTER mount (the normal case — it is a round-trip) would paint
      // unclipped until some unrelated store change happened to re-anchor it.
      applyRange();
      requestPaintRef();
    };
    seedFromHistory();
    const offHistory = history?.onChange(seedFromHistory);
    // Unconditionally, not just via the seed: a static chart (and a seriesKey chart with no history
    // source) never enters `seedFromHistory` at all, so without this its already-loaded rows paint
    // UNCLIPPED until some later store notify happens to re-anchor them.
    applyRange();
    // Bind AFTER the range is resolved so the control's first paint shows the state the chart is
    // actually in, not the metadata default it may have overridden.
    rangeBridge?.bind(selectRange);
    rangeBridge?.report(activeSpan ?? null);

    const offData = store.onChange(() => {
      const visible = isVisible();
      if (controller !== null && chart !== null) {
        const { added, evicted } = controller.reconcile();
        // Re-anchor BEFORE anything reads render data (T23). `syncLiveSeries` re-supplies the
        // survivors immediately rather than waiting for the scheduled flush, so anchoring after it
        // would paint one frame against the PREVIOUS newest-x and then correct itself.
        applyRange();
        if (visible) {
          if (evicted.length > 0) {
            syncLiveSeries(chart); // remove the evicted series (and re-supply the survivors)
          } else {
            registerSeries(chart, added); // incremental add (the common growth path)
          }
        }
      } else {
        applyRange();
      }
      if (visible) {
        requestPaint();
      }
    });

    // Throttle the store to 1 Hz keep-alive while hidden, full rate while visible (data-layer.md).
    store.setKeepAlive(!isVisible());

    // On visibility change: (1) retune the store cadence — becoming visible flushes the store's pending
    // batch synchronously, which re-enters the data handler above (now visible) so the buffers are
    // current; then (2) on re-show catch up — re-measure (the panel may have resized while hidden) and
    // sync the ECharts series to the live set (adds keys + removes any series evicted while hidden),
    // which re-supplies data and paints.
    const offVisibility = visibility?.onChange((nowVisible) => {
      store.setKeepAlive(!nowVisible);
      if (!nowVisible || chart === null) {
        return;
      }
      chart.resize();
      if (controller !== null) {
        syncLiveSeries(chart);
      } else {
        const width = el.clientWidth;
        for (const feed of feeds) {
          // Height too: a gauge's label bound derives from the dial radius (min(w, h)), and this
          // is the path a panel opened in a BACKGROUND TAB takes on first show — mounted at 0×0.
          feed.setWindow(width, el.clientHeight);
        }
        requestPaint();
      }
    });

    // Panel/splitter resize: coalesce to a frame, resize the canvas, and re-window the buffers.
    let resizePending = false;
    const observer = new ResizeObserver(() => {
      if (resizePending) {
        return;
      }
      resizePending = true;
      schedule(() => {
        resizePending = false;
        // Skip resizing a hidden (0-size) panel — also guards a frame queued before the panel hid.
        if (chart === null || !isVisible()) {
          return;
        }
        chart.resize();
        const width = el.clientWidth;
        if (controller !== null) {
          controller.setWindow(width);
        } else {
          for (const feed of feeds) {
            feed.setWindow(width, el.clientHeight);
          }
        }
        requestPaint();
      });
    });
    observer.observe(el);

    return () => {
      observer.disconnect();
      offNote();
      // Unbind first: a click on a torn-down chart must be a no-op, not a call into a disposed
      // ECharts instance.
      rangeBridge?.bind(undefined);
      offData();
      if (offHistory !== undefined) {
        offHistory();
      }
      if (offVisibility !== undefined) {
        offVisibility();
      }
      if (offTheme !== undefined) {
        offTheme();
      }
      if (offLabel !== undefined) {
        offLabel();
      }
      // Release BEFORE teardown: the caption band must come back the moment this dial stops
      // drawing the name, or the region is left anonymous (#132).
      if (releaseClaim !== undefined) {
        releaseClaim();
      }
      scheduler?.dispose();
      chart?.dispose();
      // Null the refs so a resize frame queued before unmount no-ops via the `chart === null` guards
      // instead of calling resize() on the disposed instance — ResizeObserver.disconnect() does not
      // cancel an already-scheduled rAF.
      chart = null;
      scheduler = null;
      // SolisChart owns the store's feed lifecycle: PanelStore.series() registers a listener with no
      // per-feed unsubscribe, so dispose() is the only teardown (it also drops this effect's
      // onChange). The caller must give the chart a dedicated store and owns the subscription itself.
      store.dispose();
    };
  }, [store, config, theme, host, visibility, regionLabel, history, rangeBridge, onRowNote, raf]);

  return (
    <div
      ref={containerRef}
      className={className === undefined ? 'sc-chart' : `sc-chart ${className}`}
      style={{ width: '100%', height: '100%' }}
    />
  );
}
