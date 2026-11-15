/**
 * The streaming data plane for {@link SolisChart} (components/frontend/charts.md §Streaming update
 * path): per-series {@link SeriesFeed}s fed from a {@link PanelStore}'s row deltas, and a per-frame
 * {@link createFlushScheduler flush} that pushes each dirty feed's render array into ECharts with one
 * coalesced `setOption` per frame. Kept free of React and the ECharts runtime so it unit-tests with a
 * fake rAF and a stub chart target (charts.md testing notes).
 */
import { onNextFrame } from '@soliscode/connection';
import type { PanelRow, PanelStore, SeriesBuffer } from '@soliscode/connection';

import type { ChartSeries, ChartViewConfig } from './chart-config.js';
import { buildHeatmapMatrix, type MatrixSpec } from './chart-heatmap.js';
import { binHistogram, finiteOf, tplName } from './chart-histogram.js';
import { alignStack, stackKeyOf, type AlignMember } from './stack-align.js';

/** Default per-key series cap when a `seriesKey` view doesn't set one (matches the subscription window). */
const DEFAULT_SERIES_CAP = 64;

/**
 * One ECharts data item: `[x, y]` (line/area/bar; `y` is `null` before a stacked member has a value,
 * T26), a gauge value, a keyed pie slice, or a labelled scatter point (T28).
 */
export type ChartDatum =
  | number[]
  | [number, number | null]
  | number
  | { value: [number, number]; name?: string }
  | { name: string; value: [number, number, number, number] }
  | {
      name: string;
      value: number;
      itemStyle?: { color: string };
      /** Per-datum title override — the gauge's region-name box (#132). */
      title?: { overflow: 'truncate'; ellipsis: string; width: number };
    };

/** A chart series' data source: dirty tracking, the render array, width-driven re-windowing, teardown. */
export interface SeriesFeed {
  readonly id: string;
  /** True since the last {@link renderData} if the underlying buffer(s) changed or the window moved. */
  readonly dirty: boolean;
  /** The ECharts `data` array for this series (consumes dirty). */
  renderData(): ChartDatum[];
  /**
   * Feed the panel pixel size to the buffer's downsample budget (charts.md resize handling). The
   * height is optional and ignored by every cartesian feed; the gauge needs it because its label's
   * truncation bound derives from the dial radius, which resolves against `min(w, h)` (#132).
   */
  setWindow(widthPx: number, heightPx?: number): void;
  /** Stop this feed's store subscription(s) so it (and its buffer) can be evicted — issue #22. */
  dispose(): void;
  /**
   * Install historical points underneath the live ones (#136) — a one-shot backfill, not a push
   * (see `SeriesBuffer.seed`). Implemented only by the single-column x/y feed: a gauge or pie has no
   * history to hold, so it leaves it undefined.
   */
  seed?(points: readonly { x: number; y: number }[]): void;
  /**
   * Clip rendering to an inclusive x range — the chart's active RANGE (features/charts.md T22/#137).
   * Separate from {@link setWindow}'s pixel budget so a resize and a range do not overwrite each
   * other, and idempotent by value so an idle chart with a range does not repaint forever.
   */
  setClip?(range: { min: number; max: number } | undefined): void;
  /** The newest x this feed holds, or undefined when empty — the chart anchors a trailing range on it. */
  newestX?(): number | undefined;
  /**
   * The stack this feed's series belongs to (T26): its group plus its y axis, so a group is never
   * summed across axes. Absent for an unstacked series. Set together with {@link alignPoints} and
   * {@link budget}, which the flush aligns the group from instead of {@link renderData}.
   */
  readonly stack?: string;
  /** The raw points inside the clip plus the carry-in, sorted by x (`SeriesBuffer.alignPoints`). */
  alignPoints?(): AlignMember;
  /** The feed's effective render budget (`SeriesBuffer.renderBudget`). */
  budget?(): number;
  /**
   * Option members beyond series data that this feed's paint needs (the histogram's bin labels and
   * its no-data text, T29), merged into the same single `setOption` as the data.
   */
  optionPatch?(): Record<string, unknown>;
  /**
   * How many of the window's points (scatter: row × series) or values (histogram) this feed could not
   * draw — the T30 note's second count. Only the row-window feeds implement it.
   */
  notDrawn?(): number;
}

/** A single-column (x, y) series backed by one {@link SeriesBuffer}. */
class XyFeed implements SeriesFeed {
  constructor(
    readonly id: string,
    private readonly buffer: SeriesBuffer,
    private readonly off: () => void,
    readonly stack?: string
  ) {}

  alignPoints(): AlignMember {
    return this.buffer.alignPoints();
  }

  budget(): number {
    return this.buffer.renderBudget;
  }

  get dirty(): boolean {
    return this.buffer.dirty;
  }

  seed(points: readonly { x: number; y: number }[]): void {
    this.buffer.seed(points);
  }

  setClip(range: { min: number; max: number } | undefined): void {
    this.buffer.setClip(range);
  }

  newestX(): number | undefined {
    return this.buffer.newestX();
  }

  renderData(): ChartDatum[] {
    return this.buffer.renderData().map((p) => [p.x, p.y]);
  }

  setWindow(widthPx: number): void {
    this.buffer.setWindow(widthPx);
  }

  dispose(): void {
    this.off();
  }
}

/** Per-series feed parameters shared by the static and `seriesKey` paths. */
interface FeedSpec {
  /** x-value column (the shared axis). */
  x: string;
  /** Raw retention ring bound (`historyDepth`). */
  depth: number;
  /**
   * Caps the render budget (`maxPoints`, features/charts.md T6): append-mode LTTB and a stack group's
   * thinning use it (line-bar-area.md T26); an unstacked `update`-mode series ignores it.
   */
  maxPoints?: number;
  /** Restrict the feed to one row by key (the `seriesKey` fan-out scopes each series to its row). */
  keyFilter?: string;
  /** x is a wire `timestamp` (epoch micros) on a time axis — the store pump converts to millis (#111). */
  xMicrosToMillis?: boolean;
}

/**
 * Build one x/y feed for a template, mirroring {@link buildSeries} (a series needs `column`) so a feed is
 * created iff its ECharts series skeleton is. Uses the caller's `mode` (`append` ⇒ LTTB). Returns `null`
 * when the template lacks the binding.
 */
function makeFeed(
  store: PanelStore,
  template: ChartSeries,
  id: string,
  mode: 'append' | 'update',
  spec: FeedSpec
): SeriesFeed | null {
  if (template.column === undefined) {
    return null;
  }
  const xy = store.series({
    xColumn: spec.x,
    xMicrosToMillis: spec.xMicrosToMillis,
    yColumn: template.column,
    mode,
    depth: spec.depth,
    maxPoints: spec.maxPoints,
    keyFilter: spec.keyFilter,
  });
  return new XyFeed(id, xy.buffer, xy.dispose, stackKeyOf(template));
}

/**
 * Build a {@link SeriesFeed} per declared `config.series` (the non-`seriesKey` path). Binds in `update`
 * mode keyed by the x column — correct for both a single advancing row and a row-per-point table, with
 * no inter-row corruption. (Per-key fan-out + append-mode LTTB is the `seriesKey` path below.)
 */
export function createSeriesFeeds(store: PanelStore, config: ChartViewConfig): SeriesFeed[] {
  const spec: FeedSpec = {
    x: config.xAxis.column,
    depth: config.historyDepth,
    maxPoints: config.maxPoints,
    xMicrosToMillis: config.xAxis.microsToMillis,
  };
  const feeds: SeriesFeed[] = [];
  for (const template of config.series) {
    const feed = makeFeed(store, template, template.id, 'update', spec);
    if (feed !== null) {
      feeds.push(feed);
    }
  }
  return feeds;
}

/** One dynamically-instantiated series: its ECharts id/name and the template it was built from. */
export interface SeriesInstance {
  id: string;
  name: string;
  template: ChartSeries;
}

/** What a {@link SeriesKeyController.reconcile} changed: new instances to register + evicted series ids. */
export interface SeriesReconcileResult {
  added: SeriesInstance[];
  evicted: string[];
}

/** The live series for one distinct key value: the row it's bound to + its instance ids and feeds. */
interface LiveValue {
  repKey: string;
  ids: string[];
  feeds: SeriesFeed[];
  /** The subset of `feeds` that can take a history seed, with the template each reads its y from (#136). */
  seedable: { feed: SeriesFeed; template: ChartSeries }[];
}

/**
 * The `seriesKey` fan-out (charts.md T10): one series per distinct value of the `seriesKey` column
 * across the windowed rows, capped at `seriesCap`. Each x/y series binds in **append** mode with
 * `keyFilter` = the value's **representative row** key, so it accumulates a per-key time series the
 * buffer LTTB-downsamples. The feed array is consumed live
 * by the flush scheduler.
 *
 * `reconcile()` syncs the live set to the current windowed rows: new values are added (up to the live
 * cap), and a value is **evicted** — its feeds `dispose()`d (per-feed unsubscribe) and dropped from the
 * feed/instance arrays — only when **no** loaded row carries it. This bounds the live series for a
 * churning key set (issue #22). For a key column (the documented case) value == row key, so eviction is
 * exact: a key's deletion drops exactly its series. For a non-key column (true group-by, issue #55) the
 * FIRST loaded row carrying each value is the representative the feed binds to; when that row leaves but
 * another loaded row still carries the value, the series **re-points** to that survivor (its buffer
 * restarts from the new representative) rather than being dropped — so the value's series lives as long
 * as any loaded row carries it.
 */
export interface SeriesKeyController {
  /** Feeds for the flush scheduler — a stable array reference that grows/shrinks as keys come and go. */
  readonly feeds: SeriesFeed[];
  /** Sync the live series to the current windowed rows; returns the added instances + evicted ids. */
  reconcile(): SeriesReconcileResult;
  /** The current live instances — to (re-)register ECharts series on a fresh chart after a theme re-init. */
  instances(): readonly SeriesInstance[];
  /** Feed the panel width to all feeds (and to feeds created by later reconciles). */
  setWindow(widthPx: number): void;
  /**
   * Install a harvested history backfill (#136): rows grouped by their `seriesKey` value, as
   * delivered by a one-shot read of the bound table's history source. Seeds every live value's feeds
   * now and RETAINS the rows, so a value whose series is built later (the fan-out discovers values
   * lazily) still gets its history, and so a re-seed after an epoch clear rebuilds the same points.
   * Rows are retained rather than points because the x conversion is applied at seed time.
   */
  seedHistory(rowsByValue: ReadonlyMap<string, readonly PanelRow[]>): void;
}

export function createSeriesKeyController(
  store: PanelStore,
  config: ChartViewConfig
): SeriesKeyController {
  const keyColumn = config.seriesKey ?? '';
  const cap = Math.max(1, Math.floor(config.seriesCap ?? DEFAULT_SERIES_CAP));
  const baseSpec = {
    x: config.xAxis.column,
    depth: config.historyDepth,
    maxPoints: config.maxPoints,
    xMicrosToMillis: config.xAxis.microsToMillis,
  };
  const multiTemplate = config.series.length > 1;
  const feeds: SeriesFeed[] = [];
  const instanceList: SeriesInstance[] = [];
  const live = new Map<string, LiveValue>();
  /** Harvested history rows per seriesKey value (#136); retained for values not yet built. */
  let history: ReadonlyMap<string, readonly PanelRow[]> = new Map();
  let width = 0;

  /** The seriesKey value of a row: the key column's value (or the row key when the column is absent). */
  const valueOf = (row: PanelRow): string => {
    const raw = row.fields[keyColumn];
    return raw === undefined ? row.key : String(raw);
  };

  /** A finite number from a decoded field (decimals arrive as numeric strings), else undefined. */
  const toNum = (raw: unknown): number | undefined => {
    const n = typeof raw === 'number' ? raw : Number(raw);
    return typeof raw !== 'boolean' && raw !== undefined && raw !== null && Number.isFinite(n)
      ? n
      : undefined;
  };

  /**
   * The (x, y) points a history row set yields for one template. The x conversion MUST match the
   * live pump's (`PanelStore.series`), or seeded and streamed points land on different scales.
   */
  const pointsFor = (
    rows: readonly PanelRow[],
    template: ChartSeries
  ): { x: number; y: number }[] => {
    const column = template.column;
    if (column === undefined) {
      return [];
    }
    const points: { x: number; y: number }[] = [];
    for (const row of rows) {
      const rawX = toNum(row.fields[config.xAxis.column]);
      const x = rawX !== undefined && config.xAxis.microsToMillis === true ? rawX / 1000 : rawX;
      const y = toNum(row.fields[column]);
      if (x !== undefined && y !== undefined) {
        points.push({ x, y });
      }
    }
    return points;
  };

  // Build the feeds + instances for one value bound to `rowKey`, appending the feeds to the shared feed
  // array (the flush scheduler iterates it live). The caller registers the returned instances (add) or
  // ignores them (re-point — the ids are unchanged).
  const buildFeeds = (
    value: string,
    rowKey: string
  ): {
    instances: SeriesInstance[];
    feeds: SeriesFeed[];
    seedable: { feed: SeriesFeed; template: ChartSeries }[];
  } => {
    const instances: SeriesInstance[] = [];
    const valueFeeds: SeriesFeed[] = [];
    const seedable: { feed: SeriesFeed; template: ChartSeries }[] = [];
    for (const template of config.series) {
      // One ECharts series per (template, value). With a single template the id/name are the bare
      // value; with several, the template disambiguates them.
      const id = multiTemplate ? `${template.id}:${value}` : value;
      const name = multiTemplate ? `${value} ${template.name ?? template.id}` : value;
      const feed = makeFeed(store, template, id, 'append', {
        ...baseSpec,
        keyFilter: rowKey,
      });
      if (feed === null) {
        continue;
      }
      if (width > 0) {
        feed.setWindow(width);
      }
      // Drain any harvested history for this value BEFORE the feed streams (#136). The fan-out
      // discovers values lazily, so the backfill routinely lands before the series it belongs to
      // exists; seeding here is what makes arrival order stop mattering.
      seedFeed(feed, value, template);
      if (feed.seed !== undefined) {
        seedable.push({ feed, template });
      }
      feeds.push(feed);
      instances.push({ id, name, template });
      valueFeeds.push(feed);
    }
    return { instances, feeds: valueFeeds, seedable };
  };

  /** Seed one feed from the retained history for `value`, if any (a no-op for a feed without `seed`). */
  const seedFeed = (feed: SeriesFeed, value: string, template: ChartSeries): void => {
    if (feed.seed === undefined) {
      return;
    }
    // An ABSENT value seeds an EMPTY batch rather than skipping: that is how a feed learns the
    // previous scope/epoch's seeded points are no longer valid (SeriesBuffer.seed reclaims them).
    // Returning early here would leave a re-pointed chart showing the old instrument's past.
    feed.seed(pointsFor(history.get(value) ?? [], template));
  };

  const disposeFeeds = (entry: LiveValue): void => {
    for (const feed of entry.feeds) {
      feed.dispose();
      const fi = feeds.indexOf(feed);
      if (fi >= 0) {
        feeds.splice(fi, 1);
      }
    }
  };

  const evict = (value: string, entry: LiveValue): void => {
    disposeFeeds(entry);
    for (const id of entry.ids) {
      const ii = instanceList.findIndex((instance) => instance.id === id);
      if (ii >= 0) {
        instanceList.splice(ii, 1);
      }
    }
    live.delete(value);
  };

  // Re-point a live value to a surviving row when its representative left but the value persists (true
  // group-by, issue #55): dispose the old feeds and rebind to the new rep, keeping the SAME series ids
  // (the value is unchanged) so the ECharts series lives on — only its data buffer restarts.
  const repoint = (entry: LiveValue, newRow: PanelRow): void => {
    disposeFeeds(entry);
    const rebuilt = buildFeeds(valueOf(newRow), newRow.key);
    entry.feeds = rebuilt.feeds;
    entry.seedable = rebuilt.seedable;
    entry.repKey = newRow.key;
  };

  const reconcile = (): SeriesReconcileResult => {
    const rows = store.rows();
    const rowByKey = new Map(rows.map((r) => [r.key, r]));
    // The FIRST loaded row carrying each value is its representative (true group-by, issue #55): a value
    // survives as long as any loaded row carries it.
    const repByValue = new Map<string, PanelRow>();
    for (const row of rows) {
      const value = valueOf(row);
      if (!repByValue.has(value)) {
        repByValue.set(value, row);
      }
    }

    // Reconcile existing live values (collect first, mutate after — don't touch `live` mid-iteration):
    // evict a value only when NO row carries it; re-point one whose representative no longer carries it —
    // either it left the window OR (non-key column) its value changed away — while another row still does.
    const evicted: string[] = [];
    const stale: [string, LiveValue][] = [];
    const repoints: [LiveValue, PanelRow][] = [];
    for (const [value, entry] of live) {
      const survivor = repByValue.get(value);
      const currentRep = rowByKey.get(entry.repKey);
      if (survivor === undefined) {
        stale.push([value, entry]);
      } else if (currentRep === undefined || valueOf(currentRep) !== value) {
        repoints.push([entry, survivor]);
      }
    }
    for (const [value, entry] of stale) {
      evicted.push(...entry.ids);
      evict(value, entry);
    }
    for (const [entry, survivor] of repoints) {
      repoint(entry, survivor);
    }

    // Add new distinct values up to the LIVE cap (so eviction above frees capacity for new ones).
    const added: SeriesInstance[] = [];
    for (const row of rows) {
      if (live.size >= cap) {
        break;
      }
      const value = valueOf(row);
      if (live.has(value)) {
        continue;
      }
      const { instances, feeds: valueFeeds, seedable } = buildFeeds(value, row.key);
      if (valueFeeds.length > 0) {
        instanceList.push(...instances);
        added.push(...instances);
        live.set(value, {
          repKey: row.key,
          ids: instances.map((instance) => instance.id),
          feeds: valueFeeds,
          seedable,
        });
      }
      // A value whose templates all yielded null (a misconfigured chart) isn't recorded, so it's
      // retried each reconcile — cheap (makeFeed short-circuits before binding) and it holds no cap slot.
    }
    return { added, evicted };
  };

  return {
    feeds,
    reconcile,
    instances: () => instanceList,
    setWindow(widthPx: number): void {
      width = widthPx;
      for (const feed of feeds) {
        feed.setWindow(widthPx);
      }
    },
    seedHistory(rowsByValue: ReadonlyMap<string, readonly PanelRow[]>): void {
      history = rowsByValue;
      // Values already built get their history now; the rest drain in buildFeeds as they appear.
      for (const [value, entry] of live) {
        for (const { feed, template } of entry.seedable) {
          seedFeed(feed, value, template);
        }
      }
    },
  };
}

/** The minimal ECharts surface the flush needs (an `echarts.init` instance satisfies it). */
export interface ChartTarget {
  setOption(
    option: { series: { id: string; data: ChartDatum[] }[] } & Record<string, unknown>,
    opts?: { lazyUpdate?: boolean }
  ): void;
}

export type Raf = (cb: () => void) => void;

export interface FlushScheduler {
  /** Schedule a flush on the next frame (coalesced — repeated calls before the frame are one flush). */
  request(): void;
  /** Flush now: one `setOption` carrying every dirty feed's render array (the rAF callback). */
  flush(): void;
  /** Stop flushing (unmount); a pending frame becomes a no-op. */
  dispose(): void;
}

/**
 * Coalesce streaming updates to ≤ 1 `setOption` per frame (charts.md L3/R2). On each frame, collect
 * the dirty feeds, build `{series:[{id,data}]}`, and apply it with `lazyUpdate` so ECharts merges by
 * id without re-supplying untouched series.
 */
/**
 * What a gauge feed needs to draw the region's NAME (#132): the resolved name (undefined ⇒ the
 * dial draws none) and the truncation width for a given rendered box. Both are read at RENDER
 * time, never captured — a live rename must land without rebuilding the feed (the `getPalette`
 * thunk pattern the pie feed uses).
 */
export interface GaugeLabelSource {
  get(): string | undefined;
  widthFor(widthPx: number, heightPx: number): number;
}

/**
 * The gauge's single-value feed (#123): reads the ONE-row filtered store via `rows()` + `onChange`
 * and renders `[value]` (a single numeric datum — the ECharts gauge shape). It MATCHES the bound
 * row (the key column's value equals the binding's `keyValue`) rather than trusting position, so
 * any filter divergence degrades to the awaiting-value state (`[NaN]` → the dial's em-dash detail),
 * never to a plausible-looking wrong number. Implements {@link SeriesFeed}, so it rides the same
 * FlushScheduler ≤1-setOption-per-frame path and paint-pause-while-hidden gating as series feeds.
 *
 * With a {@link GaugeLabelSource} it also carries the region's NAME on the datum (#132) — ECharts
 * renders a gauge title from the datum's name — with the truncation box on the datum's own title
 * override, since only this feed learns the rendered pixel size (through `setWindow`).
 */
export function createGaugeFeed(
  store: PanelStore,
  binding: { keyColumn: string; keyValue: string; column: string },
  seriesId: string,
  onDirty: () => void,
  label?: GaugeLabelSource
): SeriesFeed {
  let value = Number.NaN;
  let dirtyFlag = true; // render the awaiting state on the first flush
  // The region NAME the dial draws (#132) and the pixel box it must fit. ECharts renders a gauge
  // series' title from the DATUM's name, so the name rides the datum — and the truncation bound
  // rides the datum's own title override, since only this feed learns the pixel width (setWindow).
  let width = 0;
  let height = 0;

  const read = (): void => {
    let next = Number.NaN;
    for (const row of store.rows()) {
      const key = row.fields[binding.keyColumn];
      if (key !== undefined && String(key) === binding.keyValue) {
        const raw = row.fields[binding.column];
        const parsed = typeof raw === 'number' ? raw : Number(raw);
        next = Number.isFinite(parsed) ? parsed : Number.NaN;
        break;
      }
    }
    if (!Object.is(next, value)) {
      value = next;
      dirtyFlag = true;
      onDirty();
    }
  };
  const off = store.onChange(read);
  read();

  return {
    id: seriesId,
    get dirty(): boolean {
      return dirtyFlag;
    },
    renderData(): ChartDatum[] {
      dirtyFlag = false;
      const name = label?.get();
      if (label === undefined || name === undefined) {
        return [value];
      }
      // Canvas text has no CSS ellipsis and ECharts leaves it unbounded, so a long name runs to
      // (and past) the region edge — bound it here, where the pixel size is known.
      return [
        {
          name,
          value,
          title: {
            overflow: 'truncate',
            ellipsis: '…',
            width: label.widthFor(width, height),
          },
        },
      ];
    },
    setWindow(widthPx: number, heightPx?: number): void {
      // A dial has no point budget, but a re-init (theme switch) re-seeds the series with the
      // NaN awaiting datum — stay re-suppliable or a LIVE dial blanks to the em-dash (review).
      // This is also the label's repaint hook (#132): one call refreshes the name AND its width
      // bound, so a live rename needs no new SeriesFeed method.
      width = widthPx;
      height = heightPx ?? height;
      dirtyFlag = true;
    },
    dispose(): void {
      off();
    },
  };
}

/**
 * The pie's rows-as-slices feed (#124): reads the server-sorted top-N window in index order and
 * renders keyed `{name, value, itemStyle}` slices. **Slice identity is the ROW KEY** (T18): the
 * category value is only the label — duplicate labels stay distinct — and each key holds a ramp
 * POSITION assigned first-seen (ECharts' own palette memoizes by name and reshuffles on data
 * order). Departed keys free their position and a new key takes the lowest position no live key
 * holds, so concurrent slices stay distinct whenever the window fits the ramp — under boundary
 * churn the map stays bounded by the window, and a slice that leaves and re-enters may return in
 * a new color (the accepted trade). The ramp is re-read from `getPalette` on `setWindow` (a chart
 * re-init, e.g. a theme switch, re-seeds through it), so held positions re-color to the fresh
 * ramp in place. An empty window — or one whose every value is zero/non-finite — emits NO
 * slices, so the option's `stillShowZeroSum: false` + empty-circle renders the explicit no-data
 * state instead of a confident equal-slice pie. Implements {@link SeriesFeed}: same
 * FlushScheduler ≤1-setOption-per-frame + visibility gating.
 */
export function createPieFeed(
  store: PanelStore,
  binding: { category: string; value: string },
  seriesId: string,
  getPalette: () => readonly string[],
  onDirty: () => void
): SeriesFeed {
  const rampIndexByKey = new Map<string, number>();
  let slices: ChartDatum[] = [];
  let dirtyFlag = true;

  const read = (): void => {
    const rows = [...store.rows()];
    // Prune-then-assign: departed keys free their ramp position for entrants, which bounds the
    // map to the live window and keeps concurrent slices distinct up to the ramp size — the
    // ever-seen counter this replaces collided a fresh entrant with the still-visible rank-1
    // slice the moment the ramp was exhausted (review).
    const liveKeys = new Set(rows.map((row) => row.key));
    for (const key of rampIndexByKey.keys()) {
      if (!liveKeys.has(key)) {
        rampIndexByKey.delete(key);
      }
    }
    const palette = getPalette();
    const rampSize = Math.max(1, palette.length);
    const rampIndex = (key: string): number => {
      let index = rampIndexByKey.get(key);
      if (index === undefined) {
        const held = new Set(rampIndexByKey.values());
        index = 0;
        while (index < rampSize && held.has(index)) {
          index += 1;
        }
        if (index >= rampSize) {
          // More live slices than ramp colors — duplicates are unavoidable; wrap deterministically.
          index = rampIndexByKey.size % rampSize;
        }
        rampIndexByKey.set(key, index);
      }
      return index;
    };
    const next: ChartDatum[] = [];
    let anyPositive = false;
    for (const row of rows) {
      const rawCategory = row.fields[binding.category];
      const rawValue = row.fields[binding.value];
      const parsed = typeof rawValue === 'number' ? rawValue : Number(rawValue);
      const value = Number.isFinite(parsed) ? parsed : 0;
      if (value > 0) {
        anyPositive = true;
      }
      next.push({
        // `tplName`: the option's `{b}` tooltip and label templates read a `$` as a pattern (#344).
        name: tplName(
          rawCategory === undefined || String(rawCategory) === '' ? '(blank)' : String(rawCategory)
        ),
        value,
        itemStyle: { color: palette[rampIndex(row.key)] ?? '#888' },
      });
    }
    // The degenerate emission (T18): no rows, or nothing positive → NO slices → the option's
    // empty-circle no-data state (never N equal slices from all-zero data).
    const rendered = anyPositive ? next : [];
    if (JSON.stringify(rendered) !== JSON.stringify(slices)) {
      slices = rendered;
      dirtyFlag = true;
      onDirty();
    }
  };
  const off = store.onChange(read);
  read();

  return {
    id: seriesId,
    get dirty(): boolean {
      return dirtyFlag;
    },
    renderData(): ChartDatum[] {
      dirtyFlag = false;
      return slices;
    },
    setWindow(): void {
      // No point budget, but a re-init (theme switch) re-seeds empty data AND may carry a fresh
      // ramp — recompute through getPalette so held positions re-color, then stay re-suppliable
      // even when nothing changed (the gauge's #123-review lesson).
      read();
      dirtyFlag = true;
    },
    dispose(): void {
      off();
    },
  };
}

export function createFlushScheduler(
  target: ChartTarget,
  feeds: readonly SeriesFeed[],
  raf: Raf
): FlushScheduler {
  let scheduled = false;
  let disposed = false;
  /** Cancels the pending frame/timer pair, so a disposed scheduler cannot be woken. */
  let cancelWake: (() => void) | undefined;

  const flush = (): void => {
    scheduled = false;
    // The pending frame/timer pair belongs to the flush that is now happening, whoever triggered it:
    // `flush()` is public (a synchronous caller can flush outside the wake), and leaving the pair armed
    // lets a stale timer fire after a later `request()` has replaced `cancelWake` — so `dispose()`
    // would cancel only the newer one (review).
    cancelWake?.();
    cancelWake = undefined;
    if (disposed) {
      return;
    }
    const series: { id: string; data: ChartDatum[] }[] = [];
    let patch: Record<string, unknown> = {};
    const stacks = new Map<string, SeriesFeed[]>();
    for (const feed of feeds) {
      if (feed.stack !== undefined && feed.alignPoints !== undefined) {
        const group = stacks.get(feed.stack);
        if (group === undefined) {
          stacks.set(feed.stack, [feed]);
        } else {
          group.push(feed);
        }
      } else if (feed.dirty) {
        series.push({ id: feed.id, data: feed.renderData() });
        patch = { ...patch, ...feed.optionPatch?.() };
      }
    }
    // A stack group repaints WHOLE when any member changed (T26): every member's aligned array depends
    // on every other member's x values. alignPoints consumes each member's dirty flag.
    for (const group of stacks.values()) {
      if (!group.some((feed) => feed.dirty)) {
        continue;
      }
      const budget = Math.max(2, ...group.map((feed) => feed.budget?.() ?? 2));
      const aligned = alignStack(
        group.map((feed) => feed.alignPoints?.() ?? { points: [] }),
        budget
      );
      group.forEach((feed, i) => {
        series.push({ id: feed.id, data: aligned[i] ?? [] });
      });
    }
    if (series.length > 0) {
      target.setOption({ ...patch, series }, { lazyUpdate: true });
    }
  };

  return {
    request(): void {
      if (scheduled || disposed) {
        return;
      }
      scheduled = true;
      // A frame OR a timer, whichever arrives first (#130/#168). `scheduled` is cleared only by the
      // flush, so a frame that never comes does not delay this chart — it disables it, and every later
      // request returns here while its feeds go on collecting data nobody draws. Measured: one armed
      // request, forty-one dropped, twenty seconds, a live server.
      cancelWake = onNextFrame(raf, flush);
    },
    flush,
    dispose(): void {
      disposed = true;
      cancelWake?.();
      cancelWake = undefined;
    },
  };
}

/**
 * A scatter series' rows-as-points feed (features/charts/scatter.md T28): every windowed row is one
 * point at `(x, column)`, identified by its row — so two rows at one x are two points, which the
 * x-keyed `update`-mode buffers of the static path would merge into one. Current-value semantics: a
 * point moves with its row and leaves with it. A point with a missing or non-finite coordinate is not
 * drawn and is counted ({@link SeriesFeed.notDrawn}).
 */
export function createScatterFeed(
  store: PanelStore,
  template: ChartSeries,
  id: string,
  spec: { x: string; xMicrosToMillis?: boolean; label?: string },
  onDirty: () => void
): SeriesFeed | null {
  const column = template.column;
  if (column === undefined) {
    return null;
  }
  let points: ChartDatum[] = [];
  let skipped = 0;
  let dirtyFlag = true;
  const read = (): void => {
    const next: ChartDatum[] = [];
    let missing = 0;
    for (const row of store.rows()) {
      const rawX = finiteOf(row.fields[spec.x]);
      const y = finiteOf(row.fields[column]);
      if (rawX === undefined || y === undefined) {
        missing += 1;
        continue;
      }
      const x = spec.xMicrosToMillis === true ? rawX / 1000 : rawX;
      const label = spec.label === undefined ? undefined : row.fields[spec.label];
      next.push(label === undefined ? { value: [x, y] } : { value: [x, y], name: String(label) });
    }
    points = next;
    skipped = missing;
    dirtyFlag = true;
    onDirty();
  };
  const off = store.onChange(read);
  read();
  return {
    id,
    get dirty(): boolean {
      return dirtyFlag;
    },
    renderData(): ChartDatum[] {
      dirtyFlag = false;
      return points;
    },
    setWindow(): void {
      // No point budget: the row window bounds the points. A re-init re-seeds empty data, so stay
      // re-suppliable (the gauge's #123-review lesson).
      dirtyFlag = true;
    },
    notDrawn: () => skipped,
    dispose(): void {
      off();
    },
  };
}

/**
 * The histogram's feed (features/charts/histogram.md T29): bins the windowed rows' `column` values and
 * paints the counts together with their labels and the no-data toggle through
 * {@link SeriesFeed.optionPatch} — the labels move with the data extent, and a chart re-init (a theme
 * switch) resets `xAxis.data`, so both ride EVERY paint rather than only a change.
 */
export function createHistogramFeed(
  store: PanelStore,
  binding: { column: string; bins: number; min?: number; max?: number },
  seriesId: string,
  noDataId: string,
  textColor: () => string | undefined,
  onDirty: () => void
): SeriesFeed {
  let bins = binHistogram([], binding);
  let dirtyFlag = true;
  const read = (): void => {
    bins = binHistogram(
      store.rows().map((row) => row.fields[binding.column]),
      binding
    );
    dirtyFlag = true;
    onDirty();
  };
  const off = store.onChange(read);
  read();
  return {
    id: seriesId,
    get dirty(): boolean {
      return dirtyFlag;
    },
    renderData(): ChartDatum[] {
      dirtyFlag = false;
      // `tplName` for the `{b}` tooltip (#344). Intl's numerals carry no `$` today; a formatter may.
      return bins.counts.map((value, i) => ({ name: tplName(bins.intervals[i] ?? ''), value }));
    },
    optionPatch(): Record<string, unknown> {
      const counted = bins.counts.some((count) => count > 0);
      const fill = textColor();
      return {
        xAxis: { data: bins.labels },
        graphic: [
          {
            id: noDataId,
            invisible: counted,
            ...(fill !== undefined ? { style: { fill } } : {}),
          },
        ],
      };
    },
    setWindow(): void {
      dirtyFlag = true;
    },
    notDrawn: () => bins.notCounted,
    dispose(): void {
      off();
    },
  };
}

/**
 * The theme colours the heatmap paints with (T15): the no-data text, and the one hue its scale ramps
 * through, from a faint alpha at the low end to opaque at the high end.
 */
export interface HeatmapColours {
  text?: string;
  hue: string;
}

/** The heatmap scale's alpha ramp: low enough to read as "little", never as absent. */
const HEATMAP_ALPHA: [number, number] = [0.15, 1];

/**
 * The heatmap's feed (features/charts/heatmap.md T31): builds the matrix from the windowed rows (in
 * window order, so the first row on an (x, y) pair wins it) and paints the cells together with both
 * axes' labels, the colour key's range and theme ramp, and the no-data toggle through
 * {@link SeriesFeed.optionPatch} — on EVERY paint, since the labels move with the rows and a chart
 * re-init (a theme switch) resets axis `data` (the histogram's lesson).
 */
export function createHeatmapFeed(
  store: PanelStore,
  binding: MatrixSpec,
  seriesId: string,
  noDataId: string,
  colours: () => HeatmapColours,
  onDirty: () => void
): SeriesFeed {
  let matrix = buildHeatmapMatrix([], binding);
  let dirtyFlag = true;
  const read = (): void => {
    matrix = buildHeatmapMatrix(store.rows(), binding);
    dirtyFlag = true;
    onDirty();
  };
  const off = store.onChange(read);
  read();
  return {
    id: seriesId,
    get dirty(): boolean {
      return dirtyFlag;
    },
    renderData(): ChartDatum[] {
      dirtyFlag = false;
      return matrix.cells;
    },
    optionPatch(): Record<string, unknown> {
      const { text, hue } = colours();
      return {
        xAxis: { data: matrix.xLabels },
        yAxis: { data: matrix.yLabels },
        visualMap: {
          min: matrix.lo,
          max: matrix.hi,
          inRange: { color: [hue], colorAlpha: HEATMAP_ALPHA },
          // The key's end values, so it reads without hovering (a bare gradient has no numbers).
          text: matrix.scaleLabels,
          ...(text !== undefined ? { textStyle: { color: text } } : {}),
        },
        graphic: [
          {
            id: noDataId,
            invisible: matrix.cells.length > 0,
            ...(text !== undefined ? { style: { fill: text } } : {}),
          },
        ],
      };
    },
    setWindow(): void {
      dirtyFlag = true;
    },
    notDrawn: () => matrix.notDrawn,
    dispose(): void {
      off();
    },
  };
}
