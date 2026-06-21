/**
 * The streaming data plane for {@link SolisChart} (components/frontend/charts.md §Streaming update
 * path): per-series {@link SeriesFeed}s fed from a {@link PanelStore}'s row deltas, and a per-frame
 * {@link createFlushScheduler flush} that pushes each dirty feed's render array into ECharts with one
 * coalesced `setOption` per frame. Kept free of React and the ECharts runtime so it unit-tests with a
 * fake rAF and a stub chart target (charts.md testing notes).
 */
import type { PanelStore, SeriesBuffer } from '@soliscode/connection';

import type { ChartViewConfig } from './chart-config.js';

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

/**
 * Build a {@link SeriesFeed} per `config.series` from the store. 4b binds in `update` mode keyed by the
 * x column — correct for both a single advancing row and a row-per-point table, with no inter-row
 * corruption. Trade-offs (all addressed by the T10 follow-up on issue #22): no LTTB downsampling, and
 * points render in x-value (Map insertion) order, which assumes rows arrive x-ordered — the intended
 * path for high-rate / out-of-order time-axis lines is append mode + LTTB via a `seriesKey`/keyFilter.
 */
export function createSeriesFeeds(store: PanelStore, config: ChartViewConfig): SeriesFeed[] {
  const x = config.xAxis.column;
  const depth = config.historyDepth;
  const feeds: SeriesFeed[] = [];
  if (config.chartType === 'candlestick') {
    for (const s of config.series) {
      const ohlc = s.ohlc;
      if (ohlc === undefined) {
        continue;
      }
      const bind = (column: string): SeriesBuffer =>
        store.series({ xColumn: x, yColumn: column, mode: 'update', depth });
      feeds.push(
        new OhlcFeed(s.id, bind(ohlc.open), bind(ohlc.high), bind(ohlc.low), bind(ohlc.close))
      );
    }
  } else {
    for (const s of config.series) {
      if (s.column === undefined) {
        continue;
      }
      feeds.push(
        new XyFeed(
          s.id,
          store.series({
            xColumn: x,
            yColumn: s.column,
            mode: 'update',
            depth,
            maxPoints: config.maxPoints,
          })
        )
      );
    }
  }
  return feeds;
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
