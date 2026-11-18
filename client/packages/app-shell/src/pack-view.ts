/**
 * A PACK view: a view type a panel pack declares, mounted from metadata alone (ADR-0045 D4/D5/D8, #273).
 *
 * The shell does everything a pack must not: it subscribes to the bound table, applies the application's
 * `bind` (slot → column), resolves option defaults, checks the live columns on every SUBSCRIBED, wires
 * linking, and gives the pack a {@link PanelContext} that reads by SLOT. What cannot work is shown IN the
 * panel as a problem (title + detail), never a blank or broken panel: an unknown type, an unbound required
 * slot, a column the table lacks, a pack that failed to load, a mount that threw, a pack's own report.
 *
 * A pack's React UI renders through `ctx.render` into the shell's one tree (D4), where every portal entry
 * has its own error boundary (app-shell.tsx), so a pack that throws while rendering blanks only itself.
 */
import { serializeFilter } from '@soliscode/components';
import {
  PanelStore,
  type ConnectionClient,
  type DecodedColumn,
  type FrameScheduler,
  type SubscribeSpec,
} from '@soliscode/connection';
import {
  bindingProblem,
  own,
  resolveOptions,
  slotRow,
  type ColumnType,
  type PanelContext,
  type PanelInstance,
  type PanelProblem,
  type RowsData,
  type SeriesData,
  type SeriesPoint,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';
import { deriveEChartsTheme } from '@soliscode/theme';

import type { ViewModel } from './interpreter.js';
import { mountCommands, type PackCommandServices } from './pack-commands.js';
import type { PackRegistry } from './packs.js';
import type { MountedView, PanelHost } from './panel-host.js';
import type { MountPortal } from './portal-mount.js';

/** The wire column-type codes (protocol `ColumnType`) by doc 07 name. */
const COLUMN_TYPE_BY_CODE: ReadonlyMap<number, ColumnType> = new Map([
  [1, 'string'],
  [2, 'int64'],
  [3, 'float64'],
  [4, 'decimal'],
  [5, 'bool'],
  [6, 'timestamp'],
  [7, 'enum'],
  [8, 'bytes'],
]);
const SERIES_CAP = 64;
const SERIES_DEPTH = 1000;
const SERIES_MAX_POINTS = 2000;
const CADENCE_MS = 100;

export interface PackViewDeps {
  readonly registry: PackRegistry;
  readonly connection: ConnectionClient;
  readonly frames: FrameScheduler;
  readonly theme: {
    tokens(): Readonly<Record<string, string>>;
    onChange(cb: () => void): () => void;
  };
  readonly host: PanelHost;
  readonly mountPortal: MountPortal;
  readonly viewKey: string;
  readonly visibility?: {
    readonly visible: boolean;
    onChange(cb: (v: boolean) => void): () => void;
  };
  readonly regionLabel?: { get(): string | undefined; onChange(cb: () => void): () => void };
  /**
   * What a contract-2 pack's `ctx.commands` sends through (ADR-0048), with the view's mount key as of
   * the model it was mounted from. Absent: every intent is unavailable.
   */
  readonly commands?: { readonly services: PackCommandServices; readonly mountKey: string };
}

/** No services: nothing is mapped and nothing sends (a host without a command pipeline). */
const NO_COMMAND_SERVICES: PackCommandServices = {
  getCommand: () => undefined,
  getTracker: () => null,
  raiseNotification: () => undefined,
  liveMountKey: () => undefined,
  pendingReload: () => true,
};

/** Render a panel problem: a title and an optional detail, announced, never a blank region. */
export function renderProblem(container: HTMLElement, problem: PanelProblem): HTMLElement {
  const box = document.createElement('div');
  box.className = 'sc-panel-problem';
  box.setAttribute('role', 'alert');
  const title = document.createElement('div');
  title.className = 'sc-panel-problem__title';
  title.textContent = problem.title;
  box.appendChild(title);
  if (problem.detail !== undefined) {
    const detail = document.createElement('div');
    detail.className = 'sc-panel-problem__detail';
    detail.textContent = problem.detail;
    box.appendChild(detail);
  }
  container.replaceChildren(box);
  return box;
}

/**
 * The placeholder a pack panel shows until its pack mounts: never a blank region (D8). A declared core
 * type loads no pack, so its text is neutral (ADR-0054 D3).
 */
function renderLoading(container: HTMLElement, core = false): void {
  const box = document.createElement('div');
  box.className = 'sc-panel-loading';
  box.setAttribute('role', 'status');
  box.textContent = core ? 'Loading…' : 'Loading panel pack…';
  container.replaceChildren(box);
}

export function mountPackView(
  container: HTMLElement,
  view: ViewModel,
  deps: PackViewDeps
): MountedView {
  const disposers: (() => void)[] = [];
  const disposeAll = (): void => {
    for (const d of disposers.splice(0).reverse()) {
      d();
    }
  };
  const fail = (problem: PanelProblem): MountedView => {
    renderProblem(container, problem);
    return { dispose: disposeAll, readopt: () => 'needs-reload' };
  };

  const viewType = deps.registry.viewType(view.type);
  if (viewType === undefined) {
    const index = deps.registry.indexState();
    if (index.state === 'pending') {
      // A pack's type is unknown until the window's pack index settles (#275, ADR-0046): wait for it,
      // showing that, then mount again against what the index said.
      renderLoading(container);
      let gone = false;
      let inner: MountedView | undefined;
      void deps.registry.whenSettled().then(() => {
        if (!gone) {
          inner = mountPackView(container, view, deps);
        }
      });
      return {
        dispose: () => {
          gone = true;
          inner?.dispose();
        },
        readopt: () => 'needs-reload',
      };
    }
    return fail(
      index.state === 'unavailable'
        ? {
            title: 'The panel pack index is unavailable (check the /packs route).',
            detail: `The server's list of installed packs could not be read, so '${view.type}' cannot be loaded: ${index.reason}`,
          }
        : {
            title: `No installed panel pack provides the view type '${view.type}'.`,
            detail:
              'The deployment may be missing a pack, or this client is older than the server.',
          }
    );
  }
  const known = deps.registry.problem(view.type);
  if (known !== undefined) {
    return fail(known);
  }
  const bind = view.bind ?? {};
  const declared = bindingProblem(viewType, bind);
  if (declared !== undefined) {
    return fail(declared);
  }
  if (view.table === undefined) {
    return fail({ title: `${viewType.title} needs a table.` });
  }
  renderLoading(container, view.coreDeclared === true);

  const store = new PanelStore(deps.frames.member().raf);
  disposers.push(() => {
    store.dispose();
  });
  // Hidden (a pack panel is keepMounted, like a chart): throttle to the 1 Hz keep-alive, as table-view does.
  store.setKeepAlive(!(deps.visibility?.visible ?? true));
  const offVisibility = deps.visibility?.onChange((visible) => {
    store.setKeepAlive(!visible);
  });
  if (offVisibility !== undefined) {
    disposers.push(offVisibility);
  }
  const channel = deps.connection.subscribe(subscribeSpec(view.table, viewType, bind));
  disposers.push(() => {
    channel.unsubscribe();
  });
  channel.onDelta((d) => {
    store.applyDelta(d);
  });
  channel.onResnapshot(() => {
    store.beginResnapshot();
  });

  const element = document.createElement('div');
  element.className = 'sc-pack-view';
  element.style.height = '100%';
  const portal = deps.mountPortal(`${deps.viewKey}:pack`, element);
  // Disposed AFTER the pack is unmounted (disposers run in reverse, and the unmount is pushed later),
  // so a pack's own dispose may still call ctx.render(null).
  disposers.push(() => {
    portal.dispose();
  });

  /** The mounted pack: its instance, its data feed, and whether ITS ctx may still render. */
  let mounted:
    | {
        instance: PanelInstance | undefined;
        feed: Feed;
        held: HeldListeners;
        live: boolean;
        columns: ReadonlyMap<string, ColumnType>;
        /** The `ctx.commands` latch (contract 2); a no-op for a contract-1 mount. */
        closeCommands: () => void;
      }
    | undefined;
  /** Whether the latest SUBSCRIBED passed the column check, and what it said the columns are. */
  let latest: { ok: boolean; columns: ReadonlyMap<string, ColumnType> } = {
    ok: false,
    columns: new Map(),
  };
  let mounting = false;
  let disposed = false;

  const showProblem = (problem: PanelProblem): void => {
    renderProblem(container, problem);
  };
  const guard = (what: string, fn: () => void): void => {
    try {
      fn();
    } catch (error) {
      showProblem({
        title: `${viewType.title} failed while ${what}.`,
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };
  const unmountPack = (): void => {
    const current = mounted;
    mounted = undefined;
    if (current === undefined) {
      return;
    }
    // Commands close BEFORE the pack's dispose (ADR-0048 D3): a send from inside dispose sends nothing.
    current.closeCommands();
    // The pack first (it may render null into its portal), THEN its ctx goes dead and its feed stops.
    guard('stopping', () => current.instance?.dispose());
    current.live = false;
    current.feed.dispose();
    current.held.stop();
    portal.render(null);
  };
  disposers.push(() => {
    disposed = true;
    unmountPack();
  });

  channel.onReject((reject) => {
    if (reject.stale) {
      queueMicrotask(() => {
        deps.host.requestReload();
      });
      return;
    }
    if (reject.terminal) {
      // The stream is closed: no SUBSCRIBED it gave may still mount (a module still loading would
      // otherwise mount over this problem with the closed stream's rows), and a mounted pack stops.
      latest = { ok: false, columns: latest.columns };
      unmountPack();
    }
    renderProblem(container, {
      title: 'The panel could not subscribe to its data.',
      detail: reject.message,
    });
  });

  const mountPack = async (): Promise<void> => {
    mounting = true;
    let loaded: Awaited<ReturnType<PackRegistry['load']>>;
    try {
      loaded = await deps.registry.load(view.type);
    } finally {
      mounting = false;
    }
    // Mount only against the LATEST SUBSCRIBED: one that failed the check while the module loaded
    // has already shown its problem, and a pack must never run against columns it cannot read.
    if (disposed || !latest.ok || mounted !== undefined) {
      return;
    }
    if ('problem' in loaded) {
      showProblem(loaded.problem);
      return;
    }
    container.replaceChildren(element);
    const feed =
      viewType.data.mode === 'rows'
        ? rowsFeed(store, bind, guard)
        : seriesFeed(store, viewType, bind, view, latest.columns, guard);
    const slot = {
      instance: undefined as PanelInstance | undefined,
      feed,
      held: heldListeners(guard),
      live: true,
      columns: latest.columns,
      closeCommands: (): void => undefined,
    };
    mounted = slot;
    const ctx = context(viewType, view, deps, feed.data, store, slot.held, {
      render: (node) => {
        if (slot.live) {
          portal.render(node);
        }
      },
      reportProblem: (problem) => {
        if (slot.live) {
          showProblem(problem);
        }
      },
    });
    try {
      if (loaded.contract === 2) {
        const commands = mountCommands(
          viewType,
          view,
          deps.commands?.mountKey ?? '',
          deps.commands?.services ?? NO_COMMAND_SERVICES
        );
        slot.closeCommands = () => {
          commands.close();
        };
        slot.instance = loaded.mount(element, { ...ctx, commands: commands.commands });
      } else {
        slot.instance = loaded.mount(element, ctx);
      }
    } catch (error) {
      unmountPack();
      showProblem({
        title: `${viewType.title} failed to start.`,
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };

  // No switch path: a pack's problem is known when the index settles (ADR-0046 D6), and this view only
  // got here after it did (it read `problem` above), so nothing can turn a mounted pack into a problem.

  channel.onSubscribed((info) => {
    store.commitResnapshot();
    const live = new Map<string, ColumnType>();
    for (const column of info.schema as readonly DecodedColumn[]) {
      const type = COLUMN_TYPE_BY_CODE.get(column.type);
      if (type !== undefined) {
        live.set(column.id, type);
      }
    }
    // Every SUBSCRIBED re-checks (D8): a re-snapshot and a reload both bring one, and a schema that moved
    // must surface here rather than as slots that silently read nothing.
    const problem = bindingProblem(viewType, bind, live);
    latest = { ok: problem === undefined, columns: live };
    if (problem !== undefined) {
      unmountPack();
      showProblem(problem);
      return;
    }
    // A series pack's x units were fixed from the columns it mounted against; a SUBSCRIBED that changes
    // the x column's type (between two types the slot accepts) remounts it rather than keep stale units.
    if (mounted !== undefined && viewType.data.mode === 'series') {
      const x = own(bind, viewType.data.x) ?? '';
      if (mounted.columns.get(x) !== live.get(x)) {
        unmountPack();
      }
    }
    if (mounted === undefined && !mounting) {
      void mountPack();
    }
  });

  const offLink = deps.host.link.onApplyFilter((clauses) => {
    if (viewType.data.mode === 'series' && viewType.data.seriesKey === undefined) {
      store.repoint(); // one series: drop the previous scope's points before the new scope's arrive
    }
    channel.updateFilter(serializeFilter(clauses && clauses.length > 0 ? { clauses } : undefined));
  });
  disposers.push(offLink);

  return { dispose: disposeAll, readopt: () => 'needs-reload' };
}

/** A pack's data feed: what its ctx reads, and how to stop it. */
interface Feed {
  readonly data: RowsData | SeriesData;
  dispose(): void;
}

type Guard = (what: string, fn: () => void) => void;

/**
 * The pack's callbacks the shell hands to objects it does NOT own (the theme engine, the panel's
 * visibility and region label, the settings service), as the data feed's own listeners already are
 * (#276): each runs under `guard`, so a throw is this panel's problem and never escapes into the theme
 * switch or another subscriber, and all of them are dropped when the pack is, so a listener the pack
 * leaked can never call into it after dispose.
 */
interface HeldListeners {
  hold<A extends unknown[]>(
    subscribe: (cb: (...args: A) => void) => () => void,
    cb: (...args: A) => void
  ): () => void;
  stop(): void;
}

function heldListeners(guard: Guard): HeldListeners {
  const offs = new Set<() => void>();
  let stopped = false;
  return {
    hold: (subscribe, cb) => {
      if (stopped) {
        return () => undefined;
      }
      const off = subscribe((...args) => {
        if (!stopped) {
          guard('updating', () => {
            cb(...args);
          });
        }
      });
      const entry = (): void => {
        offs.delete(entry);
        off();
      };
      offs.add(entry);
      return entry;
    },
    stop: () => {
      stopped = true;
      for (const off of [...offs]) {
        off();
      }
    },
  };
}

function subscribeSpec(
  tableRef: string,
  viewType: ViewTypeDeclaration,
  bind: Readonly<Record<string, string>>
): SubscribeSpec {
  const data = viewType.data;
  if (data.mode === 'rows') {
    const sortColumn = data.sort === undefined ? undefined : own(bind, data.sort.slot);
    return {
      tableRef,
      first: 0,
      last: data.window - 1,
      cadenceMs: CADENCE_MS,
      ...(sortColumn !== undefined && data.sort !== undefined
        ? { sort: [{ column: sortColumn, dir: data.sort.dir }] }
        : {}),
    };
  }
  const keyed = data.seriesKey !== undefined && own(bind, data.seriesKey) !== undefined;
  return { tableRef, first: 0, last: keyed ? SERIES_CAP - 1 : 0, cadenceMs: CADENCE_MS };
}

function context(
  viewType: ViewTypeDeclaration,
  view: ViewModel,
  deps: PackViewDeps,
  data: RowsData | SeriesData,
  store: PanelStore,
  held: HeldListeners,
  sinks: Pick<PanelContext, 'render' | 'reportProblem'>
): PanelContext {
  const visibility = deps.visibility ?? { visible: true, onChange: () => () => undefined };
  const regionLabel = deps.regionLabel ?? {
    get: () => view.title,
    onChange: () => () => undefined,
  };
  const bind = view.bind ?? {};
  return {
    data,
    bound: (slot) => own(bind, slot) !== undefined,
    options: resolveOptions(viewType, view.options),
    settings: {
      ...deps.host.settings,
      watch: (id, cb) => held.hold((c) => deps.host.settings.watch(id, c), cb),
    },
    theme: {
      token: (name) => deps.theme.tokens()[name],
      // The core charts' own derivation (theme-engine.md §ECharts), so a pack chart cannot drift from them.
      echarts: () => deriveEChartsTheme(deps.theme.tokens()),
      onChange: (cb) => held.hold((c) => deps.theme.onChange(c), cb),
    },
    visibility: {
      get visible() {
        return visibility.visible;
      },
      onChange: (cb) => held.hold<[boolean]>((c) => visibility.onChange(c), cb),
    },
    regionLabel: {
      get: () => regionLabel.get(),
      onChange: (cb) => held.hold((c) => regionLabel.onChange(c), cb),
    },
    selection: {
      // The full row, not just its key: the link coordinator's emit reads the row's fields (#273 review).
      report: (row) => {
        const panelRow = row === null ? undefined : store.rows().find((r) => r.key === row.key);
        deps.host.selection.report(
          panelRow === undefined ? {} : { rowKey: panelRow.key, row: panelRow }
        );
      },
    },
    ...sinks,
  };
}

/** Listeners a pack registered, notified after the shell's own work for the change is done. */
function packListeners(guard: Guard): {
  add(cb: () => void): () => void;
  notify(): void;
  stop(): void;
} {
  const listeners = new Set<() => void>();
  let stopped = false;
  return {
    add: (cb) => {
      listeners.add(cb);
      return () => listeners.delete(cb);
    },
    notify: () => {
      // A notification queued before the pack was torn down must not reach it after (#273 review).
      for (const cb of stopped ? [] : [...listeners]) {
        guard('updating', cb);
      }
    },
    stop: () => {
      stopped = true;
      listeners.clear();
    },
  };
}

function rowsFeed(store: PanelStore, bind: Readonly<Record<string, string>>, guard: Guard): Feed {
  const listeners = packListeners(guard);
  const off = store.onChange(() => {
    listeners.notify();
  });
  return {
    data: {
      mode: 'rows',
      rows: () => store.rows().map((row) => slotRow(row, bind)),
      total: () => store.total(),
      onChange: (cb) => listeners.add(cb),
    },
    dispose: () => {
      off();
      listeners.stop();
    },
  };
}

/**
 * Series: one buffer per (series, value slot), zipped by x (the candlestick feed's shape). A series is a
 * ROW when the view binds a seriesKey (the window holds one row per key), else the table's single row.
 *
 * The feed owns ONE store listener, registered before the pack can add its own: it creates buffers for
 * new rows and disposes those whose row left, and notifies the pack in a microtask — after every
 * buffer's own pump has run for this change. A pack listener notified inside the flush would read the
 * buffers one change behind (#273 review).
 */
function seriesFeed(
  store: PanelStore,
  viewType: ViewTypeDeclaration,
  bind: Readonly<Record<string, string>>,
  view: ViewModel,
  columns: ReadonlyMap<string, ColumnType>,
  guard: Guard
): Feed {
  const data = viewType.data;
  if (data.mode !== 'series') {
    throw new Error('not a series view type');
  }
  const options = resolveOptions(viewType, view.options);
  const xColumn = own(bind, data.x) ?? '';
  const keySlot = data.seriesKey;
  const keyColumn = keySlot === undefined ? undefined : own(bind, keySlot);
  const valueSlots = Object.keys(bind).filter((slot) => slot !== data.x && slot !== keySlot);
  const depthOption = options['historyDepth'];
  const depth = typeof depthOption === 'number' ? depthOption : SERIES_DEPTH;
  // Units follow the LIVE column: a timestamp column carries epoch micros, plotted as millis.
  const xMicrosToMillis = columns.get(xColumn) === 'timestamp';
  /** Row key ('' for the unkeyed single series) → its buffers per value slot. */
  const buffers = new Map<string, Map<string, ReturnType<PanelStore['series']>>>();

  const create = (rowKey: string | undefined): Map<string, ReturnType<PanelStore['series']>> => {
    const perSlot = new Map<string, ReturnType<PanelStore['series']>>();
    for (const slot of valueSlots) {
      perSlot.set(
        slot,
        store.series({
          xColumn,
          yColumn: own(bind, slot) ?? '',
          ...(rowKey !== undefined ? { keyFilter: rowKey } : {}),
          mode: data.upsert === 'byX' ? 'update' : 'append',
          depth,
          ...(data.downsample === 'lttb' ? { maxPoints: SERIES_MAX_POINTS } : {}),
          xMicrosToMillis,
        })
      );
    }
    return perSlot;
  };
  const sync = (): void => {
    if (keyColumn === undefined) {
      if (!buffers.has('')) {
        buffers.set('', create(undefined));
      }
      return;
    }
    const present = new Set(store.rows().map((row) => row.key));
    for (const [rowKey, perSlot] of buffers) {
      if (!present.has(rowKey)) {
        for (const binding of perSlot.values()) {
          binding.dispose();
        }
        buffers.delete(rowKey);
      }
    }
    for (const rowKey of present) {
      if (!buffers.has(rowKey)) {
        buffers.set(rowKey, create(rowKey));
      }
    }
  };
  const listeners = packListeners(guard);
  let notifyQueued = false;
  sync();
  const off = store.onChange(() => {
    sync();
    if (!notifyQueued) {
      notifyQueued = true;
      queueMicrotask(() => {
        notifyQueued = false;
        listeners.notify();
      });
    }
  });

  const labelOf = (rowKey: string, used: Set<string>): string => {
    if (keyColumn === undefined) {
      return '';
    }
    const row = store.rows().find((r) => r.key === rowKey);
    const value = row?.fields[keyColumn];
    const label = value === undefined ? rowKey : String(value);
    // Two rows with one seriesKey value stay two series, never one silently merged.
    return used.has(label) ? `${label} [${rowKey}]` : label;
  };

  return {
    data: {
      mode: 'series',
      series: () => {
        const out = new Map<string, readonly SeriesPoint[]>();
        for (const [rowKey, perSlot] of buffers) {
          const byX = new Map<number, Map<string, number>>();
          for (const [slot, binding] of perSlot) {
            for (const p of binding.buffer.renderData()) {
              let at = byX.get(p.x);
              if (at === undefined) {
                at = new Map();
                byX.set(p.x, at);
              }
              at.set(slot, p.y);
            }
          }
          const label = labelOf(rowKey, new Set(out.keys()));
          out.set(
            label,
            [...byX.entries()]
              .sort((a, b) => a[0] - b[0])
              .map(([x, values]) => ({ x, get: (slot: string) => values.get(slot) }))
          );
        }
        return out;
      },
      onChange: (cb) => listeners.add(cb),
    },
    dispose: () => {
      off();
      listeners.stop();
      for (const perSlot of buffers.values()) {
        for (const binding of perSlot.values()) {
          binding.dispose();
        }
      }
      buffers.clear();
    },
  };
}
