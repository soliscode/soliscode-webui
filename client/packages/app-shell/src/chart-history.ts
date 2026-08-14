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

export interface ChartHistoryHarvest {
  /** The live source to hand {@link SolisChart}; empty until the first harvest completes. */
  readonly source: ChartHistorySource;
  /** (Re)start a harvest, superseding any in flight. Call on each live SUBSCRIBED. */
  start(): void;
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
  config: ChartViewConfig,
  binding: ChartHistoryBinding,
  rowCount: number,
  scheduleTimeout: (cb: () => void, ms: number) => unknown = setTimeout,
  cancelTimeout: (handle: unknown) => void = (h) => {
    clearTimeout(h as ReturnType<typeof setTimeout>);
  }
): ChartHistoryHarvest {
  const listeners = new Set<() => void>();
  let harvested: ReadonlyMap<string, readonly PanelRow[]> = new Map();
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

  const start = (): void => {
    inFlight?.close();
    const rows = new Map<string, PanelRow>();
    // Unknown until SUBSCRIBED; until then no row count can complete the harvest, so only the
    // timeout can — which is the correct behaviour for a server that never confirms.
    let expected: number | undefined;
    let settled = false;
    const channel = connection.subscribe({
      tableRef: binding.table,
      sort: [{ column: binding.orderColumn, dir: 'desc' }],
      first: 0,
      last: Math.max(0, rowCount - 1),
    });
    const done = (): void => {
      if (settled) {
        return;
      }
      settled = true;
      current.close();
      finish(rows);
    };
    const timer = scheduleTimeout(done, HARVEST_TIMEOUT_MS);
    const offSubscribed = channel.onSubscribed((info) => {
      expected = Math.min(info.totalRows, rowCount);
      if (rows.size >= expected) {
        done(); // an empty or already-complete window
      }
    });
    const offDelta = channel.onDelta((delta) => {
      for (const row of delta.upserts) {
        rows.set(row.key, { key: row.key, index: row.index, fields: row.fields });
      }
      if (expected !== undefined && rows.size >= expected) {
        done();
      }
    });
    // A rejected history read (RBAC, a table this principal cannot see) is not a chart error: seed
    // nothing and let the chart accrue its points live, exactly as it did before this feature.
    const offReject = channel.onReject(() => {
      done();
    });
    const current = {
      channel,
      close: () => {
        if (inFlight?.channel === channel) {
          inFlight = null;
        }
        cancelTimeout(timer);
        offSubscribed();
        offDelta();
        offReject();
        channel.unsubscribe();
      },
    };
    inFlight = current;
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
    dispose: () => {
      inFlight?.close();
      listeners.clear();
    },
  };
}
