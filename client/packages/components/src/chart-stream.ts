/**
 * The streaming data plane for {@link SolisChart} (components/frontend/charts.md §Streaming update
 * path): per-series {@link SeriesFeed}s fed from a {@link PanelStore}'s row deltas, and a per-frame
 * {@link createFlushScheduler flush} that pushes each dirty feed's render array into ECharts with one
 * coalesced `setOption` per frame. Kept free of React and the ECharts runtime so it unit-tests with a
 * fake rAF and a stub chart target (charts.md testing notes).
 */
import type { PanelStore, SeriesBuffer } from '@soliscode/connection';

import type { ChartSeries, ChartViewConfig } from './chart-config.js';
import { volumeSeriesId } from './chart-options.js';

/** Default per-key series cap when a `seriesKey` view doesn't set one (matches the subscription window). */
const DEFAULT_SERIES_CAP = 64;

/** One ECharts data item: `[x, y]` (line/area/bar) or `[x, open, close, low, high]` (candlestick). */
export type ChartDatum = number[];

/** A chart series' data source: dirty tracking, the render array, and width-driven re-windowing. */
export interface SeriesFeed {
  readonly id: string;
  /** True since the last {@link renderData} if the underlying buffer(s) changed or the window moved. */
  readonly dirty: boolean;
  /** The ECharts `data` array for this series (consumes dirty). */
  renderData(): ChartDatum[];
  /** Feed the panel pixel width to the buffer's downsample budget (charts.md resize handling). */
  setWindow(widthPx: number): void;
}

/** A single-column (x, y) series backed by one {@link SeriesBuffer}. */
class XyFeed implements SeriesFeed {
  constructor(
    readonly id: string,
    private readonly buffer: SeriesBuffer
  ) {}

  get dirty(): boolean {
    return this.buffer.dirty;
  }

  renderData(): ChartDatum[] {
    return this.buffer.renderData().map((p) => [p.x, p.y]);
  }

  setWindow(widthPx: number): void {
    this.buffer.setWindow(widthPx);
  }
}

function indexByX(points: readonly { x: number; y: number }[]): Map<number, number> {
  const m = new Map<number, number>();
  for (const p of points) {
    m.set(p.x, p.y);
  }
  return m;
}

/**
 * A candlestick series backed by four `update`-mode buffers sharing the x (bar timestamp). Update mode
 * skips LTTB so the four stay index-aligned; `renderData` zips them by x into ECharts' `[x, open,
 * close, low, high]` item order. (Candlestick OHLC aggregation is server-side, charts.md / SeriesBuffer.)
 *
 * Each bar row must carry all four OHLC fields: the store only pushes a point when both x and y are
 * finite, so a row missing one field leaves that buffer without the x and the zip renders `NaN` for
 * that component of the candle (a broken bar, not cross-bar corruption).
 */
class OhlcFeed implements SeriesFeed {
  constructor(
    readonly id: string,
    private readonly open: SeriesBuffer,
    private readonly high: SeriesBuffer,
    private readonly low: SeriesBuffer,
    private readonly close: SeriesBuffer
  ) {}

  get dirty(): boolean {
    return this.open.dirty || this.high.dirty || this.low.dirty || this.close.dirty;
  }

  renderData(): ChartDatum[] {
    const open = this.open.renderData();
    const high = indexByX(this.high.renderData());
    const low = indexByX(this.low.renderData());
    const close = indexByX(this.close.renderData());
    return open.map((p) => [
      p.x,
      p.y,
      close.get(p.x) ?? NaN,
      low.get(p.x) ?? NaN,
      high.get(p.x) ?? NaN,
    ]);
  }

  setWindow(widthPx: number): void {
    this.open.setWindow(widthPx);
    this.high.setWindow(widthPx);
    this.low.setWindow(widthPx);
    this.close.setWindow(widthPx);
  }
}

/** Per-series feed parameters shared by the static and `seriesKey` paths. */
interface FeedSpec {
  /** x-value column (the shared axis). */
  x: string;
  /** Raw retention ring bound (`historyDepth`). */
  depth: number;
  /** Render budget for append-mode LTTB (`maxPoints`); ignored by `update` mode. */
  maxPoints?: number;
  /** Restrict the feed to one row by key (the `seriesKey` fan-out scopes each series to its row). */
  keyFilter?: string;
}

/**
 * Build one feed for a template, gated by chart type to mirror {@link buildSeries} (candlestick needs
 * `ohlc`, the others need `column`) so a feed is created iff its ECharts series skeleton is. Candlestick
 * stays `update`-mode (keyed by bar time) so its four buffers stay index-aligned for the zip; x/y series
 * use the caller's `mode` (`append` ⇒ LTTB). Returns `null` when the template lacks the needed binding.
 * (The candlestick volume bar is paired in `createSeriesFeeds`, not here — keep volume out of the
 * shared `makeFeed` so the seriesKey fan-out never creates an orphan volume feed.)
 */
function makeFeed(
  store: PanelStore,
  chartType: string,
  template: ChartSeries,
  id: string,
  mode: 'append' | 'update',
  spec: FeedSpec
): SeriesFeed | null {
  if (chartType === 'candlestick') {
    const ohlc = template.ohlc;
    if (ohlc === undefined) {
      return null;
    }
    const bind = (column: string): SeriesBuffer =>
      store.series({
        xColumn: spec.x,
        yColumn: column,
        mode: 'update',
        depth: spec.depth,
        keyFilter: spec.keyFilter,
      });
    return new OhlcFeed(id, bind(ohlc.open), bind(ohlc.high), bind(ohlc.low), bind(ohlc.close));
  }
  if (template.column === undefined) {
    return null;
  }
  return new XyFeed(
    id,
    store.series({
      xColumn: spec.x,
      yColumn: template.column,
      mode,
      depth: spec.depth,
      maxPoints: spec.maxPoints,
      keyFilter: spec.keyFilter,
    })
  );
}

/**
 * Build a {@link SeriesFeed} per declared `config.series` (the non-`seriesKey` path). Binds in `update`
 * mode keyed by the x column — correct for both a single advancing row and a row-per-point table, with
 * no inter-row corruption. (Per-key fan-out + append-mode LTTB is the `seriesKey` path below.)
 *
 * A candlestick template with a `volume` column also gets a paired volume bar feed (id from
 * {@link volumeSeriesId}, matching {@link buildVolumeSeries}). Volume is a static-path concern only —
 * the `seriesKey` fan-out deliberately omits it (no orphan feed to an unregistered series, issue #22).
 */
export function createSeriesFeeds(store: PanelStore, config: ChartViewConfig): SeriesFeed[] {
  const spec: FeedSpec = {
    x: config.xAxis.column,
    depth: config.historyDepth,
    maxPoints: config.maxPoints,
  };
  const feeds: SeriesFeed[] = [];
  for (const template of config.series) {
    const feed = makeFeed(store, config.chartType, template, template.id, 'update', spec);
    if (feed !== null) {
      feeds.push(feed);
    }
    if (config.chartType === 'candlestick' && template.volume !== undefined) {
      feeds.push(
        new XyFeed(
          volumeSeriesId(template.id),
          store.series({
            xColumn: spec.x,
            yColumn: template.volume,
            mode: 'update',
            depth: spec.depth,
          })
        )
      );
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

/**
 * The `seriesKey` fan-out (charts.md T10): instantiate one series per distinct value of the `seriesKey`
 * column across the windowed rows, capped at `seriesCap`. Each x/y series binds in **append** mode with
 * `keyFilter` = the representative row's key, so it accumulates a per-key time series that the buffer
 * LTTB-downsamples (candlestick templates stay `update`-mode). The feed array grows as new values
 * appear and is consumed live by the flush scheduler.
 *
 * Constraints (v1): `seriesKey` should be the table's key column (then value == row key, one series per
 * key — the documented case). For a non-key column, the FIRST row carrying each value is the
 * representative (its track is plotted; true group-by aggregation is a follow-up). The cap bounds
 * lifetime-distinct values with **no eviction**: safe for a stable bounded-cardinality key column;
 * a churning non-key column would need a per-feed unsubscribe on `PanelStore.series` (data-layer
 * follow-up, issue #22).
 */
export interface SeriesKeyController {
  /** Feeds for the flush scheduler — a stable array reference that grows as keys appear. */
  readonly feeds: SeriesFeed[];
  /** Instantiate feeds for any new windowed key values (≤ cap); returns the new instances to register. */
  reconcile(): SeriesInstance[];
  /** Every instance so far — to re-register ECharts series on a fresh chart after a theme re-init. */
  instances(): readonly SeriesInstance[];
  /** Feed the panel width to all feeds (and to feeds created by later reconciles). */
  setWindow(widthPx: number): void;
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
  };
  const multiTemplate = config.series.length > 1;
  const feeds: SeriesFeed[] = [];
  const instanceList: SeriesInstance[] = [];
  const seen = new Set<string>();
  let width = 0;

  const reconcile = (): SeriesInstance[] => {
    const fresh: SeriesInstance[] = [];
    for (const row of store.rows()) {
      if (seen.size >= cap) {
        break;
      }
      const raw = row.fields[keyColumn];
      const value = raw === undefined ? row.key : String(raw);
      if (seen.has(value)) {
        continue;
      }
      seen.add(value);
      for (const template of config.series) {
        // One ECharts series per (template, value). With a single template the id/name are the bare
        // value; with several, the template disambiguates them.
        const id = multiTemplate ? `${template.id}:${value}` : value;
        const name = multiTemplate ? `${value} ${template.name ?? template.id}` : value;
        // x/y series use append mode (LTTB) scoped to this value's representative row.
        const feed = makeFeed(store, config.chartType, template, id, 'append', {
          ...baseSpec,
          keyFilter: row.key,
        });
        if (feed === null) {
          continue;
        }
        if (width > 0) {
          feed.setWindow(width);
        }
        feeds.push(feed);
        const instance: SeriesInstance = { id, name, template };
        instanceList.push(instance);
        fresh.push(instance);
      }
    }
    return fresh;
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
  };
}

/** The minimal ECharts surface the flush needs (an `echarts.init` instance satisfies it). */
export interface ChartTarget {
  setOption(
    option: { series: { id: string; data: ChartDatum[] }[] },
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
export function createFlushScheduler(
  target: ChartTarget,
  feeds: readonly SeriesFeed[],
  raf: Raf
): FlushScheduler {
  let scheduled = false;
  let disposed = false;

  const flush = (): void => {
    scheduled = false;
    if (disposed) {
      return;
    }
    const series: { id: string; data: ChartDatum[] }[] = [];
    for (const feed of feeds) {
      if (feed.dirty) {
        series.push({ id: feed.id, data: feed.renderData() });
      }
    }
    if (series.length > 0) {
      target.setOption({ series }, { lazyUpdate: true });
    }
  };

  return {
    request(): void {
      if (scheduled || disposed) {
        return;
      }
      scheduled = true;
      raf(flush);
    },
    flush,
    dispose(): void {
      disposed = true;
    },
  };
}
