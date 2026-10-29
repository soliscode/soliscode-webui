/**
 * The panel contract (ADR-0045 D4, #273; contract 2 adds `commands`, ADR-0048, #299). What a pack's
 * view type receives and returns.
 *
 * A pack never sees the connection, the subscription or the column names: the shell owns those and hands
 * the panel its data by SLOT, as the application's `bind` maps it. That is what lets an application use a
 * pack panel from metadata alone. It is API discipline, not a security boundary: a pack is code in the page
 * (ADR-0045 D1).
 *
 * The contract number is a FEATURE LEVEL within one shared-module generation (ADR-0048, "Versioning"):
 * contract 2 is contract 1 plus `commands`. The shared-module set (React, react-dom, antd, ECharts, this
 * package) and their majors define the generation; a major bump of any of them starts a new one.
 */
import type { ReactNode } from 'react';

import type { SettingsAccessor } from '@soliscode/settings';

/**
 * The newest contract this package describes. Contract 2 is contract 1 plus `commands` (ADR-0048): a
 * shell implementing 2 still mounts contract-1 packs, with contract 1's context.
 */
export const CONTRACT = 2;

/** A slot value as decoded: decimals arrive as strings, int64 and timestamps (epoch MICROS) as numbers. */
export type SlotValue = string | number | boolean | Uint8Array;

/** One row, read by slot name. */
export interface SlotRow {
  /** The row's key (stable across updates). */
  readonly key: string;
  /** The raw decoded value bound to `slot`, or undefined when the slot is unbound or the field absent. */
  get(slot: string): SlotValue | undefined;
  /** As a finite number (a decimal string is parsed — for display and plotting only), else undefined. */
  num(slot: string): number | undefined;
  /** A timestamp slot (epoch micros) as a Date, else undefined. */
  time(slot: string): Date | undefined;
}

/** `data.mode: "rows"`: a keyed window over the bound table. */
export interface RowsData {
  readonly mode: 'rows';
  rows(): readonly SlotRow[];
  total(): number;
  onChange(cb: () => void): Unsubscribe;
}

/**
 * One point of a series: its x and every value slot's value at that x. `x` is epoch MILLISECONDS when the
 * bound x column is a timestamp (the wire carries micros; the shell converts), else the column's number.
 */
export interface SeriesPoint {
  readonly x: number;
  get(slot: string): number | undefined;
}

/**
 * `data.mode: "series"`: history buffers, one series per ROW of the window when the view binds the
 * declared seriesKey slot (labelled by its value; at most 64 rows), else one series named ''. The depth
 * is the view's `historyDepth` option when the type declares one (an integer), else 1000 points.
 * Backfill from a history table is not provided in contract 1: a series fills from live updates.
 */
export interface SeriesData {
  readonly mode: 'series';
  series(): ReadonlyMap<string, readonly SeriesPoint[]>;
  onChange(cb: () => void): Unsubscribe;
}

export type Unsubscribe = () => void;

export type OptionValue = string | number | boolean;

/** A panel's own problem, shown by the shell in the panel (never a blank or broken panel, D8). */
export interface PanelProblem {
  readonly title: string;
  readonly detail?: string;
}

/**
 * The theme a panel reads: resolved token values, by token name. Every value obeys the shell's token
 * rule (#310): empty, a colour (`#rgb`, `#rrggbb`, `rgb()`/`rgba()` of plain numbers) or a `px` length,
 * never a `var()` and never `;{}"'<>\*@:`. A pack may rely on that syntax; one that writes a value into
 * HTML should still pass it through its own canonical form (the finance pack serialises through a
 * canvas, #309), so a widened grammar later cannot reach it.
 */
export interface PanelTheme {
  token(name: string): string | undefined;
  /**
   * The ECharts theme object the shell's own charts use, derived from the CURRENT tokens: text, axes,
   * grid lines, tooltip, the series palette and the font (canvas text takes no part in the CSS cascade,
   * so a chart that omits it draws in ECharts' default font). A pack that draws with ECharts passes it to
   * `init` and, after `onChange`, to `setTheme`, so its chart matches the core charts.
   */
  echarts(): object;
  onChange(cb: () => void): Unsubscribe;
}

export interface PanelContext {
  readonly data: RowsData | SeriesData;
  /** Whether the application bound `slot` (always true for a required slot): an optional slot may be absent. */
  bound(slot: string): boolean;
  /** The view's `config`, validated, with every option's declared default applied. */
  readonly options: Readonly<Record<string, OptionValue>>;
  readonly settings: SettingsAccessor;
  readonly theme: PanelTheme;
  readonly visibility: {
    readonly visible: boolean;
    onChange(cb: (visible: boolean) => void): Unsubscribe;
  };
  /** The region's resolved name, for a panel that draws its own title. */
  readonly regionLabel: { get(): string | undefined; onChange(cb: () => void): Unsubscribe };
  /** Report the row the user selected (or null); linking is wired by the shell. */
  readonly selection: { report(row: SlotRow | null): void };
  /**
   * Render React UI into the shell's ONE tree (its theme, density and locale apply). A pack must never
   * call `createRoot`: context does not cross roots, so its antd would be unthemed (D4).
   */
  render(node: ReactNode): void;
  reportProblem(problem: PanelProblem): void;
}

/** An intent param's value, per its declared type: a decimal as a plain string, an integer as a number. */
export type IntentValue = string | number | boolean;

/** The terminal outcome of one send. Exactly one per send; the promise never rejects (ADR-0048 D3). */
export type CommandOutcome =
  | { readonly status: 'done' }
  /** Rejected by the server or the plugin; field errors are flattened into the message. */
  | { readonly status: 'refused'; readonly message: string }
  /** Sent, but timed out or disconnected: the command may or may not have been applied. */
  | { readonly status: 'unknown'; readonly message: string }
  /** Never sent: unavailable, a closed or stale panel, params that do not match the intent, or a bind failure. */
  | { readonly status: 'not-sent'; readonly message: string };

/**
 * The command intents a view type declared, as the application mapped them for this view (ADR-0048). A
 * pack never sees the application's command or its params, only its own intents and their outcomes.
 *
 * Send only in response to the user's gesture on the panel: a command is a user's act. The shell checks
 * it only partly (where the browser reports user activation), the kit fails a pack that sends with no
 * gesture, and the server's role and param checks still apply.
 *
 * Declaring intents: prefer ONE INTENT PER CHOICE THE USER MAKES over an enum param (the finance ladder
 * declares `buy` and `sell`, not `order` with a `side`). The application's mapping binds each command
 * param with an expression, and the expression language has no conditional, so a `side` the application
 * spells `BUY`/`SELL` is a literal per intent (`"'BUY'"`), never a value map.
 */
export interface PanelCommands {
  /**
   * Whether `intent` can be sent now: the application mapped it for this view at mount, and the panel is
   * neither closed nor stale. It never turns true after mount, so a panel may build its UI from it at
   * mount; `send` is the fence, and a panel that skips `available` is still refused.
   */
  available(intent: string): boolean;
  /**
   * Send `intent`. Every declared param must be present with its declared type. A failure other than
   * `done` is also shown to the user by the shell as a notification.
   */
  send(intent: string, params: Readonly<Record<string, IntentValue>>): Promise<CommandOutcome>;
}

/** Contract 2's context: contract 1's, plus `commands`. */
export interface PanelContext2 extends PanelContext {
  readonly commands: PanelCommands;
}

export interface PanelInstance {
  dispose(): void;
}

/** A contract-1 mount: its context has no `commands`, so its source cannot name them. */
export type MountPanel = (element: HTMLElement, ctx: PanelContext) => PanelInstance;
/**
 * A contract-2 mount. A contract-2 pack may still type a view's mount as `MountPanel`, which is how a
 * panel that must not send says so.
 */
export type MountPanel2 = (element: HTMLElement, ctx: PanelContext2) => PanelInstance;

/** A pack's module, discriminated by contract, so the shell builds the matching context without a cast. */
export type PackModule =
  | {
      readonly id: string;
      readonly version: string;
      readonly contract: 1;
      readonly views: Readonly<Record<string, MountPanel>>;
    }
  | {
      readonly id: string;
      readonly version: string;
      readonly contract: 2;
      readonly views: Readonly<Record<string, MountPanel2>>;
    };

/** A pack's module: its id, version, contract and one mount per declared view-type NAME. */
export function definePack(
  pack:
    | { id: string; version: string; contract: 1; views: Record<string, MountPanel> }
    | { id: string; version: string; contract: 2; views: Record<string, MountPanel2> }
): PackModule {
  // Narrowed per contract, so each branch's views keep their own mount type (no cast).
  if (pack.contract === 1) {
    return Object.freeze({ ...pack, views: Object.freeze({ ...pack.views }) });
  }
  return Object.freeze({ ...pack, views: Object.freeze({ ...pack.views }) });
}
