/**
 * The table view: binds a metadata `table` view to the data plane. Given a panel container, it opens
 * a subscription through the {@link ConnectionClient}, feeds decoded deltas into a {@link PanelStore},
 * and renders a vanilla {@link SolisGrid} over that store — all imperative, outside React (doc 05:
 * the data plane bypasses React). It returns a disposer the layout runs when the panel closes.
 *
 * Columns come from the view's configured `columns`; when the view configures none, the grid renders
 * the runtime SUBSCRIBED schema instead — the only correct default for virtual tables, whose schema
 * is derived from the pipeline rather than a static column list (doc 07).
 */
import {
  SolisGrid,
  parseGridViewState,
  resizeColumn,
  resolveColumnModel,
  type GridColumn,
  type GridViewState,
  type TableViewConfig,
} from '@soliscode/components';
import { PanelStore, type ConnectionClient, type SortSpec } from '@soliscode/connection';

import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';

const INITIAL_VIEWPORT_ROWS = 50;
const STREAM_CADENCE_MS = 100;
const ROW_HEIGHT_PX = 24;
const OVERSCAN_ROWS = 10;

/** A table view with no parsed config (shouldn't occur for a table panel) renders the full schema. */
const EMPTY_TABLE_CONFIG: TableViewConfig = {
  columns: [],
  columnGroups: [],
  editable: [],
  userFilter: false,
  search: false,
  defaultSort: [],
};

/**
 * Mounts a table view into `container` and returns a disposer. The grid is built once the SUBSCRIBED
 * schema arrives (so empty-column views can use the runtime schema); deltas stream into the store
 * meanwhile. A rejected subscription replaces the panel with its reason rather than failing silently.
 */
export function mountTableView(
  container: HTMLElement,
  view: ViewModel,
  connection: ConnectionClient,
  host?: PanelHost
): () => void {
  if (!view.table) {
    container.textContent = `View "${view.id}" is a table view with no bound table.`;
    return () => {};
  }

  const store = new PanelStore();
  // This panel owns the complete GridViewState (the host's setViewState replaces, not merges): seed it
  // from the persisted overlay so a sort write preserves column-layout state that later slices add.
  let viewState: GridViewState = parseGridViewState(host?.initialViewState);
  // Restore the user's persisted sort before subscribing (so the first SUBSCRIBE carries it, rather
  // than subscribing on the default sort and then correcting); fall back to the view's default sort.
  const sort: SortSpec[] =
    viewState.sort ?? view.defaultSort.map((spec) => ({ column: spec.column, dir: spec.dir }));
  const channel = connection.subscribe({
    tableRef: view.table,
    sort,
    first: 0,
    last: INITIAL_VIEWPORT_ROWS - 1,
    cadenceMs: STREAM_CADENCE_MS,
  });

  let grid: SolisGrid | undefined;
  const offDelta = channel.onDelta((delta) => {
    store.applyDelta(delta);
  });
  const offSubscribed = channel.onSubscribed((info) => {
    // Build the grid once, when the schema is known; later SUBSCRIBED echoes (e.g. after a resort)
    // must not rebuild it.
    if (grid) {
      return;
    }
    // Resolve the column model from the view's config, the live schema (authoritative), and the
    // persisted overlay: order, visibility, widths, alignment, titles (groups render in a later slice).
    const model = resolveColumnModel(
      view.tableConfig ?? EMPTY_TABLE_CONFIG,
      info.schema.map((column) => column.id),
      viewState
    );
    const columns: GridColumn[] = model.leaves.map((leaf) => {
      const column: GridColumn = { id: leaf.id, title: leaf.title, flashOnChange: leaf.flashOnChange };
      if (leaf.width !== undefined) {
        column.width = leaf.width;
      }
      if (leaf.align !== undefined) {
        column.align = leaf.align;
      }
      return column;
    });

    const firstSort = sort[0];
    grid = new SolisGrid(container, store, {
      columns,
      headerRows: model.headerRows,
      rowHeight: ROW_HEIGHT_PX,
      overscan: OVERSCAN_ROWS,
      initialSort: firstSort ? { column: firstSort.column, dir: firstSort.dir } : undefined,
      onViewport: (first, last) => {
        channel.setViewport(first, last);
      },
      onSort: (column, dir) => {
        channel.updateSort([{ column, dir }]);
        // Write the WHOLE state (setViewState replaces) so any persisted column layout survives.
        viewState = { ...viewState, sort: [{ column, dir }] };
        host?.setViewState(viewState);
      },
      onColumnResize: (column, width) => {
        // A client-only column-layout op: persist the new width; no subscription round-trip.
        viewState = resizeColumn(viewState, column, width);
        host?.setViewState(viewState);
      },
    });
  });
  const offReject = channel.onReject((rejection) => {
    container.textContent = `Subscription to "${view.table ?? ''}" rejected: ${rejection.message} (code ${String(rejection.code)}).`;
  });

  return () => {
    offDelta();
    offSubscribed();
    offReject();
    channel.unsubscribe();
    grid?.destroy();
  };
}
