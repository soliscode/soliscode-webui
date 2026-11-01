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
  buildEditParams,
  hideColumn,
  moveColumn,
  resetColumns,
  parseGridViewState,
  preflightEditBinding,
  resizeColumn,
  resolveColumnModel,
  serializeFilter,
  type RowActionColumn,
  setColumnPin,
  showColumn,
  type ClientNotification,
  type ColumnDescriptor,
  type ColumnModel,
  type CommandDefinition,
  type GridColumn,
  type GridFilter,
  type GridFilterClause,
  type GridViewState,
  type GridVisibility,
  type HeaderRow,
  type ResolvedLeafColumn,
  type TableViewConfig,
} from '@soliscode/components';
import {
  INITIAL_SUBSCRIPTION_STATE,
  PanelStore,
  type ConnectionClient,
  type FrameScheduler,
  type PanelRow,
  type SortSpec,
  type SubscribeSpec,
} from '@soliscode/connection';
import type { CommandTracker } from '@soliscode/data';
import type { ThemeEngine } from '@soliscode/theme';

import type { ViewScope } from './view-scope.js';
import type { ViewModel } from './interpreter.js';
import type { MountedView, PanelHost, ViewAdoptResult } from './panel-host.js';
import type { SelectionStore } from './selection-store.js';
import type { ViewStateStore } from './view-state-store.js';
import { asFlashDuration, SETTING_FLASH_DURATION_MS } from './view-settings.js';

/**
 * Server-side services the editable table needs, supplied by the shell as accessors (not captured
 * objects) so a tracker/catalog swap can't go stale (Codex review): the command catalog, the window's
 * command tracker, and the client notification raiser (reject/timeout surface in the notification panel).
 */
export interface TableEditingServices {
  getCommand(id: string): CommandDefinition | undefined;
  getTracker(): CommandTracker | null;
  raiseNotification(notification: ClientNotification): void;
  /**
   * A pack view's mount key against the LIVE model (ADR-0048 D2), by its `<panelId>/<viewId>` key, or
   * undefined when no live panel has that view. Absent: the host has no live model to fence against.
   */
  liveMountKey?(viewKey: string): string | undefined;
  /** The mount key of `view` against the live model's commands and tables (ADR-0048 D2). */
  mountKeyOf?(view: ViewModel): string;
  /** Whether the panel holding `viewKey` is badged for reload. */
  pendingReload?(viewKey: string): boolean;
}

const INITIAL_VIEWPORT_ROWS = 50;
const STREAM_CADENCE_MS = 100;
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
 * Map a SUBSCRIBED column type to the grid's filter input kind (tables.md T8). Mirrors the protocol
 * ColumnType ordinals (1 STRING, 2 INT64, 3 FLOAT64, 4 DECIMAL, 5 BOOL, 6 TIMESTAMP, 7 ENUM, 8 BYTES);
 * BOOL/BYTES get no filter input in the MVP.
 */
function filterKindFor(columnType: number | undefined): 'text' | 'number' | undefined {
  switch (columnType) {
    case 1: // STRING
    case 7: // ENUM
      return 'text';
    case 2: // INT64
    case 3: // FLOAT64
    case 4: // DECIMAL
    case 6: // TIMESTAMP
      return 'number';
    default:
      return undefined;
  }
}

/** Map a resolved leaf column to the grid's column shape (presentation only; data is server-windowed). */
function toGridColumn(leaf: ResolvedLeafColumn): GridColumn {
  const column: GridColumn = { id: leaf.id, title: leaf.title, flashOnChange: leaf.flashOnChange };
  if (leaf.width !== undefined) {
    column.width = leaf.width;
  }
  if (leaf.align !== undefined) {
    column.align = leaf.align;
  }
  if (leaf.pinned !== undefined) {
    column.pinned = leaf.pinned;
  }
  if (leaf.format !== undefined) {
    column.format = leaf.format;
  }
  return column;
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
  frames: FrameScheduler,
  host?: PanelHost,
  editing?: TableEditingServices,
  theme?: ThemeEngine,
  visibility?: GridVisibility,
  selectionStore?: SelectionStore,
  /**
   * Where this view publishes what it is SHOWING (ADR-0035 §4): source health and whether its rows
   * are a truncated prefix. The view owns the subscription; the toolbar renders the chrome; this is the seam
   * between them, and it exists because the previous seam (a per-frame callback on the channel) was
   * decoded by the worker and consumed by nothing for the whole life of the protocol.
   */
  viewStateStore?: ViewStateStore,
  onRowContextMenu?: (
    rowKey: string,
    row: PanelRow | undefined,
    clientX: number,
    clientY: number
  ) => void,
  /**
   * Inline row affordances (ADR-0029 §2 amendment): the synthetic action column's configuration,
   * built by app-shell from the action registry and passed straight through. This view stays free of
   * the registry, exactly as it does for the row context menu — the layering ADR-0019 established.
   */
  rowActions?: RowActionColumn,
  /**
   * The SCOPE this mount is for (ADR-0035), when the view declares params.
   *
   * Set once per mount and never changed: a re-scope is a different dataset, so the caller remounts
   * rather than mutating a live grid — which is the same "a re-point CLEARS" rule ADR-0035 §4 states
   * for the record view, arrived at by the cheapest honest route. Absent ⇒ an unscoped table, which
   * is every table that existed before this.
   */
  scope?: ViewScope
): MountedView {
  if (!view.table) {
    container.textContent = `View "${view.id}" is a table view with no bound table.`;
    return { dispose: () => {} };
  }

  // The grid's per-frame work is the store flush (the grid reacts to the post-flush notify; it has no
  // rAF of its own), so it registers ONE member on the shared window FrameScheduler.
  const storeFrame = frames.member();
  const store = new PanelStore(storeFrame.raf);
  // Throttle the store to 1 Hz keep-alive while the panel is hidden (a linked table is keepMounted, so it
  // stays mounted off-screen) — mirroring the chart's store gating (issue #55). setKeepAlive(false) on
  // re-show flushes the pending batch synchronously so the grid catches up.
  store.setKeepAlive(!(visibility?.visible ?? true));
  const offVisibility = visibility?.onChange((visible) => {
    store.setKeepAlive(!visible);
  });
  // This panel owns the complete GridViewState (the host's setViewState replaces, not merges): seed it
  // from the persisted overlay so a sort write preserves column-layout state that later slices add.
  let viewState: GridViewState = parseGridViewState(host?.initialViewState);
  // `let`, not `const`: an additive live metadata update (O8) swaps in a new table config, which the
  // `resolve()` closure below reads by reference — so updating this binding re-resolves the grid columns.
  let tableConfig = view.tableConfig ?? EMPTY_TABLE_CONFIG;
  // Restore the user's persisted sort before subscribing (so the first SUBSCRIBE carries it, rather
  // than subscribing on the default sort and then correcting); fall back to the view's default sort.
  const sort: SortSpec[] =
    viewState.sort ?? view.defaultSort.map((spec) => ({ column: spec.column, dir: spec.dir }));
  // The scope's filter clauses: the view's BASE scope (ADR-0033 §5). They ride the FIRST SUBSCRIBE,
  // as the record view's do, because nothing else is guaranteed to send them: the post-SUBSCRIBED
  // filter update fires only for a persisted user filter, a search or a link overlay, so a scope
  // left to it was served UNSCOPED whenever the user had none of those (#317).
  const baseFilter: GridFilter = { clauses: [...(scope?.clauses ?? [])] };
  const subscribeSpec: SubscribeSpec = {
    tableRef: view.table,
    sort,
    first: 0,
    last: INITIAL_VIEWPORT_ROWS - 1,
    cadenceMs: STREAM_CADENCE_MS,
    // The two channels (ADR-0035 §1): source params travel as `params` and must reach the source;
    // anything else the view scopes by stays a filter clause, as it always was.
    ...(scope !== undefined && Object.keys(scope.params).length > 0
      ? { params: scope.params }
      : {}),
    ...(baseFilter.clauses.length > 0 ? { filter: serializeFilter(baseFilter) } : {}),
  };
  // Tree view: send the hierarchy descriptor + the persisted expand set on SUBSCRIBE (doc 08 §Tree
  // views). The expand toggle UI (slice H4) mutates expandedKeys; here we just restore it.
  if (tableConfig.hierarchy) {
    subscribeSpec.hierarchyParentKey = tableConfig.hierarchy.parentKey;
    subscribeSpec.hierarchyExpand = viewState.expandedKeys ?? [];
  }
  const channel = connection.subscribe(subscribeSpec);

  let grid: SolisGrid | undefined;
  // Assigned once the grid is built (on SUBSCRIBED): re-resolve the grid's columns against the current
  // `tableConfig` + live schema + persisted layout, for an additive live metadata re-adoption (O8).
  let readoptColumns: (() => void) | undefined;
  // The live SUBSCRIBED schema's column ids, captured on the echo — the set the grid can actually render.
  // A re-adopted config that references a column not in this set needs a re-subscribe (→ reload).
  let liveSchemaIds: string[] | undefined;
  // Panel-scoped grid settings (ADR-0028 §5, #147). The grid is built lazily on the first SUBSCRIBED,
  // so a watcher cannot just call the setter and be done: a change landing before the grid exists would
  // be dropped and the grid then born from a stale value — the same lost-write shape as #146. Each
  // watcher therefore updates the captured value the CONSTRUCTOR reads *and* calls the setter when a
  // grid is already there. Both offs are released in `dispose`; the service outlives every panel.
  const settings = host?.settings;
  // Every read goes through the coercions, on BOTH paths and for the same two reasons (both found in
  // MR review):
  //  - a live metadata update that REMOVES a declaration deletes it from the service and notifies
  //    watchers, and an undeclared id resolves to `undefined`;
  //  - these ids are app-DECLARED, and `get<T>` is a type assertion rather than a check, so a document
  //    declaring `grid.flashDurationMs` as a string would put `'fast'` in the flash timer.
  // Either way the answer is the built-in default, which is where a table with no declaration starts.
  let flashDurationMs = asFlashDuration(settings?.get(SETTING_FLASH_DURATION_MS));
  const offFlashSetting = settings?.watch(SETTING_FLASH_DURATION_MS, (value: unknown) => {
    flashDurationMs = asFlashDuration(value);
    grid?.setFlashDurationMs(flashDurationMs); // `undefined` restores the grid's own default
  });
  // Panel linking (ADR-0016): a link-origin selection from a consume reaction selects + scrolls the row
  // without re-broadcasting. Registered once; the grid is created lazily on SUBSCRIBED (null-checked).
  const offApply = host?.selection.onApply((sel) => {
    if (sel.match) {
      grid?.applyLinkSelectionByField(sel.match.field, sel.match.value);
    } else if (sel.rowKey !== undefined) {
      // Retained fallback: the highlight reaction now emits a field `match`, but a direct row-key
      // link selection is still honored (and keeps the key-based primitive live).
      grid?.applyLinkSelection(sel.rowKey);
    }
  });
  // The link filter overlay subscription (registered below, once rebuildAndApply is in scope).
  let offLinkFilter: (() => void) | undefined;
  // Re-read the grid's density row height on a density switch (theme-engine.md). The grid is created
  // lazily on SUBSCRIBED, so this null-checks it; font/padding update via CSS vars without JS.
  const offTheme = theme?.onChange((axis) => {
    if (axis === 'density') {
      grid?.refreshDensity();
    }
  });
  // Filter + search state (tables.md T8/T9). The initial SUBSCRIBE carries only the scope's base clauses
  // (none for an unscoped table); a persisted filter is applied as a post-SUBSCRIBED update so a stale
  // one can't wedge the panel — it just reverts.
  // committedFilter is the combined (per-column AND + search OR) filter the server is believed to hold;
  // pendingRevert is the value to roll back to on a reject. columnFilter/searchQuery are the two UI inputs
  // that combine into it.
  let committedFilter: GridFilter = baseFilter;
  let columnFilter: GridFilter = { clauses: [] };
  let searchQuery = '';
  // The user's committed filter/search that the server last accepted — tracked SEPARATELY from the
  // combined `committedFilter` so a reject rollback restores the user's OWN state, never the effective
  // (user AND link) filter (#74). `pendingRevert*` snapshot the previous committed user state for a
  // single-pending rollback. Cloned, never aliased, so a later in-place mutation can't corrupt a snapshot.
  let committedUserFilter: GridFilter = { clauses: [] };
  let committedSearch = '';
  let pendingRevertUser: GridFilter = { clauses: [] };
  let pendingRevertSearch = '';
  // Panel-linking filter overlay (ADR-0016 consume `filter`): link clauses ANDed onto the user filter
  // in the effective SUBSCRIBE_UPDATE; never persisted into viewState. Cleared on unlink.
  let linkFilter: GridFilterClause[] = [];
  // The searchable text columns (resolved once the schema arrives, inside onSubscribed). Lifted here so
  // the reject handler can recompute the effective filter too — both build it via buildCombined.
  let searchableColumns: string[] = [];
  /**
   * Set the search query from a NON-GESTURE writer, keeping the box's visibility consistent with it.
   *
   * The invariant is one sentence — a non-empty query means the server IS filtered, so the control that
   * clears it has to be on screen — and it gets ONE home, because its two writers sit in different
   * places and patching the first alone is how the second was missed:
   *
   *   - the persisted restore at mount (tables.md T10);
   *   - the reject rollback, where `pendingRevertSearch` can re-apply a query the box no longer shows:
   *     open the box, type something the server refuses, press Escape before the reject lands, and the
   *     rollback would otherwise filter the server behind a hidden, empty-looking box.
   *
   * `revealSearch`, not `openSearch`: neither writer is a user gesture, so neither may move the caret.
   *
   * NOT for `onSearchChange` — that query came FROM the visible box, and writing it back would fight
   * the user's own typing (and cancel the debounce that delivered it).
   */
  const setSearchQuery = (query: string): void => {
    searchQuery = query;
    grid?.setSearch(query);
    if (query !== '') {
      grid?.revealSearch();
    }
  };
  /**
   * A Search press that arrived before the box existed (#223). Latched, not dropped: a press that does
   * nothing at all is the one thing this control must never be. Consumed unconditionally once the grid
   * is built, so it cannot wedge.
   */
  let pendingOpenSearch = false;
  /**
   * The Search control's effect — shared by the shell's dispatch and by a latched early press, so the
   * early one gets the same diagnosis rather than a quieter path.
   *
   * The MODEL decides whether the control is OFFERED (`viewIsSearchable`), and it has a blind spot: a
   * VIRTUAL table declares no column types, so for one of those the guard sees the `searchable` FLAG and
   * nothing else — never whether the pipeline's output column is text. That is also the one case #223's
   * publish rule deliberately does not refuse, the output schema belonging to pipeline reconcile.
   *
   * So where the flag is wrong the box was never built, and a press would otherwise do NOTHING. Say it
   * instead, here, where the SUBSCRIBED schema has finally made it knowable: an inert control that
   * explains itself is recoverable by its author, and a silent one is the button that lies about what it
   * can do.
   *
   * `focus` is explicit at both call sites rather than defaulted, so neither can forget to decide: a
   * live press takes the caret, a press LATCHED before the box existed does not if the view has since
   * been hidden — the same reason the chord ignores a hidden view.
   */
  const openSearchNow = (focus: boolean): void => {
    if (grid === undefined) {
      pendingOpenSearch = true;
      return;
    }
    if (!grid.canSearch()) {
      setStatus(
        'This view declares a search, but none of its searchable columns holds text — ' +
          'full search matches with "contains".'
      );
      return;
    }
    if (focus) {
      grid.openSearch();
    } else {
      grid.revealSearch();
    }
  };
  // The effective server filter = the user's per-column clauses (AND) + the link overlay clauses (AND) +
  // the search query (OR `contains` over searchable columns). The link clauses ride the wire filter but
  // are NEVER written into viewState or the committed USER state, so leaving the channel or a reject
  // rollback restores the user's own filter (#74).
  const buildCombined = (
    user: GridFilter,
    search: string,
    link: GridFilterClause[]
  ): GridFilter => {
    const anyOf =
      search !== '' && searchableColumns.length > 0
        ? searchableColumns.map((col) => ({
            column: col,
            op: 'contains' as const,
            values: [search],
          }))
        : [];
    // The scope's non-source clauses AND onto everything (ADR-0033 §5: a param scope is the view's
    // BASE scope; a user filter and the search box AND onto it and may never widen past it). They are
    // first so the base reads first, and they are never written into viewState — leaving a link or
    // rolling back a reject must not be able to drop them.
    return { clauses: [...(scope?.clauses ?? []), ...user.clauses, ...link], anyOf };
  };
  const offDelta = channel.onDelta((delta) => {
    store.applyDelta(delta);
  });
  // GAP / re-snapshot (data-layer.md): arm the store on the worker's re-SUBSCRIBE signal (keep stale rows
  // rendered, status → gap_recovering); the swap commits on the re-SUBSCRIBED echo handled below.
  const offResnapshot = channel.onResnapshot(() => {
    store.beginResnapshot();
  });

  // ── Editing (server-authoritative) ──────────────────────────────────────────────────────────────
  // Preflight each binding against the command catalog: only a valid binding makes its column editable;
  // a misconfigured one is logged and the column stays read-only (never submit an incomplete command).
  const bindingByColumn = new Map(tableConfig.editable.map((bind) => [bind.column, bind]));
  const editableIds = new Set<string>();
  if (editing) {
    for (const bind of tableConfig.editable) {
      const pre = preflightEditBinding(bind, editing.getCommand(bind.command));
      if (pre.editable) {
        editableIds.add(bind.column);
      } else {
        console.warn(`[table-view] ${pre.error ?? 'invalid edit binding'}`);
      }
    }
  }
  // A table-view-local edit status region (the PanelHost has no status API yet); an absolute overlay
  // shown only on an edit error. Restored on dispose.
  const previousContainerPosition = container.style.position;
  container.style.position = 'relative';
  /**
   * Cmd/Ctrl+F opens this view's server-side search (#223).
   *
   * Bound on the VIEW's container, not on the document and not in the grid. Not the document, because
   * with two table panels open a document-level chord has no answer to "whose search?" — scoping it to
   * the focused view answers it by construction. Not the grid, because `@soliscode/components` must
   * not reach into the shell to dispatch, and the view is what owns the search state anyway.
   *
   * It tracks whether the view CAN search, never whether the toolbar button happens to be pinned: a
   * chord that stops working because someone unpinned a control would be baffling. Where the view
   * cannot search the event is left alone, so the browser's own find still happens — which is the
   * right fallback, not a swallowed key.
   */
  const onFindChord = (event: KeyboardEvent): void => {
    if (!(event.metaKey || event.ctrlKey) || (event.key !== 'f' && event.key !== 'F')) {
      return;
    }
    if (event.defaultPrevented || grid === undefined || !grid.canSearch()) {
      return;
    }
    if (visibility !== undefined && !visibility.visible) {
      // A `keepMounted` panel hidden behind another tab keeps its DOM, and dockview hides with
      // `visibility` rather than detaching (#170) — so it can still hold the focus. Consuming the key
      // there would open a box nobody can see and suppress the find the user actually wanted. Falling
      // through is also why this needs no latch, unlike the button: the browser's own find runs.
      return;
    }
    event.preventDefault();
    grid.openSearch();
  };
  container.addEventListener('keydown', onFindChord);
  const statusEl = document.createElement('div');
  statusEl.className = 'sc-table-status';
  statusEl.setAttribute('role', 'status');
  Object.assign(statusEl.style, {
    position: 'absolute',
    left: '0',
    right: '0',
    bottom: '0',
    display: 'none',
    padding: '2px 8px',
    // Themed status strip: an elevated surface carries a semantic text colour (error/info) so the
    // overlay re-themes in dark mode. Light-mode tints kept as the var() fallbacks (ADR-0020).
    background: 'var(--sc-color-bg-elevated, #fde8e8)',
    color: 'var(--sc-color-error, #900)',
    // font-size only; the family comes from the document root (#225).
    fontSize: '12px',
    zIndex: '5',
  });
  container.appendChild(statusEl);
  // The strip shows transient messages (edit/filter errors, red) but a gap re-snapshot takes precedence
  // with a neutral "Recovering…" indicator (data-layer.md: the store keeps stale rows rendered until the
  // atomic swap). Tracking both separately means recovery doesn't clobber a pending error and vice-versa.
  let recovering = false;
  let statusMessage = '';
  const renderStatus = (): void => {
    if (recovering) {
      statusEl.textContent = 'Recovering…';
      statusEl.style.background = 'var(--sc-color-bg-elevated, #e8f0fe)';
      statusEl.style.color = 'var(--sc-color-info, #1a4d8f)';
      statusEl.style.display = 'block';
      return;
    }
    statusEl.textContent = statusMessage;
    statusEl.style.background = 'var(--sc-color-bg-elevated, #fde8e8)';
    statusEl.style.color = 'var(--sc-color-error, #900)';
    statusEl.style.display = statusMessage === '' ? 'none' : 'block';
  };
  const setStatus = (message: string): void => {
    statusMessage = message;
    renderStatus();
  };
  // What this subscription is showing — one current-value object merging the source's health with
  // this subscription's own data state. Pushed straight to the store the view toolbar renders from.
  const offSubState = channel.onState((state) => {
    viewStateStore?.set(state);
  });
  const offStatus = store.onStatusChange(() => {
    recovering = store.status() === 'gap_recovering';
    renderStatus();
  });

  // Marked cells tracked by rowKey → column → kind. A `pending` mark is the in-flight + double-submit
  // guard (edit-1 won't reopen a pending cell), so it is NEVER pruned — it's cleared only when its
  // command settles. A `rejected` mark IS pruned when its row leaves the store window (bounds the
  // grid's keyed state without breaking within-window recycle, where the row stays in the store).
  const markedCells = new Map<string, Map<string, 'pending' | 'rejected'>>();
  const rowPresent = (rowKey: string): boolean => store.rows().some((row) => row.key === rowKey);
  const markCell = (
    rowKey: string,
    columnId: string,
    state: 'pending' | 'rejected' | null,
    message?: string
  ): void => {
    grid?.setCellState(rowKey, columnId, state, message);
    if (state === null) {
      const columns = markedCells.get(rowKey);
      columns?.delete(columnId);
      if (columns && columns.size === 0) {
        markedCells.delete(rowKey);
      }
    } else {
      let columns = markedCells.get(rowKey);
      if (!columns) {
        columns = new Map();
        markedCells.set(rowKey, columns);
      }
      columns.set(columnId, state);
    }
  };

  const handleEdit = (rowKey: string, columnId: string, value: string): void => {
    const bind = bindingByColumn.get(columnId);
    const command = bind ? editing?.getCommand(bind.command) : undefined;
    if (!bind || !command || !editing) {
      return;
    }
    const row = store.rows().find((candidate) => candidate.key === rowKey);
    if (!row) {
      return;
    }
    const built = buildEditParams(bind, command, value, row.fields);
    if (!built.ok) {
      markCell(rowKey, columnId, 'rejected', built.message); // client-side block — no submit
      setStatus(built.message);
      return;
    }
    const tracker = editing.getTracker();
    if (!tracker) {
      return;
    }
    setStatus('');
    markCell(rowKey, columnId, 'pending'); // sent/acked stay pending; no optimistic value
    // On a terminal outcome whose row has since left the window, surface the notification/status but
    // don't re-mark the (unrendered) cell — that would resurrect pruned, off-window state.
    const settleCell = (state: 'rejected', message: string): void => {
      if (rowPresent(rowKey)) {
        markCell(rowKey, columnId, state, message);
      } else {
        markCell(rowKey, columnId, null); // clear the pending mark; nothing to show off-window
      }
    };
    const handle = tracker.submit(command.id, built.params, { timeoutMs: command.timeoutMs });
    handle.onChange((state) => {
      if (state.phase === 'result') {
        markCell(rowKey, columnId, null); // the authoritative value arrives as a DELTA
      } else if (state.phase === 'reject') {
        const fieldError = state.fieldErrors.find((error) => error.field === bind.valueParam);
        const message = fieldError?.message ?? state.message;
        settleCell('rejected', message);
        setStatus(message);
        editing.raiseNotification({
          severity: 'error',
          title: `Edit rejected: ${columnId}`,
          body: message,
        });
      } else if (state.phase === 'timeout') {
        const message =
          command.unknownOutcomeGuidance ?? 'The edit timed out — its outcome is unknown.';
        settleCell('rejected', message);
        setStatus(message);
        editing.raiseNotification({
          severity: 'warning',
          title: `Edit timed out: ${columnId}`,
          body: message,
        });
      }
    });
  };

  // Prune REJECTED marks whose row left the store window (pending marks are in-flight — never pruned;
  // they clear when their command settles). Within-window recycle keeps the row, so it isn't pruned.
  const offPrune = store.onChange(() => {
    if (markedCells.size === 0) {
      return;
    }
    const present = new Set(store.rows().map((candidate) => candidate.key));
    for (const [rowKey, columns] of [...markedCells]) {
      if (present.has(rowKey)) {
        continue;
      }
      for (const [columnId, kind] of [...columns]) {
        if (kind === 'rejected') {
          markCell(rowKey, columnId, null);
        }
      }
    }
  });

  // Tree expand/collapse (slice H4): the client holds no tree — a caret toggle mutates the persisted
  // expand set, re-points the caret immediately (optimistic), and sends a full-state SUBSCRIBE_UPDATE;
  // the server re-flattens and streams the membership change (children entering/leaving) as a DELTA.
  const toggleExpand = (rowKey: string, expand: boolean): void => {
    const expanded = new Set(viewState.expandedKeys ?? []);
    if (expand) {
      expanded.add(rowKey);
    } else {
      expanded.delete(rowKey);
    }
    const expandedKeys = [...expanded];
    viewState = { ...viewState, expandedKeys };
    host?.setViewState(viewState);
    channel.updateExpanded(expandedKeys);
    grid?.setExpandedKeys(expandedKeys);
  };

  const offSubscribed = channel.onSubscribed((info) => {
    // Commit any armed gap re-snapshot (this echo confirms the new epoch — drives the atomic swap even
    // when the new snapshot is empty). A no-op unless recovering, so an ordinary resort echo is ignored.
    // Must run BEFORE the grid guard: the echo arrives with the grid already built.
    store.commitResnapshot();
    // Build the grid once, when the schema is known; later SUBSCRIBED echoes (e.g. after a resort)
    // must not rebuild it.
    if (grid) {
      return;
    }
    // The live schema is authoritative for which columns exist; resolve the column model against the
    // persisted overlay (order, visibility, widths, alignment, groups) — re-run on a column-layout op.
    const schemaIds = info.schema.map((column) => column.id);
    liveSchemaIds = schemaIds; // publish for readopt's "column not in the live schema → reload" check
    const schemaTypeById = new Map(info.schema.map((column) => [column.id, column.type]));
    // The server rejects a filter on a hierarchical (tree) subscription (tree+filter is unsupported), so
    // don't render filter/search controls for a tree view — they could only ever fail.
    const userFilterEnabled = tableConfig.userFilter && tableConfig.hierarchy === undefined;
    const resolve = (): ColumnModel => resolveColumnModel(tableConfig, schemaIds, viewState);
    const view3 = (
      model: ColumnModel
    ): { columns: GridColumn[]; headerRows: HeaderRow[]; menu: ColumnDescriptor[] } => ({
      columns: model.leaves.map((leaf) => {
        const column = toGridColumn(leaf);
        if (editableIds.has(leaf.id)) {
          column.editable = true; // a preflighted binding made this column editable
        }
        // The runtime type, so the grid can resolve this column's formatter (ADR-0034). The same
        // route `filterKind` takes below and for the same reason: the type is known here, once, at
        // column-build time — never per cell.
        const columnType = schemaTypeById.get(leaf.id);
        if (columnType !== undefined) {
          column.type = columnType;
        }
        if (userFilterEnabled) {
          const kind = filterKindFor(columnType);
          if (kind) {
            column.filterKind = kind; // renders this column's filter input
          }
        }
        return column;
      }),
      headerRows: model.headerRows,
      menu: model.allColumns,
    });

    // Full-text search (tables.md T9): the searchable text columns the search box ORs `contains` over.
    // Assigns the lifted `searchableColumns` (declared above so the reject handler shares it).
    searchableColumns = tableConfig.columns
      .filter((c) => c.searchable && filterKindFor(schemaTypeById.get(c.ref)) === 'text')
      .map((c) => c.ref);
    const searchEnabled =
      tableConfig.search && searchableColumns.length > 0 && tableConfig.hierarchy === undefined;

    // Persist the user's OWN filter/search (never the combined), send the effective combined, and record
    // both the combined (for the reject comparison) and the user state (for a clean rollback).
    //
    // `fromUserEdit` advances the rollback floor (`pendingRevert*`) ONLY for an actual user edit. A
    // link-only overlay change (host-driven, the user state unchanged) must NOT touch the floor: otherwise
    // a reject after an intervening link change would revert to the wrong user filter, or trip the
    // loop-guard and drop both the user state and the link (#74 High).
    const rebuildAndApply = (fromUserEdit: boolean): void => {
      const combined = buildCombined(columnFilter, searchQuery, linkFilter);
      if (fromUserEdit) {
        pendingRevertUser = committedUserFilter;
        pendingRevertSearch = committedSearch;
      }
      committedFilter = combined;
      committedUserFilter = { clauses: [...columnFilter.clauses] }; // clone — not an alias of columnFilter
      committedSearch = searchQuery;
      viewState = {
        ...viewState,
        filter: columnFilter.clauses.length > 0 ? columnFilter : undefined,
        search: searchQuery || undefined,
      };
      host?.setViewState(viewState);
      channel.updateFilter(serializeFilter(combined));
      setStatus('');
    };
    const onColumnFilter = (filter: GridFilter): void => {
      columnFilter = filter;
      rebuildAndApply(true);
    };
    const onSearch = (query: string): void => {
      searchQuery = query;
      rebuildAndApply(true);
    };
    // Persist viewState, re-resolve, and rebuild the grid — the shared tail of every column-layout op.
    const applyLayoutChange = (): void => {
      host?.setViewState(viewState);
      const next = view3(resolve());
      grid?.setColumns(next.columns, next.headerRows, next.menu);
      // Re-assert the authoritative per-column filter onto the rebuilt row: hiding/showing columns can
      // drop or re-add their inputs, so the committed filter (which the server still holds) is restored
      // here rather than left to the grid's best-effort preservation across the column swap.
      grid?.setFilter(columnFilter);
    };
    // Re-adopt an additive table-config change (O8): re-resolve columns against the swapped-in config +
    // live schema and set them on the grid in place — like a column-layout op, but driven by metadata,
    // so it does NOT persist view state. Editable bindings are captured at mount, so a newly-editable
    // column appears here but gains editing only on a panel reload (an accepted limit of in-place adoption).
    readoptColumns = (): void => {
      const next = view3(resolve());
      grid?.setColumns(next.columns, next.headerRows, next.menu);
      grid?.setFilter(columnFilter);
    };
    const initial = view3(resolve());

    const firstSort = sort[0];
    grid = new SolisGrid(container, store, {
      columns: initial.columns,
      headerRows: initial.headerRows,
      columnMenu: initial.menu,
      // No fixed rowHeight: the grid derives it from the density token (--sc-row-height) and re-reads on
      // a density switch (wired below) — so changing density visibly resizes the rows.
      overscan: OVERSCAN_ROWS,
      initialSort: firstSort ? { column: firstSort.column, dir: firstSort.dir } : undefined,
      hierarchical: tableConfig.hierarchy !== undefined,
      expandedKeys: viewState.expandedKeys ?? [],
      onToggleExpand: tableConfig.hierarchy ? toggleExpand : undefined,
      onFilterChange: userFilterEnabled ? onColumnFilter : undefined,
      searchable: searchEnabled,
      onSearchChange: searchEnabled ? onSearch : undefined,
      // Row flash highlight duration (#147). `undefined` leaves the grid's own 400 ms default, which is
      // what an app that declares no `grid.flashDurationMs` gets.
      flashDurationMs,
      // Keyboard navigation + a single focused cell (tables.md T23) and multi-row selection + clipboard
      // (T20). Selection is keyed by rowKey (survives re-sort) but viewport-scoped for the MVP.
      keyboardNavigation: true,
      selectionMode: 'multiple',
      // Skip the grid's DOM render while the panel is hidden (a linked table is keepMounted, so it stays
      // mounted off-screen) — mirroring the chart's paint gating (issue #55).
      visibility,
      onCellEdit: editing ? handleEdit : undefined,
      // Panel linking (ADR-0016): a user row selection is reported to the host so the emit wiring can
      // broadcast it; a link-origin selection is applied via grid.applyLinkSelection (no re-report).
      onSelectionChange: host
        ? (rowKey, row) => {
            host.selection.report({ rowKey, row });
          }
        : undefined,
      // Feed the per-view selection store (ADR-0019 Phase B action enablement) — fires only on a genuine
      // selection-set change, so it stays off the data-plane hot path.
      onSelectionSetChange: selectionStore
        ? (snapshot) => {
            selectionStore.set(snapshot);
          }
        : undefined,
      // Row right-click → the row action menu (ADR-0019 Phase B B4b). The grid selects the row + gives
      // its position; the shell opens the menu for this view's scope.
      onRowContextMenu,
      ...(rowActions ? { rowActions } : {}),
      // Full-table type-ahead fallback (#53): a keyboard prefix that matches no loaded row asks the
      // server to locate the first match in the full sorted order. Flat views only — a tree view has no
      // server order tree (the query would always miss), so the round-trip is skipped for hierarchies.
      onLocate:
        tableConfig.hierarchy === undefined
          ? (prefix, column, fromIndex, forward) =>
              channel.locate(column, prefix, fromIndex, forward)
          : undefined,
      // Range-selection across an unloaded anchor (#53 slice 2): a Shift range whose anchor scrolled out
      // asks the server for the span's keys. Flat views only — a tree view has no server order tree.
      onRange:
        tableConfig.hierarchy === undefined
          ? (anchorKey, targetKey) => channel.range(anchorKey, targetKey)
          : undefined,
      onRangeTooLarge: (spanCount) => {
        editing?.raiseNotification({
          severity: 'info',
          title: 'Range too large to select',
          body: `That range spans ${spanCount.toLocaleString()} rows — select a smaller range.`,
        });
      },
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
      onColumnReorder: (draggedId, targetId, position) => {
        // Client-only: apply the semantic move to the LOGICAL order (render order moves pins to the
        // edges), re-resolve, and rebuild. No subscription round-trip.
        const logicalOrder = resolve().allColumns.map((descriptor) => descriptor.id);
        viewState = moveColumn(viewState, logicalOrder, draggedId, targetId, position);
        applyLayoutChange();
      },
      onColumnsReset: () => {
        // Drop the whole column-layout overlay (tables.md T12, #230) and re-resolve: order, widths,
        // visibility and pins all fall back to what the view declares. Client-only, like every other
        // column-layout op — no subscription round-trip.
        viewState = resetColumns(viewState);
        applyLayoutChange();
      },
      onColumnVisibilityChange: (column, visible) => {
        // Client-only hide/show. Hiding normalizes columnOrder to the current full order so the hidden
        // column keeps its place; showing restores it from that order.
        viewState = visible
          ? showColumn(viewState, column)
          : hideColumn(
              viewState,
              column,
              resolve().allColumns.map((descriptor) => descriptor.id)
            );
        applyLayoutChange();
      },
      onColumnPinChange: (column, pin) => {
        // Client-only pin/unpin (tables.md T11/T12): persist the override; resolveColumnModel re-derives
        // render order (left → centre → right). No subscription round-trip.
        viewState = setColumnPin(viewState, column, pin);
        applyLayoutChange();
      },
    });
    // Restore a persisted filter + search into the inputs and apply them as a post-SUBSCRIBED update (so
    // an initial bad/stale filter reverts rather than wedging the panel).
    if (userFilterEnabled || searchEnabled) {
      // Restore ONLY the part whose control is actually rendered: otherwise a persisted column filter
      // would apply invisibly when only search is enabled (no filter row to show/clear it), and a
      // persisted search would apply with no search box to surface it.
      columnFilter = userFilterEnabled ? (viewState.filter ?? { clauses: [] }) : { clauses: [] };
      grid.setFilter(columnFilter);
      // Through `setSearchQuery`, which reveals the box for a non-empty query: since #223 it is
      // COLLAPSED by default, so "its control is rendered" is no longer free.
      setSearchQuery(searchEnabled ? (viewState.search ?? '') : '');
      if (columnFilter.clauses.length > 0 || searchQuery !== '') {
        rebuildAndApply(true);
      }
    }
    if (pendingOpenSearch) {
      // A press that arrived before the box existed, honoured now that it does — after the restore, so
      // the two cannot fight over the box.
      //
      // If the view has been HIDDEN since that press, the press is stale: reveal the box for the user's
      // return rather than pull the caret into a panel they are no longer looking at. Without this the
      // latch would steal focus where the chord, two screens up, deliberately will not — and an
      // inconsistency between two entry points to the same box is the kind that gets found later.
      pendingOpenSearch = false;
      openSearchNow(visibility === undefined || visibility.visible);
    }
    // Panel linking (ADR-0016): apply a link filter overlay (AND with the user filter) or clear it on
    // unlink. Registered AFTER the persisted filter/search restore above (#77 High): the overlay retains
    // and REPLAYS its latest value on registration, so registering earlier would fire rebuildAndApply with
    // an empty (not-yet-restored) user filter and clobber the persisted one. A link change is NOT a user
    // edit, so it doesn't advance the rollback floor.
    offLinkFilter = host?.link.onApplyFilter((clauses) => {
      linkFilter = clauses ?? [];
      rebuildAndApply(false);
    });
  });
  const offReject = channel.onReject((rejection) => {
    // A non-terminal reject is a rejected SUBSCRIBE_UPDATE (the live stream stays) — in practice an
    // invalid filter/search. Revert to the last good state and keep the grid, rather than replacing the
    // panel. Re-derive the two UI inputs from the committed combined filter so later edits build on it.
    if (!rejection.terminal) {
      // Revert to the last-good USER state (never the combined — that's how the link filter used to leak
      // into the persisted user filter, #74). Restore the user's columnFilter/searchQuery from the pending
      // snapshot, then recompute the effective filter to resend FRESH from that reverted user state + the
      // CURRENT link overlay (not the old combined snapshot, which could carry a stale link — Codex). Edits
      // are only debounced, not strictly serialized, so with overlapping in-flight updates the revert
      // target can itself be a filter the server rejects; guard against re-sending the very filter that was
      // just rejected (which would loop: resend → reject → resend …) by falling back to the EMPTY user
      // state, whose resend is the view's BASE scope (no filter at all for an unscoped table), so any
      // further reject in a storm settles, never loops. The base is always accepted: the server compiles
      // an update's filter against the field types it stored once at SUBSCRIBE, and the SUBSCRIBE that
      // carried this same base was accepted (a terminal reject otherwise, never this branch).
      const rejected = serializeFilter(committedFilter);
      let revertUser: GridFilter = pendingRevertUser;
      let revertSearch = pendingRevertSearch;
      let resend = buildCombined(revertUser, revertSearch, linkFilter);
      if (serializeFilter(resend) === rejected) {
        revertUser = { clauses: [] };
        revertSearch = '';
        // The floor is the BASE scope, never an empty filter: the scope may never be widened past
        // (ADR-0033 §5), and an empty resend would serve every scope's rows (#317). The base is what
        // the SUBSCRIBE carried and the server accepted.
        resend = { clauses: [...baseFilter.clauses] };
      }
      columnFilter = { clauses: [...revertUser.clauses] };
      // Through the one home, because this revert can re-apply a query the box no longer shows.
      setSearchQuery(revertSearch);
      committedUserFilter = { clauses: [...revertUser.clauses] };
      committedSearch = revertSearch;
      committedFilter = resend;
      pendingRevertUser = { clauses: [] };
      pendingRevertSearch = '';
      viewState = {
        ...viewState,
        filter: columnFilter.clauses.length > 0 ? columnFilter : undefined,
        search: searchQuery || undefined,
      };
      host?.setViewState(viewState);
      grid?.setFilter(columnFilter);
      // (the search input was already re-set — and revealed if non-empty — by `setSearchQuery` above)
      // The worker optimistically cached the REJECTED filter as this stream's remembered spec, so a later
      // sort/expand update (full-state) or a reconnect re-subscribe would otherwise resend the bad filter.
      // Re-send the reverted (now known-safe) effective filter to overwrite that cache.
      channel.updateFilter(serializeFilter(committedFilter));
      setStatus(`Filter rejected: ${rejection.message}`);
      return;
    }
    if (rejection.stale) {
      // The table's output schema changed under us (a virtual table republished, #45): the stream is gone.
      // Reload the whole panel through the shell's reload machinery — it remounts and re-subscribes, picking
      // up the new schema, instead of stranding the grid on a dead stream or showing rejection text. Routing
      // through the same path as the reload badge + METADATA_UPDATE readopt dedupes to ONE remount. Deferred
      // to a microtask so this reject dispatch unwinds before the reload disposes this very channel.
      queueMicrotask(() => {
        host?.requestReload();
      });
      return;
    }
    container.textContent = `Subscription to "${view.table ?? ''}" rejected: ${rejection.message} (code ${String(rejection.code)}).`;
  });

  return {
    // Re-read this view's scope from its source (slice 4d). Present only when the server can answer:
    // the channel resolves `cancelled` without a round trip otherwise, and the action that offers
    // this is itself gated on the table being a pull table.
    refresh: () => channel.refresh(),
    // The framework's Search control dispatches through here (#223), registered unconditionally —
    // visibility is model-derived, never registry-derived. See `openSearchNow`.
    openSearch: () => {
      openSearchNow(true);
    },
    // The framework's Columns control dispatches through here (#230), registered unconditionally for
    // the same reason: a grid with nothing to choose simply opens nothing (`openColumnChooser` is a
    // no-op there), and the alternative — registering only when the grid says it can — would make the
    // all-hidden view, the one case with no header cell to right-click, the one case with no way back.
    openColumns: () => {
      if (grid === undefined) {
        // Pressed before SUBSCRIBED: there is no column model yet, so there is nothing to list. SAY so
        // rather than latching it the way `openSearch` does — a chooser that pops up unprompted a
        // second later is worse than one that explains itself, and a control that silently does
        // nothing is a control that looks broken.
        setStatus('Columns are available once this view\u2019s data arrives.');
        return;
      }
      grid.openColumnChooser();
    },
    dispose: () => {
      container.removeEventListener('keydown', onFindChord);
      offDelta();
      offSubscribed();
      offReject();
      offPrune();
      channel.unsubscribe();
      offResnapshot();
      offStatus();
      offSubState();
      // A closed view must not leave a spinner (or a staleness badge) standing in chrome that
      // outlives it — the toolbar disposes separately.
      viewStateStore?.set(INITIAL_SUBSCRIPTION_STATE);
      offTheme?.();
      offApply?.();
      offLinkFilter?.();
      offVisibility?.();
      offFlashSetting?.();
      // Reset the per-view selection store so a closed/remounting view never leaves a stale selection
      // that a B3 action surface could act on before the new grid reports (ADR-0019 Phase B).
      selectionStore?.clear();
      grid?.destroy();
      // Cancel any pending keep-alive flush timer (a hidden table's store schedules its own setTimeout);
      // only PanelStore.dispose() clears it, so a late flush can't fire after teardown (issue #55).
      store.dispose();
      storeFrame.dispose();
      statusEl.remove();
      container.style.position = previousContainerPosition;
    },
    // Additive re-adoption (O8): swap in the new table config (new/reordered display columns, formats)
    // and re-resolve columns against the live schema + persisted layout in place. Only column presentation
    // is re-adoptable here; anything that affects the live subscription or mount-captured wiring defers to
    // a reload (the shell then badges the panel), so re-adoption never silently half-applies a change:
    //  - hierarchy → the SUBSCRIBE spec (tree flattening + expand set);
    //  - editable → per-binding preflight + the editable column set;
    //  - userFilter/search → which filter/search controls the grid rendered;
    //  - defaultSort → the sort carried on the initial SUBSCRIBE;
    //  - a configured column absent from the LIVE schema → needs a re-subscribe to appear.
    readopt: (nextView: ViewModel): ViewAdoptResult => {
      const next = nextView.tableConfig ?? EMPTY_TABLE_CONFIG;
      // Structural changes that affect the live SUBSCRIBE spec or mount-captured wiring can't be adopted
      // in place → reload. `defaultSort` drives the initial SUBSCRIBE, so a change there needs a
      // re-subscribe. (`updateCadenceMs` is deliberately not checked: the table subscribes at the fixed
      // STREAM_CADENCE_MS and ignores it, so it isn't a live-subscription input here.)
      if (
        JSON.stringify(next.hierarchy) !== JSON.stringify(tableConfig.hierarchy) ||
        JSON.stringify(next.editable) !== JSON.stringify(tableConfig.editable) ||
        next.userFilter !== tableConfig.userFilter ||
        next.search !== tableConfig.search ||
        next.rowActionsSignature !== tableConfig.rowActionsSignature ||
        JSON.stringify(nextView.defaultSort) !== JSON.stringify(view.defaultSort)
      ) {
        return 'needs-reload';
      }
      // The grid can only render columns the live SUBSCRIBED schema carries. Before that echo
      // (`liveSchemaIds` undefined) a re-adopted column can't be verified, and a genuinely new column not
      // in the current schema needs a re-subscribe — reload in both cases rather than silently drop it.
      const schema = liveSchemaIds;
      if (schema === undefined || next.columns.some((c) => !schema.includes(c.ref))) {
        return 'needs-reload';
      }
      tableConfig = next;
      readoptColumns?.();
      return 'adopted';
    },
  };
}
