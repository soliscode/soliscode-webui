/**
 * A fake panel host for one declared view type (ADR-0045 D11, §S6; #276): the `PanelContext` the shell
 * would hand a pack, built from the declaration alone, plus the controls a test needs to drive it.
 *
 * It is faithful where a difference would let a pack pass here and fail in the shell: options resolve
 * through the shell's own `resolveOptions`, settings through a real `SettingsService`, the ECharts theme
 * through the shell's `deriveEChartsTheme` over the built-in light and dark tokens, and React UI renders
 * through a PORTAL into `element`, as the shell's `MountPortal` does. After `retire()` (the shell's
 * "the pack was disposed"), `render` and `reportProblem` do nothing, as in the shell.
 */
import { SettingsService } from '@soliscode/settings';
import {
  DENSITY_NORMAL,
  THEME_DARK,
  THEME_LIGHT,
  deriveEChartsTheme,
  resolveTokens,
} from '@soliscode/theme';
import type { ReactNode } from 'react';

import type {
  CommandOutcome,
  IntentValue,
  PanelContext2,
  PanelProblem,
  RowsData,
  SeriesData,
  SeriesPoint,
  SlotRow,
  SlotValue,
} from '../contract.js';
import { parsePackDeclaration, type ColumnType, type ViewTypeDeclaration } from '../declaration.js';
import { intentParamsProblem } from '../intents.js';
import { slotRow } from '../slots.js';
import { resolveOptions, toSettingDeclaration } from '../values.js';

import { renderer, type KitRenderer } from './render.js';

export interface FakePanelOptions {
  /** The slots the application binds. Default: every declared slot. */
  readonly bound?: readonly string[];
  /** `sample`: every bound slot carries a value of its first accepted type; `absent`: none does. */
  readonly values?: 'sample' | 'absent';
  /** The view's `config` (options), resolved as the shell resolves it. */
  readonly config?: Readonly<Record<string, unknown>>;
  /** Rows in the window (rows mode) or points per series (series mode). Default 3. */
  readonly size?: number;
  /** The intents the application maps (contract 2, ADR-0048). Default: every declared intent. */
  readonly mapped?: readonly string[];
  /** What a valid send settles with. Default `{ status: 'done' }`. */
  readonly outcome?: (
    intent: string,
    params: Readonly<Record<string, IntentValue>>
  ) => CommandOutcome;
}

/** One `ctx.commands.send` the pack made, whatever its outcome. */
export interface SentCommand {
  readonly intent: string;
  readonly params: Readonly<Record<string, IntentValue>>;
  readonly outcome: CommandOutcome;
}

/** The subscriptions a pack can hold on its context, by kind. */
type ListenerKind = 'data' | 'theme' | 'visibility' | 'regionLabel' | 'settings.watch';

export interface FakePanel {
  /**
   * The context, with contract 2's `commands`. A contract-1 pack is handed it WITHOUT `commands` (the
   * kit strips the key, as the shell builds contract 1's context).
   */
  readonly ctx: PanelContext2;
  /** Every send, in order, with the outcome it settled with. */
  readonly sent: readonly SentCommand[];
  /** The element to mount into (attached to `document.body`). */
  readonly element: HTMLElement;
  /** Every problem the pack reported, in order. */
  readonly problems: readonly PanelProblem[];
  /** Every error a listener the pack registered threw (the shell shows each as a problem). */
  readonly listenerErrors: readonly { readonly kind: ListenerKind; readonly error: unknown }[];
  /** Every error React reported rendering the pack's UI (the shell's boundary would show it). */
  readonly renderErrors: readonly unknown[];
  /** The node last passed to `ctx.render`. */
  readonly rendered: ReactNode;
  /** A new row (rows) or a new point on every series (series), then the data listeners. */
  change(): void;
  /** Switch the theme between the built-in light and dark tokens, then the theme listeners. */
  toggleTheme(): void;
  setVisible(visible: boolean): void;
  setRegionLabel(label: string): void;
  /** Change every declared setting to another valid value; resolves when the watchers have run. */
  changeSettings(): Promise<void>;
  /**
   * Render what the pack asked to render, then let microtasks and `frames` animation frames run
   * (default 1: a paint the pack deferred to the next frame runs before this resolves).
   */
  flush(frames?: number): Promise<void>;
  /** The subscriptions the pack still holds, by kind (only kinds with one or more). */
  subscriptions(): Partial<Record<ListenerKind, number>>;
  /** The shell's step after dispose: the pack's ctx goes dead. */
  retire(): void;
  /** Unmount the fake's React root and detach the element. */
  close(): Promise<void>;
}

type Tokens = Readonly<Record<string, string>>;
const LIGHT: Tokens = resolveTokens(THEME_LIGHT, DENSITY_NORMAL);
const DARK: Tokens = resolveTokens(THEME_DARK, DENSITY_NORMAL);

interface Row {
  readonly key: string;
  readonly index: number;
  readonly fields: Record<string, SlotValue>;
}
const BASE_MILLIS = Date.UTC(2026, 0, 1);

/** A sample value of a column type, the `i`th of its kind. Timestamps are epoch MICROS, as decoded. */
function sample(type: ColumnType, slot: string, i: number): SlotValue {
  switch (type) {
    case 'string':
    case 'enum':
      return `${slot}-${String(i)}`;
    case 'decimal':
      return (100.25 + i).toFixed(2);
    case 'int64':
      return 100 + i;
    case 'float64':
      return 100.5 + i;
    case 'bool':
      return i % 2 === 0;
    case 'timestamp':
      return (BASE_MILLIS + i * 60_000) * 1000;
    case 'bytes':
      return new Uint8Array([i % 256]);
  }
}

/** A declared view type from a raw `pack.json`, by its qualified type; throws if it is not there. */
export function viewTypeOf(declaration: unknown, type: string): ViewTypeDeclaration {
  const parsed = parsePackDeclaration(declaration);
  const vt = parsed.declaration?.viewTypes.get(type);
  if (vt === undefined) {
    const why = parsed.errors.map((e) => `${e.path}: ${e.message}`).join('; ');
    throw new Error(`pack.json declares no view type '${type}'${why === '' ? '' : ` (${why})`}`);
  }
  return vt;
}

/** A fake host for `viewType` (from {@link viewTypeOf}): mount your panel on `element` with `ctx`. */
export function fakePanel(viewType: ViewTypeDeclaration, opts: FakePanelOptions = {}): FakePanel {
  const slots = Object.keys(viewType.slots);
  const bound = new Set(opts.bound ?? slots);
  const absent = opts.values === 'absent';
  const size = opts.size ?? 3;
  const bind: Record<string, string> = {};
  for (const slot of slots) {
    if (bound.has(slot)) {
      bind[slot] = slot; // the fake's columns are named by their slots
    }
  }
  const typeOf = (slot: string): ColumnType => viewType.slots[slot]?.types[0] ?? 'string';

  const element = document.createElement('div');
  element.style.width = '400px';
  element.style.height = '300px';
  document.body.appendChild(element);

  const listeners = new Map<ListenerKind, Set<(...args: never[]) => void>>();
  const listenerErrors: { kind: ListenerKind; error: unknown }[] = [];
  const add = (kind: ListenerKind, cb: (...args: never[]) => void): (() => void) => {
    let set = listeners.get(kind);
    if (set === undefined) {
      set = new Set();
      listeners.set(kind, set);
    }
    // A wrapper per registration, so the same callback registered twice is two subscriptions.
    const entry = (...args: never[]): void => {
      cb(...args);
    };
    set.add(entry);
    return () => {
      set.delete(entry);
    };
  };
  const notify = (kind: ListenerKind, ...args: unknown[]): void => {
    for (const cb of [...(listeners.get(kind) ?? [])]) {
      try {
        (cb as (...a: unknown[]) => void)(...args);
      } catch (error) {
        listenerErrors.push({ kind, error });
      }
    }
  };

  // ---- data ----
  let count = 0;
  const rowAt = (i: number): Row => {
    const fields: Record<string, SlotValue> = {};
    if (!absent) {
      for (const slot of Object.keys(bind)) {
        fields[slot] = sample(typeOf(slot), slot, i);
      }
    }
    return { key: `row-${String(i)}`, index: i, fields };
  };
  let data: RowsData | SeriesData;
  let grow: () => void;
  if (viewType.data.mode === 'rows') {
    const rows: Row[] = [];
    for (; count < size; count++) {
      rows.push(rowAt(count));
    }
    let view: readonly SlotRow[] = rows.map((r) => slotRow(r, bind));
    grow = () => {
      rows.push(rowAt(count++));
      view = rows.map((r) => slotRow(r, bind));
    };
    data = {
      mode: 'rows',
      rows: () => view,
      total: () => rows.length,
      onChange: (cb) => add('data', cb),
    };
  } else {
    const decl = viewType.data;
    const keyed = decl.seriesKey !== undefined && bound.has(decl.seriesKey);
    const valueSlots = Object.keys(bind).filter((s) => s !== decl.x && s !== decl.seriesKey);
    const xIsTime = typeOf(decl.x) === 'timestamp';
    const labels = keyed ? ['series-A', 'series-B'] : [''];
    const series = new Map<string, SeriesPoint[]>(labels.map((l) => [l, []]));
    const point = (i: number, offset: number): SeriesPoint => {
      const values = new Map<string, number>();
      for (const slot of valueSlots) {
        const v = sample(typeOf(slot), slot, i);
        values.set(slot, typeof v === 'number' ? v + offset : Number(v) + offset);
      }
      return { x: xIsTime ? BASE_MILLIS + i * 60_000 : i, get: (slot) => values.get(slot) };
    };
    const pushPoint = (): void => {
      if (absent) {
        return; // the series exist (a fresh subscription) but hold no points
      }
      labels.forEach((label, offset) => {
        series.get(label)?.push(point(count, offset));
      });
      count++;
    };
    while (count < size && !absent) {
      pushPoint();
    }
    grow = pushPoint;
    data = {
      mode: 'series',
      series: () => new Map([...series].map(([k, v]) => [k, [...v]])),
      onChange: (cb) => add('data', cb),
    };
  }

  // ---- theme, visibility, region label ----
  let tokens: Tokens = LIGHT;
  let visible = true;
  let label: string | undefined = viewType.title;

  // ---- settings: a real service, so values are checked and watchers fire as in the shell ----
  const service = new SettingsService();
  service.registerAll(viewType.settings.map(toSettingDeclaration));
  const accessor = service.accessor({ appId: 'kit', panelId: 'kit-panel', viewId: 'kit-view' });
  const settings: PanelContext2['settings'] = {
    ...accessor,
    watch: (id, cb) => {
      // Guarded as the shell guards it: a throw is the panel's problem, not the settings service's.
      const off = accessor.watch(id, (value) => {
        try {
          cb(value as never);
        } catch (error) {
          listenerErrors.push({ kind: 'settings.watch', error });
        }
      });
      const tracked = add('settings.watch', () => undefined);
      return () => {
        off();
        tracked();
      };
    },
  };

  // ---- render and problems ----
  const problems: PanelProblem[] = [];
  let live = true;
  const react: KitRenderer = renderer(element);

  // ---- commands (contract 2): checked against the declaration as the shell checks them ----
  const sent: SentCommand[] = [];
  const mapped = new Set(opts.mapped ?? viewType.commands.map((i) => i.id));
  const commands: PanelContext2['commands'] = {
    available: (intent) =>
      live && mapped.has(intent) && viewType.commands.some((i) => i.id === intent),
    send: (intent, params) => {
      const outcome = sendOutcome(intent, params);
      sent.push({ intent, params: { ...params }, outcome });
      return Promise.resolve(outcome);
    },
  };
  const sendOutcome = (
    intent: string,
    params: Readonly<Record<string, IntentValue>>
  ): CommandOutcome => {
    if (!live) {
      return { status: 'not-sent', message: 'This panel is closed.' };
    }
    const declared = viewType.commands.find((i) => i.id === intent);
    if (declared === undefined || !mapped.has(intent)) {
      return { status: 'not-sent', message: `'${intent}' is not available` };
    }
    const problem = intentParamsProblem(declared.params, params);
    if (problem !== undefined) {
      return { status: 'not-sent', message: problem };
    }
    return opts.outcome?.(intent, params) ?? { status: 'done' };
  };

  const ctx: PanelContext2 = {
    commands,
    data,
    bound: (slot) => bound.has(slot),
    options: resolveOptions(viewType, opts.config),
    settings,
    theme: {
      token: (name) => tokens[name],
      echarts: () => deriveEChartsTheme(tokens),
      onChange: (cb) => add('theme', cb),
    },
    visibility: {
      get visible() {
        return visible;
      },
      onChange: (cb) => add('visibility', cb),
    },
    regionLabel: { get: () => label, onChange: (cb) => add('regionLabel', cb) },
    selection: { report: () => undefined },
    render: (node) => {
      if (live) {
        react.request(node);
      }
    },
    reportProblem: (problem) => {
      if (live) {
        problems.push(problem);
      }
    },
  };

  return {
    ctx,
    sent,
    element,
    problems,
    listenerErrors,
    get renderErrors() {
      return react.errors;
    },
    get rendered() {
      return react.requested;
    },
    change: () => {
      grow();
      if (viewType.data.mode === 'series') {
        // As the shell's series feed: after the buffers update, in a microtask.
        queueMicrotask(() => {
          notify('data');
        });
      } else {
        notify('data');
      }
    },
    toggleTheme: () => {
      tokens = tokens === LIGHT ? DARK : LIGHT;
      notify('theme');
    },
    setVisible: (next) => {
      visible = next;
      notify('visibility', next);
    },
    setRegionLabel: (next) => {
      label = next;
      notify('regionLabel');
    },
    changeSettings: async () => {
      for (const decl of viewType.settings) {
        const current = accessor.get<unknown>(decl.id);
        const next = candidates(decl).find((v) => v !== current && accessor.validates(decl.id, v));
        if (next !== undefined) {
          const scope = (decl.scopes?.[0] ?? 'global') as Parameters<typeof accessor.set>[2];
          await accessor.set(decl.id, next, scope);
        }
      }
    },
    flush: async (frames = 1) => {
      await react.flush();
      await settle(frames);
      await react.flush();
    },
    subscriptions: () => {
      const out: Partial<Record<ListenerKind, number>> = {};
      for (const [kind, set] of listeners) {
        if (set.size > 0) {
          out[kind] = set.size;
        }
      }
      return out;
    },
    retire: () => {
      // As the shell's unmountPack: the pack's portal is cleared after its dispose, so a React pack whose
      // dispose does not render(null) itself still has its tree (and its effects' cleanups) unmounted.
      react.request(null);
      live = false;
    },
    close: async () => {
      live = false;
      await react.close();
      element.remove();
    },
  };
}

/** Values to try for a setting, in order; the first valid one that differs from the current wins. */
function candidates(decl: ViewTypeDeclaration['settings'][number]): unknown[] {
  const bounds = [decl.minimum, decl.maximum].filter((n): n is number => n !== undefined);
  switch (decl.type) {
    case 'boolean':
      return [true, false];
    case 'enum':
      return [...(decl.values ?? [])];
    case 'integer':
    case 'number':
    case 'duration':
      return [...bounds.map(Math.round), 1, 2, 0];
    case 'decimal':
      return [...bounds.map(String), '1.5', '2.5'];
    case 'color':
      return ['#336699', '#993366'];
    default:
      return ['kit', 'kit-2'];
  }
}

/** Microtasks, then `frames` animation frames (a frame-deferred paint runs inside the check). */
async function settle(frames: number): Promise<void> {
  await Promise.resolve();
  for (let i = 0; i < frames; i++) {
    await frame();
  }
  await Promise.resolve();
}

function frame(): Promise<void> {
  return new Promise((resolve) => {
    // Bounded: a test that stubbed requestAnimationFrame (or a DOM without one) still settles.
    const timer = setTimeout(resolve, 50);
    if (typeof requestAnimationFrame === 'function') {
      requestAnimationFrame(() => {
        clearTimeout(timer);
        resolve();
      });
    }
  });
}
