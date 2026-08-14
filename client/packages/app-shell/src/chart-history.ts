/**
 * The chart history backfill (#136, demo-system-app.md §Slice 4-2): a ONE-SHOT read of the bound
 * table's history source, harvested into the per-`seriesKey` rows {@link SolisChart} seeds its feeds
 * from, so a chart opens showing its past instead of accruing one point per second.
 *
 * It is a transient subscription, not a second live one, and that is the whole design. A chart cannot
 * stream a history table: `WindowDiffer` emits one `Move` per rank-shifted row per cycle, and a
 * time-ordered window over an append-only table shifts every rank on every tick — thousands of Moves
 * a second for a consumer that never reads rank. So this subscribes, takes the rows the server sends
 * for its window, and unsubscribes; the chart's live binding is untouched.
 *
 * Two consequences worth naming. The window is ONE page: `ResumableSession.mapViewport` silently
 * CLAMPS an over-large viewport to `webui.limits.max-viewport-rows` (1,000 by default) rather than
 * rejecting it, so this asks for what the chart could use and takes what it is given — the depth is
 * self-balancing in the series count, which is not known at config time. Paging to a deeper window is
 * #137's range control, where asking for more history is a user act rather than a cost paid on every
 * panel open. And the harvest is EPOCH-SCOPED: a gap re-snapshot clears every series buffer by design
 * (no mixed-epoch series), so {@link ChartHistoryHarvest.start} re-runs on the live channel's fresh
 * SUBSCRIBED rather than replaying a stale cache.
 */
import type { ChartHistorySource, ChartViewConfig } from '@soliscode/components';
import type { ConnectionClient, PanelRow, SubscriptionChannel } from '@soliscode/connection';

import type { ChartHistoryBinding } from './interpreter.js';

/**
 * Client-side ceiling on the backfill window. Well above the server's 1,000-row default cap — which
 * is what governs in practice — so this only bites a deployment that raised the cap far beyond what a
 * chart could draw.
 */
const MAX_BACKFILL_ROWS = 5000;

/** How long to wait for the window's rows before seeding with whatever arrived. */
const HARVEST_TIMEOUT_MS = 5000;

/**
 * How many PAGES one harvest will read (T25/#137). `maxViewportRows` bounds a single read, so a
 * window wider than the cap needs several — but an unbounded walk would let one panel open pull an
 * arbitrary amount, so the depth is bounded here and a window that needs more simply gets what these
 * pages covered.
 */
const MAX_PAGES = 8;

/**
 * How long a page must be quiet before it counts as complete. A page arrives across SEVERAL delta
 * batches, so there is no per-batch signal that says "that was the page" — inferring one from the
 * first batch reads a 1-row batch as a 1-row page and then walks the whole window one row at a time.
 */
const PAGE_SETTLE_MS = 100;

/** What one harvest asks the server for (T25/#137). */
interface HistoryRequest {
  /** The live subscription's membership filter — the chart's SCOPE, ANDed with the window below. */
  filter?: string;
  /**
   * The window, in the history column's WIRE units, FROZEN for the read: paging walks viewport
   * offsets, so an end that kept moving would make pages overlap or skip. Absent ⇒ an unwindowed
   * read of the newest rows the cap allows (what #136 always did).
   */
  window?: { from: number; to: number; span: number };
  /**
   * True when this start is a scope or epoch change rather than a widening. Only then are the rows
   * already harvested DROPPED: they are no longer about the same thing. A widen keeps them while the
   * deeper read is in flight, so the chart does not blank for a round-trip.
   */
  invalidate?: boolean;
}

export interface ChartHistoryHarvest {
  /** The live source to hand {@link SolisChart}; empty until the first harvest completes. */
  readonly source: ChartHistorySource;
  /**
   * (Re)start a harvest, superseding any in flight and DROPPING the previous one's rows. Call on
   * each live SUBSCRIBED and whenever the live scope changes; `filter` must be the live
   * subscription's current membership filter, or the harvest reads a different scope than the chart
   * is drawing.
   */
  start(request?: HistoryRequest): void;
  /**
   * The span of the window the last STARTED harvest asked for, or undefined when it asked for none
   * (an unwindowed "newest N" read). The caller compares against it to re-read only on a WIDENING —
   * narrowing is already served by the chart's clip, and re-reading would blank the chart for a
   * round-trip.
   */
  requestedSpan(): number | undefined;
  /**
   * Re-aim the harvester at a new config/binding (an additive readopt changed the chart's columns).
   * The rows already harvested were projected through the OLD shape, so the caller must
   * {@link start} again — which drops them — rather than leaving them to seed the new config.
   */
  retarget(config: ChartViewConfig, binding: ChartHistoryBinding, rowCount: number): void;
  /** Cancel any harvest in flight and drop the listeners (panel unmount). */
  dispose(): void;
}

/**
 * How many rows to ask for: what the chart could actually draw (`historyDepth` per series × the
 * series cap), bounded by {@link MAX_BACKFILL_ROWS}. The server clamps this down to its own cap.
 */
export function backfillRowCount(config: ChartViewConfig, defaultSeriesCap: number): number {
  const perSeries = Math.max(1, config.historyDepth);
  const series = Math.max(1, config.seriesCap ?? defaultSeriesCap);
  return Math.min(perSeries * series, MAX_BACKFILL_ROWS);
}

/**
 * The subscription's `filter`: the chart's SCOPE clauses (from the live subscription) ANDed with the
 * WINDOW (T25/#137). The window is two clauses on the history table's own time column — `gte` the
 * cutoff and `lte` the anchor — in that column's WIRE units. Values are strings because that is what
 * `FilterCodec` accepts; a timestamp's literal is decimal epoch micros, not an ISO instant.
 *
 * Merges into the scope's own `all` group rather than replacing it: a link-overlaid chart must read
 * its instrument AND its window, not whichever of the two was written last.
 */
function windowedFilter(request: HistoryRequest, orderColumn: string): { filter?: string } {
  const scope = request.filter;
  const window = request.window;
  if (window === undefined) {
    return scope === undefined || scope === '' ? {} : { filter: scope };
  }
  const clauses: { col: string; op: string; values: string[] }[] = [
    { col: orderColumn, op: 'gte', values: [String(Math.floor(window.from))] },
    { col: orderColumn, op: 'lte', values: [String(Math.ceil(window.to))] },
  ];
  let all: unknown[] = clauses;
  let any: unknown;
  if (scope !== undefined && scope !== '') {
    try {
      const parsed = JSON.parse(scope) as { all?: unknown[]; any?: unknown };
      all = [...(parsed.all ?? []), ...clauses];
      any = parsed.any;
    } catch {
      // A scope we cannot parse is the caller's to fix;windowing still applies rather than
      // silently dropping either half.
    }
  }
  return { filter: JSON.stringify({ v: 1, all, ...(any === undefined ? {} : { any }) }) };
}

/**
 * Project a history row into the CHART's column namespace, so the chart's series feeds can read it
 * with the column names their config declares. The aggregate's `{id → of}` mapping means a history
 * column need not share the derived table's name for it; doing the rename here keeps that entirely
 * out of the series/feed layer, which knows only the chart config.
 */
function projectRow(
  row: PanelRow,
  config: ChartViewConfig,
  binding: ChartHistoryBinding
): PanelRow {
  const fields: PanelRow['fields'] = {};
  const x = row.fields[binding.xColumn];
  if (x !== undefined) {
    fields[config.xAxis.column] = x;
  }
  for (const [chartColumn, historyColumn] of Object.entries(binding.columnFor)) {
    const value = row.fields[historyColumn];
    if (value !== undefined) {
      fields[chartColumn] = value;
    }
  }
  return { key: row.key, index: row.index, fields };
}

/**
 * Create the harvester for one chart view. Does nothing until {@link ChartHistoryHarvest.start}; the
 * source reports an empty map until the first harvest completes, which is exactly the pre-#136
 * behaviour (a chart that accrues its points live).
 */
export function createChartHistoryHarvest(
  connection: ConnectionClient,
  initialConfig: ChartViewConfig,
  initialBinding: ChartHistoryBinding,
  initialRowCount: number,
  scheduleTimeout: (cb: () => void, ms: number) => unknown = setTimeout,
  cancelTimeout: (handle: unknown) => void = (h) => {
    clearTimeout(h as ReturnType<typeof setTimeout>);
  }
): ChartHistoryHarvest {
  const listeners = new Set<() => void>();
  // Re-aimable (see `retarget`): a readopt can change the chart's columns without remounting.
  let config = initialConfig;
  let binding = initialBinding;
  let rowCount = initialRowCount;
  let harvested: ReadonlyMap<string, readonly PanelRow[]> = new Map();
  /** The window span the last start asked for; undefined ⇒ it asked for none (T25). */
  let requested: number | undefined;
  /** The in-flight harvest, if any — closing it is how a superseding start cancels the old one. */
  let inFlight: { channel: SubscriptionChannel; close: () => void } | null = null;

  const finish = (rows: Map<string, PanelRow>): void => {
    // Group by the seriesKey value LAST, so a partial harvest still yields whole series rather than
    // a half-built map. Rows arrive in the server's `desc` order; SeriesBuffer.seed sorts by x, so
    // no ordering discipline is imposed here.
    const byValue = new Map<string, PanelRow[]>();
    for (const row of rows.values()) {
      const raw = row.fields[binding.seriesKeyColumn];
      if (raw === undefined) {
        continue;
      }
      const value = String(raw);
      const list = byValue.get(value);
      if (list === undefined) {
        byValue.set(value, [projectRow(row, config, binding)]);
      } else {
        list.push(projectRow(row, config, binding));
      }
    }
    harvested = byValue;
    for (const cb of listeners) {
      cb();
    }
  };

  const start = (request: HistoryRequest = {}): void => {
    inFlight?.close();
    requested = request.window?.span;
    // Drop the previous harvest's rows only on a SCOPE or EPOCH change: they are no longer about the
    // same thing, and `SeriesBuffer.seed` merges, so a feed built while this harvest is in flight
    // would take them permanently. A source restart makes that concrete — history is adapter-tenure
    // scoped, so replaying pre-restart rows would resurrect samples the server deliberately dropped.
    // A WIDENING is different: the rows it already has are still correct, just fewer than wanted, so
    // keeping them means the chart does not blank for the round-trip (T25).
    if (request.invalidate === true) {
      harvested = new Map();
      for (const cb of listeners) {
        cb();
      }
    }
    const rows = new Map<string, PanelRow>();
    // Unknown until SUBSCRIBED; until then no row count can complete the harvest, so only the
    // timeout can — which is the correct behaviour for a server that never confirms.
    let expected: number | undefined;
    /**
     * The page size the server actually served. NOT the one asked for: `maxViewportRows` CLAMPS
     * rather than rejects and the client does not know the cap, so paging by the requested size
     * would make every later offset skip the difference.
     */
    let pageSize: number | undefined;
    /** The highest row RANK delivered so far — where the next page starts. */
    let maxIndex = -1;
    let pagesRead = 0;
    let pageTimer: unknown;
    // A holder rather than a `let`: the flag is set inside callbacks, and TypeScript's control-flow
    // analysis narrows a captured `let` to its initializer at the post-registration check below
    // (the known unsoundness), which typescript-eslint then reports as dead code.
    const harvest = { settled: false };
    // Teardown is a LIST built as each handle is acquired, and `close` is declared before `done`,
    // so a harvest that completes DURING registration cannot reach a not-yet-initialized binding.
    // Today's client registers callbacks purely (a Set.add, no synchronous replay) so that cannot
    // happen — but this code should not silently depend on a property of another module, and this
    // repo has been bitten by a declaration order that only broke in the bundled dist.
    const teardown: (() => void)[] = [];
    const close = (): void => {
      if (inFlight?.close === close) {
        inFlight = null;
      }
      if (pageTimer !== undefined) {
        cancelTimeout(pageTimer);
        pageTimer = undefined;
      }
      while (teardown.length > 0) {
        teardown.pop()?.();
      }
    };
    const done = (): void => {
      if (harvest.settled) {
        return;
      }
      harvest.settled = true;
      close();
      finish(rows);
    };

    const channel = connection.subscribe({
      tableRef: binding.table,
      sort: [{ column: binding.orderColumn, dir: 'desc' }],
      first: 0,
      last: Math.max(0, rowCount - 1),
      // The chart's own scope AND its window (T25). A link overlay re-points the LIVE subscription
      // to one instrument; an unfiltered history read would then seed that chart with every other
      // scope's past under the same seriesKey values — wrong data, drawn convincingly.
      ...windowedFilter(request, binding.orderColumn),
    });
    teardown.push(() => {
      channel.unsubscribe();
    });
    const timer = scheduleTimeout(done, HARVEST_TIMEOUT_MS);
    teardown.push(() => {
      cancelTimeout(timer);
    });
    /**
     * The next page, or done. The window is frozen, so pages are disjoint slices of ONE ordering —
     * the previous page's rows Leave as the viewport moves, which is why the accumulator ignores
     * deletes and keeps everything it has seen.
     *
     * The page SIZE is what the server actually served for page 0, read off the highest row index
     * delivered. Not the size asked for: `maxViewportRows` CLAMPS rather than rejects and the client
     * does not know the cap, so paging by the requested size would make every later offset skip the
     * difference.
     */
    const pageSettled = (): void => {
      if (harvest.settled || expected === undefined) {
        return;
      }
      if (rows.size >= expected || maxIndex < 0) {
        done();
        return;
      }
      if (pageSize === undefined) {
        pageSize = maxIndex + 1;
      }
      pagesRead += 1;
      if (pagesRead >= MAX_PAGES || pageSize <= 0) {
        done(); // bounded depth: a window wider than these pages cover gets what they covered
        return;
      }
      const from = maxIndex + 1;
      channel.setViewport(from, from + pageSize - 1);
    };

    teardown.push(
      channel.onSubscribed((info) => {
        // The FILTERED membership: `totalRows` reflects the window, so it is the real target.
        expected = Math.min(info.totalRows, rowCount * MAX_PAGES);
        if (rows.size >= expected) {
          done(); // an empty or already-complete window
        }
      })
    );
    teardown.push(
      channel.onDelta((delta) => {
        for (const row of delta.upserts) {
          rows.set(row.key, { key: row.key, index: row.index, fields: row.fields });
          if (row.index > maxIndex) {
            maxIndex = row.index;
          }
        }
        if (expected === undefined) {
          return;
        }
        if (rows.size >= expected) {
          done();
          return;
        }
        // Debounce: the page is complete when the batches stop arriving, not when one does.
        if (pageTimer !== undefined) {
          cancelTimeout(pageTimer);
        }
        pageTimer = scheduleTimeout(pageSettled, PAGE_SETTLE_MS);
      })
    );
    // A rejected history read (RBAC, a table this principal cannot see) is not a chart error: seed
    // nothing and let the chart accrue its points live, exactly as it did before this feature.
    teardown.push(
      channel.onReject(() => {
        done();
      })
    );

    if (harvest.settled) {
      close(); // completed mid-registration: drain the handles acquired after it settled
    } else {
      inFlight = { channel, close };
    }
  };

  return {
    source: {
      get: () => harvested,
      onChange: (cb: () => void) => {
        listeners.add(cb);
        return () => {
          listeners.delete(cb);
        };
      },
    },
    start,
    requestedSpan: () => requested,
    retarget: (nextConfig, nextBinding, nextRowCount) => {
      // Cancel any harvest in flight FIRST. `finish` reads the current `binding`/`config`, so an
      // in-flight harvest that completed after a retarget would group and project the OLD shape's
      // rows through the NEW one. The caller is told to `start` again (which would cancel it
      // anyway) — but the invariant should not rest on the caller getting that right.
      inFlight?.close();
      config = nextConfig;
      binding = nextBinding;
      rowCount = nextRowCount;
    },
    dispose: () => {
      inFlight?.close();
      listeners.clear();
    },
  };
}
