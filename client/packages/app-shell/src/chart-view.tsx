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
  SolisChart,
  serializeFilter,
  type ChartThemeSource,
  type ChartViewConfig,
  type ChartVisibility,
} from '@soliscode/components';
import {
  PanelStore,
  TIMESTAMP_COLUMN_TYPE,
  type ConnectionClient,
  type FrameScheduler,
  type SubscribeSpec,
  type SubscribedInfo,
} from '@soliscode/connection';
import { createRoot } from 'react-dom/client';

import type { ViewModel } from './interpreter.js';
import type { MountedView, PanelHost, ViewAdoptResult } from './panel-host.js';

/** Per-key series cap when a `seriesKey` view doesn't set one (the T10 fan-out bound). */
const DEFAULT_SERIES_CAP = 64;
/** Default conflation cadence for a chart subscription (charts.md T7). */
const DEFAULT_CHART_CADENCE_MS = 100;

/**
 * The SUBSCRIBE spec for a chart view (pure). The viewport bounds source rows, not the point history —
 * the chart accumulates that client-side in its SeriesBuffers. A chart with no `seriesKey` plots a
 * single source row's column(s) over time, so it windows ONE row: `update`-mode points then render in
 * chronological (x-monotonic) order, a clean line. A `seriesKey` view fans one row per key into its own
 * series (T10, issue #22), so it windows `seriesCap` rows.
 */
export function buildChartSubscribeSpec(tableRef: string, config: ChartViewConfig): SubscribeSpec {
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
  visibility?: ChartVisibility
): MountedView {
  const config = view.chartConfig;
  if (config === undefined || view.table === undefined) {
    container.textContent = `Chart view "${view.title}" is missing its chart configuration or a bound table.`;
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
  const offDelta = channel.onDelta((delta) => {
    store.applyDelta(delta);
  });
  // GAP / re-snapshot (data-layer.md): the worker is re-SUBSCRIBING after a gap → arm the store for an
  // atomic epoch swap; the swap commits on the following SUBSCRIBED echo. This drops the chart's old
  // series points (no mixed-epoch series, charts.md) — the seriesKey fan-out then reconciles on the next
  // notify (departed keys evicted, new keys added).
  const offResnapshot = channel.onResnapshot(() => {
    store.beginResnapshot();
  });
  const offSubscribed = channel.onSubscribed((info) => {
    store.commitResnapshot();
    resolveAxisUnitsFromSchema(info);
  });
  // Panel linking `resubscribe` (ADR-0016): a link filter overlay re-scopes the chart's subscription to
  // the linked instrument (e.g. symbol = AAPL); an empty/null overlay (unlink) restores the unscoped
  // subscription. The store + series reconcile to the new rows like any subscription change.
  const offLinkFilter = host?.link.onApplyFilter((clauses) => {
    // Clear-on-repoint for a single-series chart (issue #58 item 4): its one static feed accumulates by x
    // with no per-key eviction, so the prior instrument's points would bleed into the re-pointed scope.
    // Drop the prior scope's rows + points atomically before the new filter's rows arrive. The `seriesKey`
    // fan-out already evicts departed keys on reconcile — skip it there (it would drop a surviving key's
    // history) and let the reconcile do the clean-up.
    if (config.seriesKey === undefined) {
      store.repoint();
    }
    channel.updateFilter(serializeFilter(clauses && clauses.length > 0 ? { clauses } : undefined));
  });
  const root = createRoot(container);
  // Time-axis unit resolution, runtime fallback (#111): the interpreter resolves
  // `xAxis.microsToMillis` from DECLARED column types, but a virtual table's schema is
  // pipeline-derived (no declared columns), leaving the flag unresolved — and a wire `timestamp`
  // x would render 1000× off. The SUBSCRIBED schema is authoritative for what actually streams:
  // when the flag is unresolved and the runtime column is a timestamp, amend the config and
  // re-render — SolisChart re-inits on the new config object with fresh feeds (points buffered
  // in the first moments are rebuilt; rows are retained by the store). Never overrides an
  // interpreter-resolved value, and flips at most once.
  let liveConfig = config;
  const resolveAxisUnitsFromSchema = (info: SubscribedInfo): void => {
    if (liveConfig.xAxis.type !== 'time' || liveConfig.xAxis.microsToMillis !== undefined) {
      return;
    }
    const column = info.schema.find((c) => c.id === liveConfig.xAxis.column);
    if (column?.type === TIMESTAMP_COLUMN_TYPE) {
      liveConfig = { ...liveConfig, xAxis: { ...liveConfig.xAxis, microsToMillis: true } };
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
    root.render(
      <SolisChart
        store={store}
        config={liveConfig}
        theme={theme}
        host={host}
        visibility={visibility}
        raf={paintFrame.raf}
      />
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
      const nextSpec = buildChartSubscribeSpec(tableRef, nextConfig);
      if (nextSpec.last !== subscribeSpec.last || nextSpec.cadenceMs !== subscribeSpec.cadenceMs) {
        return 'needs-reload';
      }
      root.render(
        <SolisChart
          store={store}
          config={nextConfig}
          theme={theme}
          host={host}
          visibility={visibility}
          raf={paintFrame.raf}
        />
      );
      return 'adopted';
    },
  };
}
