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
  asValueRule,
  bindingProblem,
  slotRow,
  type ColumnType,
  type OptionValue,
  type PanelContext,
  type PanelInstance,
  type PanelProblem,
  type RowsData,
  type SeriesData,
  type SeriesPoint,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';
import { valueMatchesDeclaration } from '@soliscode/settings';

import type { ViewModel } from './interpreter.js';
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
}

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

/** The view's `config` against the declared options: valid values kept, every declared default applied. */
export function resolveOptions(
  viewType: ViewTypeDeclaration,
  config: Readonly<Record<string, unknown>> | undefined
): Readonly<Record<string, OptionValue>> {
  const out: Record<string, OptionValue> = {};
  for (const option of viewType.options) {
    const given = config?.[option.id];
    const value =
      given !== undefined && valueMatchesDeclaration(asValueRule(option), given)
        ? given
        : option.default;
    if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
      out[option.id] = value;
    }
  }
  return out;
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
    return fail({
      title: `No installed panel pack provides the view type '${view.type}'.`,
      detail: 'The deployment may be missing a pack, or this client is older than the server.',
    });
  }
  const bind = view.bind ?? {};
  const declared = bindingProblem(viewType, bind);
  if (declared !== undefined) {
    return fail(declared);
  }
  if (view.table === undefined) {
    return fail({ title: `${viewType.title} needs a table.` });
  }

  const store = new PanelStore(deps.frames.member().raf);
  disposers.push(() => {
    store.dispose();
  });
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
  channel.onReject((reject) => {
    if (reject.stale) {
      queueMicrotask(() => {
        deps.host.requestReload();
      });
      return;
    }
    renderProblem(container, {
      title: 'The panel could not subscribe to its data.',
      detail: reject.message,
    });
  });

  const element = document.createElement('div');
  element.className = 'sc-pack-view';
  element.style.height = '100%';
  let instance: PanelInstance | undefined;
  let mounting = false;
  let disposed = false;
  disposers.push(() => {
    disposed = true;
    instance?.dispose();
    instance = undefined;
  });
  const portal = deps.mountPortal(`${deps.viewKey}:pack`, element);
  disposers.push(() => {
    portal.dispose();
  });

  const showProblem = (problem: PanelProblem): void => {
    renderProblem(container, problem);
  };

  const mountWith = async (): Promise<void> => {
    mounting = true;
    const loaded = await deps.registry.load(view.type);
    if (disposed) {
      return;
    }
    if ('problem' in loaded) {
      showProblem(loaded.problem);
      return;
    }
    container.replaceChildren(element);
    const ctx = context(
      viewType,
      bind,
      view,
      store,
      deps,
      (node) => {
        portal.render(node);
      },
      showProblem
    );
    try {
      instance = loaded.mount(element, ctx);
    } catch (error) {
      showProblem({
        title: `${viewType.title} failed to start.`,
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };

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
    if (problem !== undefined) {
      instance?.dispose();
      instance = undefined;
      showProblem(problem);
      return;
    }
    if (instance === undefined && !mounting) {
      void mountWith();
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

function subscribeSpec(
  tableRef: string,
  viewType: ViewTypeDeclaration,
  bind: Readonly<Record<string, string>>
): SubscribeSpec {
  const data = viewType.data;
  if (data.mode === 'rows') {
    const sortColumn = data.sort === undefined ? undefined : bind[data.sort.slot];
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
  const keyed = data.seriesKey !== undefined && bind[data.seriesKey] !== undefined;
  return { tableRef, first: 0, last: keyed ? SERIES_CAP - 1 : 0, cadenceMs: CADENCE_MS };
}

function context(
  viewType: ViewTypeDeclaration,
  bind: Readonly<Record<string, string>>,
  view: ViewModel,
  store: PanelStore,
  deps: PackViewDeps,
  render: (node: Parameters<PanelContext['render']>[0]) => void,
  reportProblem: (problem: PanelProblem) => void
): PanelContext {
  const options = resolveOptions(viewType, view.options);
  return {
    data:
      viewType.data.mode === 'rows'
        ? rowsData(store, bind)
        : seriesData(store, viewType, bind, options),
    options,
    settings: deps.host.settings,
    theme: {
      token: (name) => deps.theme.tokens()[name],
      onChange: (cb) => deps.theme.onChange(cb),
    },
    visibility: deps.visibility ?? { visible: true, onChange: () => () => undefined },
    regionLabel: deps.regionLabel ?? { get: () => view.title, onChange: () => () => undefined },
    selection: {
      report: (row) => {
        deps.host.selection.report(row === null ? {} : { rowKey: row.key });
      },
    },
    render,
    reportProblem,
  };
}

function rowsData(store: PanelStore, bind: Readonly<Record<string, string>>): RowsData {
  return {
    mode: 'rows',
    rows: () => store.rows().map((row) => slotRow(row, bind)),
    total: () => store.total(),
    onChange: (cb) => store.onChange(cb),
  };
}

/**
 * Series: one buffer per (series, numeric slot), zipped by x (the candlestick feed's shape). A series is
 * a ROW when the view binds a seriesKey (the window holds one row per key), else the table's single row.
 */
function seriesData(
  store: PanelStore,
  viewType: ViewTypeDeclaration,
  bind: Readonly<Record<string, string>>,
  options: Readonly<Record<string, OptionValue>>
): SeriesData {
  const data = viewType.data;
  if (data.mode !== 'series') {
    throw new Error('not a series view type');
  }
  const xColumn = bind[data.x] ?? '';
  const keySlot = data.seriesKey;
  const keyColumn = keySlot === undefined ? undefined : bind[keySlot];
  const valueSlots = Object.keys(bind).filter((slot) => slot !== data.x && slot !== keySlot);
  const depth =
    typeof options['historyDepth'] === 'number' ? options['historyDepth'] : SERIES_DEPTH;
  const xIsTimestamp = viewType.slots[data.x]?.types.every((t) => t === 'timestamp') === true;
  const buffers = new Map<string, Map<string, ReturnType<PanelStore['series']>>>();

  const ensure = (rowKey: string | undefined, label: string): void => {
    if (buffers.has(label)) {
      return;
    }
    const perSlot = new Map<string, ReturnType<PanelStore['series']>>();
    for (const slot of valueSlots) {
      perSlot.set(
        slot,
        store.series({
          xColumn,
          yColumn: bind[slot] ?? '',
          ...(rowKey !== undefined ? { keyFilter: rowKey } : {}),
          mode: data.upsert === 'byX' ? 'update' : 'append',
          depth,
          ...(data.downsample === 'lttb' ? { maxPoints: SERIES_MAX_POINTS } : {}),
          xMicrosToMillis: xIsTimestamp,
        })
      );
    }
    buffers.set(label, perSlot);
  };
  const sync = (): void => {
    if (keyColumn === undefined) {
      ensure(undefined, '');
      return;
    }
    for (const row of store.rows()) {
      const value = row.fields[keyColumn];
      ensure(row.key, value === undefined ? row.key : String(value));
    }
  };
  sync();

  return {
    mode: 'series',
    series: () => {
      sync();
      const out = new Map<string, readonly SeriesPoint[]>();
      for (const [label, perSlot] of buffers) {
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
        out.set(
          label,
          [...byX.entries()]
            .sort((a, b) => a[0] - b[0])
            .map(([x, values]) => ({ x, get: (slot: string) => values.get(slot) }))
        );
      }
      return out;
    },
    onChange: (cb) => store.onChange(cb),
  };
}
