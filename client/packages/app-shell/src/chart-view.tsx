/**
 * Mounts a `chart` panel: opens a subscription through the {@link ConnectionClient}, feeds its decoded
 * deltas into a {@link PanelStore}, and renders the React {@link SolisChart} over that store (ECharts
 * lives on the data plane, off React's render path — doc 05). Mirrors {@link mountFormView}'s React-root
 * ownership; returns a disposer the layout runs when the panel closes.
 *
 * The chart accumulates per-point history client-side in its SeriesBuffers, so the subscription windows
 * the table's *keys* (rows), not the point history — a bounded viewport regardless of `historyDepth`.
 */
import {
  ChartRangeControl,
  ChartRowNoteBand,
  SolisChart,
  formatRangeLabel,
  serializeFilter,
  type ChartRangeBridge,
  type ChartRangeOption,
  type ChartRowNote,
  type ChartThemeSource,
  type ChartViewConfig,
  type ChartVisibility,
  type RegionLabel,
} from '@soliscode/components';
import {
  DECIMAL_COLUMN_TYPE,
  INT64_COLUMN_TYPE,
  PanelStore,
  TIMESTAMP_COLUMN_TYPE,
  type ConnectionClient,
  type DecodedDelta,
  type FrameScheduler,
  type SubscribeSpec,
  type SubscribedInfo,
} from '@soliscode/connection';
import { createRoot } from 'react-dom/client';

import { backfillRowCount, createChartHistoryHarvest } from './chart-history.js';
import type { ViewModel } from './interpreter.js';
import type { MountedView, PanelHost, ViewAdoptResult } from './panel-host.js';

/** Per-key series cap when a `seriesKey` view doesn't set one (the T10 fan-out bound). */
const DEFAULT_SERIES_CAP = 64;
/** Default conflation cadence for a chart subscription (charts.md T7). */
const DEFAULT_CHART_CADENCE_MS = 100;

/** The chart types over a table's current rows, which take the T30 note band (features/charts.md). */
const ROW_WINDOW_TYPES: ReadonlySet<string> = new Set(['scatter', 'histogram', 'heatmap']);

/**
 * The part of a view that the history harvest's rows are shaped by (#136): the resolved history
 * binding plus the chart column names the rows are projected into. A readopt that changes any of it
 * invalidates rows already harvested, so the mount asks for a reload instead of adopting.
 */
function harvestShape(view: ViewModel): string {
  const history = view.chartHistory;
  if (history === undefined) {
    return ''; // no backfill either way — an ordinary config change is unaffected by any of this
  }
  const config = view.chartConfig;
  return JSON.stringify([
    history,
    config?.xAxis.column ?? null,
    config?.series.map((s) => s.column) ?? null,
  ]);
}

/**
 * The SUBSCRIBE spec for a chart view (pure). The viewport bounds source rows, not the point history —
 * the chart accumulates that client-side in its SeriesBuffers. A chart with no `seriesKey` plots a
 * single source row's column(s) over time, so it windows ONE row: `update`-mode points then render in
 * chronological (x-monotonic) order, a clean line. A `seriesKey` view fans one row per key into its own
 * series (T10, issue #22), so it windows `seriesCap` rows.
 */
export function buildChartSubscribeSpec(tableRef: string, config: ChartViewConfig): SubscribeSpec {
  if (config.gauge !== undefined) {
    // The gauge's SERVER-FILTERED one-row window (#123, the design-review blocker): keyFilter is a
    // client-side store option, and an unfiltered [0,0] window is the first row in record-key
    // order — for the demo cpu table that is cpu0, never 'total'. The membership filter on the
    // single declared key column makes the window the bound row itself.
    return {
      tableRef,
      first: 0,
      last: 0,
      cadenceMs: config.updateCadenceMs ?? DEFAULT_CHART_CADENCE_MS,
      filter: serializeFilter({
        clauses: [{ column: config.gauge.keyColumn, op: 'eq', values: [config.gauge.keyValue] }],
      }),
    };
  }
  if (config.pie !== undefined) {
    // The pie's server-SORTED top-N window (#124, T18): membership IS the ranking — sorted by
    // the value column descending, windowed to `limit` rows. No filter: a link filter overlay
    // legitimately scopes the population (unlike the gauge, whose filter IS the binding).
    return {
      tableRef,
      first: 0,
      last: Math.max(0, config.pie.limit - 1),
      sort: [{ column: config.pie.value, dir: 'desc' }],
      cadenceMs: config.updateCadenceMs ?? DEFAULT_CHART_CADENCE_MS,
    };
  }
  if (config.chartType === 'heatmap') {
    // The heatmap's row window is SORTED by its x column, descending (heatmap.md T31): a population
    // larger than the window loses whole x columns at one end — for a time x, the oldest — rather
    // than cells scattered through the matrix. The sort joins the readopt identity by value, as the
    // pie's does. A heatmap whose binding was dropped gets the default unsorted window and no-data.
    const heatmap = config.heatmap;
    return {
      tableRef,
      first: 0,
      last: Math.max(0, (heatmap?.limit ?? 1000) - 1),
      ...(heatmap !== undefined ? { sort: [{ column: heatmap.x, dir: 'desc' as const }] } : {}),
      cadenceMs: config.updateCadenceMs ?? DEFAULT_CHART_CADENCE_MS,
    };
  }
  const rowWindow = config.scatter?.limit ?? config.histogram?.limit;
  if (config.chartType === 'scatter' || config.chartType === 'histogram') {
    // The T30 row window (#280): the CURRENT rows, a population rather than a ranking, so no sort —
    // record-key order — and no filter (a link overlay may add one: it scopes the population). A
    // histogram whose binding was dropped still gets the default window; it draws the no-data state.
    return {
      tableRef,
      first: 0,
      last: Math.max(0, (rowWindow ?? 1000) - 1),
      cadenceMs: config.updateCadenceMs ?? DEFAULT_CHART_CADENCE_MS,
    };
  }
  const rows = config.seriesKey !== undefined ? (config.seriesCap ?? DEFAULT_SERIES_CAP) : 1;
  return {
    tableRef,
    first: 0,
    last: Math.max(0, rows - 1),
    cadenceMs: config.updateCadenceMs ?? DEFAULT_CHART_CADENCE_MS,
  };
}

/**
 * Mounts a chart view into `container` and returns a disposer. A view missing its chart config or bound
 * table renders a placeholder (never throws into the dock tree). A terminal subscription reject replaces
 * the chart with its reason, mirroring the table view.
 */
export function mountChartView(
  container: HTMLElement,
  view: ViewModel,
  connection: ConnectionClient,
  theme: ChartThemeSource,
  frames: FrameScheduler,
  host?: PanelHost,
  visibility?: ChartVisibility,
  regionLabel?: RegionLabel
): MountedView {
  const config = view.chartConfig;
  if (config === undefined || view.table === undefined) {
    container.textContent = `Chart view "${view.title ?? view.id}" is missing its chart configuration or a bound table.`;
    return { dispose: () => {} };
  }
  if (config.unsupportedChartType !== undefined) {
    // The explicit unsupported-type placeholder (#123): a chartType this bundle doesn't know —
    // the legal N±1 skew case (new metadata, older bundle; ADR-0015) — NAMES the type instead of
    // the old silent default-to-line (which drew an empty cartesian chart for a gauge config).
    container.replaceChildren();
    const placeholder = document.createElement('div');
    placeholder.className = 'sc-chart-unsupported';
    placeholder.setAttribute('role', 'note');
    // Candlestick is not unknown, it MOVED (ADR-0045 D9): point the author at its new home.
    placeholder.textContent =
      config.unsupportedChartType === 'candlestick'
        ? 'Candlestick moved to the finance pack: use the view type finance.candlestick.'
        : `Chart type "${config.unsupportedChartType}" is not supported by this client version.`;
    container.appendChild(placeholder);
    return { dispose: () => {} };
  }
  const tableRef = view.table;
  // A chart has TWO per-frame tasks on the shared window FrameScheduler: the store flush and the chart
  // paint. They register as two stable members regardless of seriesKey fan-out (feeds churn inside the
  // one store, never as scheduler members). Under load they may land in different cohorts, so the paint
  // can trail the store flush by ≤1 frame — invisible, the data is already buffered.
  const storeFrame = frames.member();
  const paintFrame = frames.member();
  const store = new PanelStore(storeFrame.raf);
  const subscribeSpec = buildChartSubscribeSpec(tableRef, config);
  const channel = connection.subscribe(subscribeSpec);
  // The newest x the LIVE subscription has delivered, in WIRE units. It anchors the history window
  // (T25): the chart is already subscribed to the current-value table, so the server's own latest
  // sample is available and no clock-skew assumption is needed. Read from the deltas rather than the
  // store because the store applies on a frame boundary and the first harvest wants this now.
  let anchorWireX: number | undefined;
  const noteAnchor = (delta: DecodedDelta): void => {
    const column = liveConfig.xAxis.column;
    for (const row of [...delta.upserts, ...delta.patches]) {
      const raw = row.fields[column];
      const value = typeof raw === 'number' ? raw : Number(raw);
      if (
        raw !== undefined &&
        Number.isFinite(value) &&
        (anchorWireX === undefined || value > anchorWireX)
      ) {
        anchorWireX = value;
      }
    }
  };
  const offDelta = channel.onDelta((delta) => {
    store.applyDelta(delta);
    noteAnchor(delta);
    maybeHarvest();
  });
  // GAP / re-snapshot (data-layer.md): the worker is re-SUBSCRIBING after a gap → arm the store for an
  // atomic epoch swap; the swap commits on the following SUBSCRIBED echo. This drops the chart's old
  // series points (no mixed-epoch series, charts.md) — the seriesKey fan-out then reconciles on the next
  // notify (departed keys evicted, new keys added).
  const offResnapshot = channel.onResnapshot(() => {
    store.beginResnapshot();
    // The anchor belongs to the epoch being replaced: a source restart resets history entirely, so
    // windowing the new read against the old epoch's newest sample would ask for the wrong span.
    anchorWireX = undefined;
  });
  // The history backfill (#136). Started on every SUBSCRIBED, not just the first: a gap re-snapshot
  // clears every series buffer by design (no mixed-epoch series), so history is re-read for the new
  // epoch rather than replayed from a stale cache. `undefined` when the bound table has no provable
  // history source — the chart then accrues its points live, exactly as before.
  const historyHarvest =
    view.chartHistory === undefined
      ? undefined
      : createChartHistoryHarvest(
          connection,
          config,
          view.chartHistory,
          backfillRowCount(config, DEFAULT_SERIES_CAP)
        );
  // The live subscription's current membership filter — the chart's SCOPE. The history read must
  // use the same one, or a link-overlaid chart seeds every other scope's past under its own
  // seriesKey values.
  let liveFilter = subscribeSpec.filter;
  // The T24 range control (#137). The chart owns the range state; this is the stable two-way bridge
  // it binds into. `select` is undefined until the chart mounts (and again after it tears down), so
  // a click that races either edge is a no-op rather than a call into a disposed ECharts instance.
  //
  // Gated on the chart being CARTESIAN, not merely on the spans parsing: the publish validator
  // returns before the axis rules for gauge/pie (they replace `xAxis` entirely), so such a document
  // can legally carry `xAxis.ranges` — and a range control over a dial or a pie would do nothing.
  const rangeOptionsFor = (viewConfig: ChartViewConfig): ChartRangeOption[] => {
    const spans = viewConfig.xAxis.rangeSpans;
    // Scatter and histogram (#280) plot current rows: a trailing window has no meaning for them, and
    // the interpreter already drops their spans; the type check holds even if it did not.
    const noRange = ['gauge', 'pie', 'scatter', 'histogram', 'heatmap'];
    if (spans === undefined || noRange.includes(viewConfig.chartType)) {
      return [];
    }
    return [
      ...spans.map((span) => ({ span, label: formatRangeLabel(span) })),
      // "All" is what makes a range a CHOICE: without it, picking one leaves no way back to the
      // whole retained series except a zoom, which means something else entirely (T23).
      { span: null, label: 'All' },
    ];
  };
  let rangeOptions: ChartRangeOption[] = rangeOptionsFor(config);
  // The T30 note (#280), reported by the chart for a scatter or histogram; a STABLE callback, since it
  // sits in the chart's mount-effect dependencies.
  let rowNote: ChartRowNote | undefined;
  const onRowNote = (note: ChartRowNote | undefined): void => {
    rowNote = note;
    // Deferred: the chart reports from inside its mount effect, and rendering synchronously from
    // there would be a nested render of the same root.
    queueMicrotask(renderChart);
  };
  let rangeSelect: ((span: number | null) => void) | undefined;
  // Seeded from the declared default so the chart's first report usually matches and costs no
  // re-render; the chart corrects it if persisted view state overrode the default.
  let activeRange: number | null = config.xAxis.rangeSpan ?? null;
  const rangeBridge: ChartRangeBridge = {
    bind: (select) => {
      rangeSelect = select;
    },
    report: (active) => {
      if (active === activeRange) {
        return;
      }
      activeRange = active;
      // Only the CONTROL is visual; with no ranges on offer there is nothing to repaint, and
      // re-rendering from inside the chart's mount commit would be a nested render for nothing.
      if (rangeOptions.length > 0) {
        renderChart();
      }
      maybeHarvest();
    },
  };
  // The view the mount is currently rendering — successive readopts compare against this, not the
  // one the panel first mounted with.
  let adoptedView = view;
  /**
   * What this chart wants from the server's history read (T25). Three OUTCOMES, deliberately not
   * one optional value: "wait for an anchor", "read unwindowed", and "read this window" are
   * different instructions, and collapsing them into `undefined` made a finite range → All never
   * re-read (it read as "no widening") and made a non-plotted order column defer forever.
   */
  type WindowIntent =
    | { kind: 'window'; window: { from: number; to: number; span: number } }
    | { kind: 'unwindowed' }
    | { kind: 'wait' };

  const windowIntent = (): WindowIntent => {
    // `adoptedView`, not the mount-time `view`: a readopt can replace the history binding, and
    // deciding the window from the old one would apply an old column's span to a new column.
    const binding = adoptedView.chartHistory;
    // No range, no history binding, or an aggregate that orders by a column the chart does not plot
    // — filtering `orderBy` while the chart draws x would window by something the user cannot see.
    if (binding === undefined || activeRange === null || binding.orderColumn !== binding.xColumn) {
      return { kind: 'unwindowed' };
    }
    if (anchorWireX === undefined) {
      return { kind: 'wait' };
    }
    // The axis span is in the AXIS's units; the filter must be in the COLUMN's. A wire `timestamp`
    // carries epoch MICROS and the store pump divides by 1000, so a millis span multiplies back up.
    const wireSpan = activeRange * (liveConfig.xAxis.microsToMillis === true ? 1000 : 1);
    return {
      kind: 'window',
      window: { from: anchorWireX - wireSpan, to: anchorWireX, span: activeRange },
    };
  };

  /**
   * An invalidation that has not been spent yet. A scope or epoch change can arrive while the read
   * is still waiting for an anchor; without carrying the intent across, the deferred read would go
   * out as an ordinary widen and the previous epoch's rows would survive it.
   */
  let pendingInvalidate = false;

  /**
   * Read history if there is something new to ask for. Called on SUBSCRIBED, on each delta (so a
   * deferred read fires as soon as an anchor exists), on a range change, on a link re-point, and on
   * readopt. Re-reads only on an INVALIDATION or a WIDENING: narrowing is already served by the
   * chart's clip, and re-reading would blank the chart for a round-trip.
   */
  const maybeHarvest = (invalidate = false): void => {
    if (historyHarvest === undefined) {
      return;
    }
    if (invalidate) {
      pendingInvalidate = true;
    }
    const intent = windowIntent();
    if (intent.kind === 'wait') {
      return; // the next delta brings an anchor, and `pendingInvalidate` waits with it
    }
    // An UNWINDOWED read is the widest possible ask, so it compares as infinite in both directions:
    // it never re-reads over an existing unwindowed read, and choosing All after a finite range
    // always does.
    const previousSpan = historyHarvest.requestedSpan() ?? Number.POSITIVE_INFINITY;
    const nextSpan = intent.kind === 'window' ? intent.window.span : Number.POSITIVE_INFINITY;
    if (!pendingInvalidate && !(nextSpan > previousSpan)) {
      return;
    }
    const invalidating = pendingInvalidate;
    pendingInvalidate = false;
    historyHarvest.start({
      filter: liveFilter,
      ...(intent.kind === 'window' ? { window: intent.window } : {}),
      ...(invalidating ? { invalidate: true } : {}),
    });
  };

  const offSubscribed = channel.onSubscribed((info) => {
    store.commitResnapshot();
    resolveAxisUnitsFromSchema(info);
    // A new epoch: SUBSCRIBED arrives BEFORE its first delta, so a ranged chart has no anchor yet
    // and the read defers one frame rather than going out unwindowed and immediately re-reading.
    maybeHarvest(true);
  });
  // Time-axis unit resolution, runtime fallback (#111): the interpreter resolves
  // `xAxis.microsToMillis` from DECLARED column types, but a virtual table's schema is
  // pipeline-derived (no declared columns), leaving the flag unresolved — and a wire `timestamp`
  // x would render 1000× off. The SUBSCRIBED schema is authoritative for what actually streams:
  // when the flag is unresolved and the runtime column is a timestamp, amend the config and
  // re-render — SolisChart re-inits on the new config object with fresh feeds (points buffered
  // in the first moments are rebuilt; rows are retained by the store). Never overrides an
  // interpreter-resolved value, and flips at most once.
  // Declared BEFORE the link-overlay registration below: `createPanelLinkOverlay` REPLAYS a retained
  // overlay synchronously to a late subscriber (#77), so the handler can run during registration —
  // and reading a `let` declared after it would be a TDZ crash on mount for any chart that joins a
  // channel with a filter already applied.
  let liveConfig = config;

  // Panel linking `resubscribe` (ADR-0016): a link filter overlay re-scopes the chart's subscription to
  // the linked instrument (e.g. symbol = AAPL); an empty/null overlay (unlink) restores the unscoped
  // subscription. The store + series reconcile to the new rows like any subscription change.
  // A gauge's filter IS the row binding (#123): the validator rejects `resubscribe` consumes on
  // gauge views at publish, and the client defensively never registers the overlay handler (a
  // replaced filter would resurrect the first-row-in-key-order failure through the side door).
  const offLinkFilter =
    config.gauge !== undefined
      ? undefined
      : host?.link.onApplyFilter((clauses) => {
          // Clear-on-repoint for a single-series chart (issue #58 item 4): its one static feed accumulates by x
          // with no per-key eviction, so the prior instrument's points would bleed into the re-pointed scope.
          // Drop the prior scope's rows + points atomically before the new filter's rows arrive. The `seriesKey`
          // fan-out already evicts departed keys on reconcile — skip it there (it would drop a surviving key's
          // history) and let the reconcile do the clean-up.
          // `liveConfig`, not the mount-time config: a readopt can change the fan-out mode without
          // changing the subscribe spec (a `seriesKey` transition at `seriesCap: 1` keeps the same
          // window), and re-pointing on a stale mode either bleeds points or drops a key's history.
          if (liveConfig.seriesKey === undefined) {
            store.repoint();
          }
          liveFilter = serializeFilter(clauses && clauses.length > 0 ? { clauses } : undefined);
          channel.updateFilter(liveFilter);
          // Re-read history for the new SCOPE — an invalidating start, so the previous instrument's
          // past is dropped rather than kept alongside the new one's.
          // The anchor belonged to the previous instrument; the next scoped delta supplies one, and
          // `maybeHarvest` defers until it does rather than reading the new scope unwindowed.
          anchorWireX = undefined;
          maybeHarvest(true);
        });
  const root = createRoot(container);
  // The last SUBSCRIBED schema, retained so a READOPT can re-derive the axis units from it. A
  // readopt replaces `liveConfig` wholesale and is not followed by a new SUBSCRIBED, so without
  // this an amended `microsToMillis` would be lost and a virtual-table timestamp chart would go
  // back to plotting raw micros — 1000× off — until something else re-subscribed.
  let lastSchema: SubscribedInfo | undefined;
  /** Amend `liveConfig` from the runtime schema; returns true when it changed something. */
  const amendAxisUnits = (info: SubscribedInfo): boolean => {
    if (liveConfig.xAxis.type !== 'time' || liveConfig.xAxis.microsToMillis !== undefined) {
      return false;
    }
    const column = info.schema.find((c) => c.id === liveConfig.xAxis.column);
    if (column?.type !== TIMESTAMP_COLUMN_TYPE) {
      return false;
    }
    liveConfig = { ...liveConfig, xAxis: { ...liveConfig.xAxis, microsToMillis: true } };
    return true;
  };
  /**
   * The heatmap's category kinds (heatmap.md T31), from the same runtime schema: a `timestamp` column
   * orders by time and is labelled as one, a `decimal` merges by exact value, an `int64` (or a
   * timestamp) beyond 2^53 is not drawn (it decoded lossily), and any other column
   * keeps string identity. Re-derived both ways (a readopt can re-point a category at another column);
   * returns true when it changed something.
   */
  const amendHeatmapCategories = (info: SubscribedInfo): boolean => {
    const heatmap = liveConfig.heatmap;
    if (heatmap === undefined) {
      return false;
    }
    const kindOf = (column: string): 'timestamp' | 'decimal' | 'int64' | undefined => {
      const type = info.schema.find((c) => c.id === column)?.type;
      return type === TIMESTAMP_COLUMN_TYPE
        ? 'timestamp'
        : type === DECIMAL_COLUMN_TYPE
          ? 'decimal'
          : type === INT64_COLUMN_TYPE
            ? 'int64'
            : undefined;
    };
    const xKind = kindOf(heatmap.x);
    const yKind = kindOf(heatmap.y);
    if (heatmap.xKind === xKind && heatmap.yKind === yKind) {
      return false;
    }
    const { xKind: _x, yKind: _y, ...rest } = heatmap;
    liveConfig = {
      ...liveConfig,
      heatmap: {
        ...rest,
        ...(xKind !== undefined ? { xKind } : {}),
        ...(yKind !== undefined ? { yKind } : {}),
      },
    };
    return true;
  };
  /** Both runtime amendments; never short-circuited, so neither is skipped by the other. */
  const amendFromSchema = (info: SubscribedInfo): boolean => {
    const axis = amendAxisUnits(info);
    const categories = amendHeatmapCategories(info);
    return axis || categories;
  };
  const resolveAxisUnitsFromSchema = (info: SubscribedInfo): void => {
    lastSchema = info;
    if (amendFromSchema(info)) {
      renderChart();
    }
  };
  const offReject = channel.onReject((rejection) => {
    // A chart has no SUBSCRIBE_UPDATE inputs (no user filter/sort), so any reject is terminal here.
    // Re-render through the same React root rather than overwriting React-owned DOM with textContent.
    if (rejection.stale) {
      // The table's output schema changed under us (a virtual table republished, #45): reload the whole
      // panel through the shell's reload machinery — it remounts + re-subscribes to the new schema, and
      // dedupes with the reload badge / METADATA_UPDATE readopt to one remount. Deferred to a microtask so
      // this reject dispatch unwinds before the reload disposes this channel + React root.
      queueMicrotask(() => {
        host?.requestReload();
      });
      return;
    }
    if (rejection.terminal) {
      root.render(
        <div className="sc-chart-error" role="alert">
          {`Subscription to "${tableRef}" rejected: ${rejection.message} (code ${String(rejection.code)}).`}
        </div>
      );
    }
  });
  const renderChart = (): void => {
    const chart = (
      <SolisChart
        store={store}
        config={liveConfig}
        theme={theme}
        host={host}
        visibility={visibility}
        regionLabel={regionLabel}
        history={historyHarvest?.source}
        // The bridge is the STATE channel, not the control's: it is needed whenever there is a
        // control to drive OR a history read whose window follows the active range.
        rangeBridge={
          rangeOptions.length > 0 || adoptedView.chartHistory !== undefined
            ? rangeBridge
            : undefined
        }
        onRowNote={onRowNote}
        raf={paintFrame.raf}
      />
    );
    const rowWindowType = ROW_WINDOW_TYPES.has(liveConfig.chartType);
    if (rowWindowType) {
      // The note goes BELOW the chart (T30), shrinking the box ECharts measures from outside — the
      // range control's layout, mirrored. The wrapper is rendered whether or not a note is showing:
      // the chart must keep ONE position in the tree, because a moved SolisChart remounts, and its
      // unmount disposes the store this mount owns.
      root.render(
        <div style={{ display: 'flex', flexDirection: 'column', width: '100%', height: '100%' }}>
          <div style={{ flex: '1 1 auto', minHeight: 0 }}>{chart}</div>
          {rowNote !== undefined ? <ChartRowNoteBand note={rowNote} /> : null}
        </div>
      );
      return;
    }
    if (rangeOptions.length === 0) {
      root.render(chart);
      return;
    }
    // A flex COLUMN with the chart as the growing child: the control shrinks the box ECharts
    // measures, so the chart's own band stack (#112/#117) re-derives nothing. `minHeight: 0` is
    // load-bearing — a flex child's default `min-height: auto` refuses to shrink below its content
    // and the chart would overflow the panel instead of fitting it.
    root.render(
      <div style={{ display: 'flex', flexDirection: 'column', width: '100%', height: '100%' }}>
        <ChartRangeControl
          options={rangeOptions}
          active={activeRange}
          onSelect={(span) => {
            rangeSelect?.(span);
          }}
          // The region's LIVE name (#131/#132) where the shell knows one — a single-view panel
          // declares no view title, so `view.title` alone would leave every control anonymous.
          label={regionLabel?.get() ?? adoptedView.title}
        />
        <div style={{ flex: '1 1 auto', minHeight: 0 }}>{chart}</div>
      </div>
    );
  };
  renderChart();
  return {
    dispose: () => {
      offDelta();
      offResnapshot();
      offSubscribed();
      offReject();
      offLinkFilter?.();
      historyHarvest?.dispose();
      channel.unsubscribe();
      // Unregister both scheduler members so the cohort split stays balanced and no disposed callback
      // lingers in the loop (the store's own teardown rides SolisChart's unmount below).
      storeFrame.dispose();
      paintFrame.dispose();
      // The store's teardown rides on SolisChart's unmount (it owns the store's feed lifecycle and calls
      // store.dispose()); defer the unmount so we never tear down synchronously inside a React
      // render/commit (Dockview may dispose a panel mid-cycle). A terminal reject already replaced the
      // chart with an error element, so its unmount disposed the store earlier — dispose() is idempotent.
      queueMicrotask(() => {
        root.unmount();
      });
    },
    // Additive re-adoption (O8): re-render the chart on a new config (new series, axis format, colours) —
    // SolisChart re-inits fully when its `config` prop changes. But if the subscription's row window or
    // cadence would change (seriesKey/seriesCap/updateCadenceMs), the live channel would be wrong, so
    // defer to a reload (the shell badges the panel) rather than re-init against a stale subscription.
    readopt: (nextView: ViewModel): ViewAdoptResult => {
      const nextConfig = nextView.chartConfig;
      if (nextConfig === undefined || nextView.table !== tableRef) {
        return 'needs-reload';
      }
      let reharvest = false;
      const nextSpec = buildChartSubscribeSpec(tableRef, nextConfig);
      if (
        nextSpec.last !== subscribeSpec.last ||
        nextSpec.cadenceMs !== subscribeSpec.cadenceMs ||
        // The filter (#123) and the sort (#124) are part of the subscription's identity: a
        // re-pointed gauge/pie binding must not silently keep the old scope's live channel.
        // The sort compares BY VALUE — a reference compare of fresh arrays is always true.
        nextSpec.filter !== subscribeSpec.filter ||
        JSON.stringify(nextSpec.sort ?? []) !== JSON.stringify(subscribeSpec.sort ?? [])
      ) {
        return 'needs-reload';
      }
      // The harvest projected its rows through THIS view's history binding and column names, so a
      // readopt that changes either leaves them shaped for the old config. Re-aim and re-harvest
      // (which drops them first) rather than forcing a panel reload — an additive series change is
      // exactly the O8 case readopt exists for. Only a binding that appears or vanishes reloads,
      // since there is then no harvester to re-aim (or nothing left to aim it at).
      let anchorStale = false;
      if (harvestShape(nextView) !== harvestShape(adoptedView)) {
        const nextHistory = nextView.chartHistory;
        if (historyHarvest === undefined || nextHistory === undefined) {
          return 'needs-reload';
        }
        // Only when the anchor's MEANING changed. A projection-only readopt (different series
        // columns, same x and same binding columns) keeps a valid anchor — dropping it there would
        // defer the reharvest on a delta that may never come, leaving the chart on old-shaped or
        // empty history.
        const previousHistory = adoptedView.chartHistory;
        anchorStale =
          nextConfig.xAxis.column !== liveConfig.xAxis.column ||
          nextHistory.xColumn !== previousHistory?.xColumn ||
          // No `?.` here: reaching this operand means the previous one compared equal to a
          // non-optional string, which narrows `previousHistory` to defined.
          nextHistory.orderColumn !== previousHistory.orderColumn;
        historyHarvest.retarget(
          nextConfig,
          nextHistory,
          backfillRowCount(nextConfig, DEFAULT_SERIES_CAP)
        );
        reharvest = true;
      }
      // Adopt the new state BEFORE anything reads it. `windowIntent` decides from the CURRENT
      // binding and `liveConfig`'s units, so harvesting first would aim the old binding's window at
      // the new binding's column — precisely the mistake the orderBy≠x rule exists to prevent.
      adoptedView = nextView;
      // Through renderChart, NOT a bare root.render: rendering SolisChart alone would drop the
      // wrapper, the range control and the bridge, so an adopted config change would silently
      // remove the control and leave the fresh chart with nothing bound to select into.
      liveConfig = nextConfig;
      // Re-derive the runtime axis units against the retained schema BEFORE rendering: the new
      // config carries only what the metadata declared, and no fresh SUBSCRIBED is coming.
      if (lastSchema !== undefined) {
        amendFromSchema(lastSchema);
      }
      if (reharvest) {
        if (anchorStale) {
          // Collected under the OLD x column: it no longer names the same instant, so the read
          // defers for a delta on the new one rather than windowing around a stale value.
          anchorWireX = undefined;
        }
        maybeHarvest(true);
      }
      rangeOptions = rangeOptionsFor(liveConfig);
      renderChart();
      return 'adopted';
    },
  };
}
