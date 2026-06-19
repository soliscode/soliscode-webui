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
import { SolisGrid, type GridColumn } from '@soliscode/components';
import {
  PanelStore,
  type ConnectionClient,
  type DecodedColumn,
  type SortSpec,
} from '@soliscode/connection';

import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';

const INITIAL_VIEWPORT_ROWS = 50;
const STREAM_CADENCE_MS = 100;
const ROW_HEIGHT_PX = 24;
const OVERSCAN_ROWS = 10;

/** Turns `bidSize` → `Bid Size`, `price` → `Price`: column refs/ids carry no title in metadata. */
export function humanizeColumnTitle(ref: string): string {
  const spaced = ref
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replace(/[_-]+/g, ' ')
    .trim();
  return spaced.charAt(0).toUpperCase() + spaced.slice(1);
}

/**
 * The grid columns for a table view: the view's configured columns (ref → grid column id, with its
 * flash flag), or — when the view configures none — every column of the runtime SUBSCRIBED schema.
 */
export function resolveGridColumns(view: ViewModel, schema: DecodedColumn[]): GridColumn[] {
  if (view.columns.length > 0) {
    return view.columns.map((column) => ({
      id: column.ref,
      title: humanizeColumnTitle(column.ref),
      flashOnChange: column.flashOnChange,
    }));
  }
  return schema.map((column) => ({ id: column.id, title: humanizeColumnTitle(column.id) }));
}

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
  // Restore the user's persisted sort before subscribing (so the first SUBSCRIBE carries it, rather
  // than subscribing on the default sort and then correcting); fall back to the view's default sort.
  const persistedSort = parseSort(host?.initialViewState);
  const sort: SortSpec[] = persistedSort ?? view.defaultSort.map((spec) => ({ column: spec.column, dir: spec.dir }));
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
    const firstSort = sort[0];
    grid = new SolisGrid(container, store, {
      columns: resolveGridColumns(view, info.schema),
      rowHeight: ROW_HEIGHT_PX,
      overscan: OVERSCAN_ROWS,
      initialSort: firstSort ? { column: firstSort.column, dir: firstSort.dir } : undefined,
      onViewport: (first, last) => {
        channel.setViewport(first, last);
      },
      onSort: (column, dir) => {
        channel.updateSort([{ column, dir }]);
        host?.setViewState({ sort: [{ column, dir }] });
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

/** Defensively read a persisted `{ sort: SortSpec[] }` view state (from untrusted persisted JSON). */
function parseSort(state: unknown): SortSpec[] | undefined {
  if (typeof state !== 'object' || state === null) {
    return undefined;
  }
  const raw = (state as { sort?: unknown }).sort;
  if (!Array.isArray(raw)) {
    return undefined;
  }
  const sort: SortSpec[] = [];
  for (const entry of raw) {
    if (typeof entry !== 'object' || entry === null) {
      continue;
    }
    const column = (entry as { column?: unknown }).column;
    const dir = (entry as { dir?: unknown }).dir;
    if (typeof column === 'string' && column !== '') {
      sort.push({ column, dir: dir === 'desc' ? 'desc' : 'asc' });
    }
  }
  return sort.length > 0 ? sort : undefined;
}
