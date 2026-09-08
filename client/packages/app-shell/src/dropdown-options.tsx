/**
 * What a dropdown's values are, when the action asks the server for them (ADR-0029 §3/§7, #152).
 *
 * **One resolver, three surfaces.** A dropdown renders as a toolbar `Select`, as a row-inline popup,
 * and — since slice 3 — as a value submenu inside a menu. The first two reach their values through
 * `presentAction`; the third reads them off the action. Wiring the round trip into one or two of those
 * is how this issue came to exist in the first place: everything under the surface was built, and a
 * feature that changes nothing a user sees is indistinguishable from one that was never written.
 *
 * The transport, the supersession and the retention all already exist in `action-params-loader`. This
 * is the part that decides what a control SHOWS.
 */
import { createContext, useContext, type ReactElement, type ReactNode } from 'react';
import type { ActionParamsResult } from '@soliscode/connection';
import { plainOptions, type ChoiceOption } from '@soliscode/components';

import {
  ACTION_PARAMS_STALE_METADATA,
  type ActionParamsLoader,
  type ActionParamsQuery,
} from './action-params-loader.js';
import { LINK_PANEL_FROM_LIST_ACTION, type ActionModel } from './interpreter.js';

/**
 * How many options a surface will draw. Mirrors the server's `MAX_OPTIONS_PER_PARAM`, deliberately:
 * the server already refuses to send more, so a client cap at the same number can only ever fire on a
 * server that disagrees with this one — and then it says so, rather than rendering a prefix. A silently
 * truncated list is a guard that cannot fail, because the user cannot tell it from a short one.
 */
export const MAX_RENDERED_OPTIONS = 500;

/** Which copy of a control is asking. Two live copies of one action must not supersede each other. */
export interface DropdownSurface {
  /** `topbar` | `panel-header` | `view-toolbar` | `row` | `row-inline` — the presentation branch. */
  container: string;
  /** The surface INSTANCE: the same action in two panels is two controls asking two questions. */
  instance: string;
  /**
   * The selection this surface acts over, read at ASK time rather than captured at render.
   *
   * On the SURFACE, not the app-wide runtime, because it is the one part of a request's subject that
   * differs per surface: a view toolbar asks about its grid's selection, a row menu about the row it
   * opened over, the menu bar about nothing. One runtime and per-surface selection is what lets the
   * runtime be provided once, which is what stops the next control being missed.
   */
  selectionKeys: () => readonly string[];
}

/**
 * The panel a surface belongs to, for a framework list that is answered locally — or `undefined`
 * where there is no panel to answer for (the menu bar).
 *
 * The nesting is why this is a function rather than an `=== 'panel-header'` test at each call site.
 * A dropdown rendered inside the panel header's OVERFLOW MENU sits under a nested surface whose
 * container is `panel-header:menu` ({@link DropdownSurfaceNested}), so an exact match answers
 * `undefined` for it and the list comes back empty — which is what shipped: the "Link to" submenu in
 * the overflow menu has been blank since it existed, while every test drove the pinned strip copy
 * beside it and passed. One spelling of the question, used by every framework list.
 */
export function panelOfSurface(surface: DropdownSurface | undefined): string | undefined {
  if (surface === undefined) {
    return undefined;
  }
  const [root] = surface.container.split(':');
  return root === 'panel-header' ? surface.instance : undefined;
}

/**
 * The surface key for one live dropdown.
 *
 * The scope-qualified action id alone is not enough: since slice 3 the same action can be on screen
 * twice at once — inline in a strip and as an item in that surface's menu, which is the complete list —
 * and keying on the action would make opening one cancel the other's in-flight request. That looks
 * exactly like a dropdown that intermittently fails to populate, which is the worst kind of bug to own.
 *
 * The SELECTION is deliberately absent: it belongs to the request signature, where a changed selection
 * means the same control asking a new question and correctly superseding itself.
 */
export function dropdownSurfaceKey(surface: DropdownSurface, scopedActionId: string): string {
  return `dropdown:${surface.container}:${surface.instance}:${scopedActionId}`;
}

/** What a surface needs in order to draw the control. */
export interface DropdownOptionsState {
  /**
   * The options to render — value plus label. The declared enum until the server answers otherwise,
   * and for a FRAMEWORK dropdown a list the shell resolves locally (#119), which is the only kind
   * whose labels are not its values.
   */
  values: readonly ChoiceOption[];
  /** A request is in flight: show one non-selectable busy row, and mark the trigger `aria-busy`. */
  busy: boolean;
  /**
   * Why the control is disabled, or undefined when it is not. Covers BOTH §7 latches — an error or a
   * timeout, and an empty option list, which §7 calls a valid answer meaning "no choices here".
   */
  disabledReason?: string;
  /** The server sent more than this client will draw; the surface says so rather than truncating. */
  truncated: boolean;
}

/** The declared values, which are what every fallback falls back TO. */
function declared(action: ActionModel): readonly ChoiceOption[] {
  return plainOptions(action.choiceValues ?? []);
}

/**
 * Turn one reply into what the control shows.
 *
 * `unsupported` and a stale-metadata race are **deployment facts, not failures** (§7): the control
 * falls back to what the document declares and carries on. A reply that is `ok` but omits the param
 * this dropdown names is a different thing — the server answered a question about this action and said
 * nothing about the value set the control exists to show — so it fails closed.
 */
export function optionsFrom(
  action: ActionModel,
  param: string,
  result: ActionParamsResult | undefined
): DropdownOptionsState {
  if (result === undefined) {
    return { values: declared(action), busy: false, truncated: false };
  }
  if (result.kind === 'unsupported') {
    return { values: declared(action), busy: false, truncated: false };
  }
  if (result.kind === 'error') {
    // STALE_METADATA is the one error that is not one: metadata moved under a request in flight,
    // which is a race rather than something the user can act on, so §7 calls it INERT — the control
    // falls back to its declared values exactly as `unsupported` does.
    if (result.code === ACTION_PARAMS_STALE_METADATA) {
      return { values: declared(action), busy: false, truncated: false };
    }
    return {
      values: [],
      busy: false,
      disabledReason: result.message === '' ? result.code : result.message,
      truncated: false,
    };
  }
  const values = result.options[param];
  if (values === undefined) {
    return {
      values: [],
      busy: false,
      disabledReason: `the server returned no options for '${param}'`,
      truncated: false,
    };
  }
  if (values.length === 0) {
    // §7: an empty list is a VALID answer meaning "no choices in this context" — the control renders
    // disabled, not errored, and stays that way until the question changes.
    return { values: [], busy: false, disabledReason: 'No choices here', truncated: false };
  }
  return {
    // §7 answers with strings, which ARE their labels — the adapter says so once, here, rather than
    // leaving each of the three renderings to assume it.
    values: plainOptions(values.slice(0, MAX_RENDERED_OPTIONS)),
    busy: false,
    truncated: values.length > MAX_RENDERED_OPTIONS,
  };
}

/** Everything the resolver needs that is not the action itself. */
export interface DropdownOptionsDeps {
  loader: ActionParamsLoader;
  surface: DropdownSurface;
  /** The request's subject, minus the action id — the surface knows its table and selection. */
  query: Omit<ActionParamsQuery, 'action'>;
}

/**
 * The state a dropdown should render right now, without asking.
 *
 * Called on every render: it reports the retained answer for the CURRENT question, so a control the
 * server disabled comes back to life the moment the selection, the action or the metadata moves —
 * which is §7's rule, expressed as a lookup rather than as invalidation anybody has to remember.
 */
export function currentOptions(
  action: ActionModel,
  deps: DropdownOptionsDeps
): DropdownOptionsState {
  if (action.optionsFromServer !== true || action.scopedId === undefined) {
    return { values: declared(action), busy: false, truncated: false };
  }
  const key = dropdownSurfaceKey(deps.surface, action.scopedId);
  const query = { ...deps.query, action: action.scopedId };
  if (deps.loader.inFlight(key) !== undefined) {
    // §7: while in flight the list is EMPTY and busy — never the declared values as a placeholder,
    // because a list that changes under the user's cursor is worse than one that is briefly bare.
    return { values: [], busy: true, truncated: false };
  }
  return optionsFrom(action, paramOf(action), deps.loader.retained(key, query));
}

/** The command param this dropdown fills — the one key of `options` it may read. */
export function paramOf(action: ActionModel): string {
  return action.target.kind === 'command' ? (action.target.param ?? '') : '';
}

/**
 * Ask, when the control opens. Resolves once the answer is in (or was superseded, in which case the
 * caller does nothing — the newer opening owns the control).
 */
export function requestOptions(
  action: ActionModel,
  deps: DropdownOptionsDeps
): Promise<void> | undefined {
  if (action.optionsFromServer !== true || action.scopedId === undefined) {
    return undefined;
  }
  const key = dropdownSurfaceKey(deps.surface, action.scopedId);
  const query = { ...deps.query, action: action.scopedId };
  if (deps.loader.retained(key, query) !== undefined) {
    return undefined; // already answered for this exact question; §7's latch, not a re-ask
  }
  return deps.loader.request(key, query).then(() => undefined);
}

/** Forget an in-flight request — the control closed, or its host did. */
export function cancelOptions(action: ActionModel, deps: DropdownOptionsDeps): void {
  if (action.scopedId !== undefined) {
    deps.loader.cancel(dropdownSurfaceKey(deps.surface, action.scopedId));
  }
}

/**
 * What a surface needs in order to be ABLE to ask — supplied once by the shell and shared by every
 * surface, so no surface invents its own idea of the request's subject.
 *
 * A surface with no connection omits it, and every dropdown renders its declared enum: that is the
 * documented fallback, not a degraded mode.
 */
export interface DropdownOptionsRuntime {
  /**
   * LAZY, all of it. The shell holds the loader and the model in refs, and a component that read
   * them while rendering would be reading a ref during render — which the React Compiler lint
   * rejects, correctly: a ref read during render is a value the compiler cannot see change.
   */
  loader: () => ActionParamsLoader;
  metadataVersion: () => string;
  metadataEtag: () => string;
  /**
   * The target command's `timeoutMs`, which §7 says bounds the request. The form's caller passes it
   * and the dropdown's did not, so every dropdown used the connection default instead of the deadline
   * the document asked for — a bound with a comment and no effect.
   */
  timeoutMsFor?: (commandId: string) => number | undefined;
  /**
   * The FRAMEWORK's own values for an action, when it has any (#119) — today the live windows behind
   * "Move to window…", whose labels are names and whose values are window ids.
   *
   * A third source beside the declared enum and §7's server round trip, and deliberately not a
   * variant of the latter: there is no request, so none of §7's machinery applies — no busy row, no
   * deadline, no retained answer.
   *
   * Since #173 an empty framework list IS disabled with a reason, which reads like §7's latch and
   * is not: it is recomputed on every render from live state, so it clears by itself the moment a
   * window appears or a link is cut. §7's latch is the thing ruled out here — a control left dead
   * until "the selection, the action or the metadata changes" when the real answer is that a window
   * closed. Undefined for every app action, which is all of them but two.
   */
  localOptionsFor?: (
    action: ActionModel,
    surface: DropdownSurface | undefined
  ) => readonly ChoiceOption[] | undefined;
}

/**
 * The deps for one live control.
 *
 * `tableRef` comes from the action's own `subjectTable` — the table the surface declaring it is bound
 * to — because a dropdown asks about the action, and the action already knows which table it acts on.
 * Undefined when the action carries no subject: there is no question to ask, so the control keeps its
 * declared values.
 */
export function dropdownDepsFor(
  runtime: DropdownOptionsRuntime | undefined,
  action: ActionModel,
  surface: DropdownSurface
): DropdownOptionsDeps | undefined {
  if (runtime === undefined || action.optionsFromServer !== true) {
    return undefined;
  }
  const commandId = action.target.kind === 'command' ? action.target.command : undefined;
  const timeoutMs = commandId === undefined ? undefined : runtime.timeoutMsFor?.(commandId);
  return {
    loader: runtime.loader(),
    surface,
    query: {
      tableRef: action.subjectTable ?? '',
      selectionKeys: [...surface.selectionKeys()],
      metadataVersion: runtime.metadataVersion(),
      metadataEtag: runtime.metadataEtag(),
      ...(timeoutMs === undefined ? {} : { timeoutMs }),
    },
  };
}

/** What `MenuNodes.optionsOf` returns for one action — undefined when it does not ask the server. */
export type MenuOptionsOf = (action: ActionModel) =>
  | {
      values: readonly ChoiceOption[];
      busy: boolean;
      disabledReason?: string;
      truncated: boolean;
      onOpen: () => void;
      onClose: () => void;
    }
  | undefined;

/** The `optionsOf` callback `MenuNodes` takes — reached through {@link useMenuOptionsOf}. */
function menuOptionsOf(
  runtime: DropdownOptionsRuntime | undefined,
  surface: DropdownSurface,
  /**
   * Redraw the surface. Required, not optional: the resolved list lives in the loader and the menu
   * reads it during render, so a caller that cannot redraw would render the declared values forever
   * — which is the defect this whole issue is.
   */
  refresh: () => void
) {
  return (action: ActionModel) => {
    // The framework's own list first: it is resolved, not requested, so it has no open/close round
    // trip to run. Checked HERE as well as in `ActionControl` because the two surfaces do not share
    // a renderer — the menu synthesizes its own value items and never touches the control — and a
    // resolver wired into only one of them would leave the menu, which is this feature's primary
    // surface, showing nothing.
    const local = localOptionsState(runtime, action, surface);
    if (local !== undefined) {
      return { ...local, onOpen: () => undefined, onClose: () => undefined };
    }
    const deps = dropdownDepsFor(runtime, action, surface);
    if (deps === undefined) {
      return undefined;
    }
    const state = currentOptions(action, deps);
    return {
      ...state,
      onOpen: () => {
        // Twice, as in `ActionControl`: once so §7's busy row appears, once when the answer lands.
        const pending = requestOptions(action, deps);
        refresh();
        void pending?.then(refresh);
      },
      onClose: () => {
        cancelOptions(action, deps);
        refresh();
      },
    };
  };
}

/**
 * The runtime, and the surface a control sits in, carried by CONTEXT rather than passed per control.
 *
 * Four review rounds each found another `ActionControl` that had not been given `options`: the
 * toolbars, then the row menu and menu bar and panel header, then the topbar pin strip, then the
 * menu-bar's direct actions and three legacy flat paths. There are eleven render sites. An optional
 * prop across eleven sites is not a wiring problem to finish, it is a shape that guarantees the next
 * one is missed — #143's lesson, which this repo has already learned once.
 *
 * So a control asks its context instead. A surface declares its container once, at its root, and
 * every control inside it — including ones added later, and the flat =<1.8 paths nobody remembered —
 * can ask. A surface that declares nothing yields `undefined`, and its dropdowns render their
 * declared enum, which is the documented fallback rather than a silent hole.
 */
const RuntimeContext = createContext<DropdownOptionsRuntime | undefined>(undefined);
const SurfaceContext = createContext<DropdownSurface | undefined>(undefined);

export function DropdownOptionsProvider({
  runtime,
  children,
}: {
  runtime: DropdownOptionsRuntime | undefined;
  children: ReactNode;
}): ReactElement {
  return <RuntimeContext.Provider value={runtime}>{children}</RuntimeContext.Provider>;
}

/** Declared once at a surface's root; every control inside inherits it. */
export function DropdownSurfaceProvider({
  surface,
  children,
}: {
  surface: DropdownSurface;
  children: ReactNode;
}): ReactElement {
  return <SurfaceContext.Provider value={surface}>{children}</SurfaceContext.Provider>;
}

/** What a control resolves for itself — no prop, so no site can forget it. */
export function useDropdownDeps(action: ActionModel): DropdownOptionsDeps | undefined {
  const runtime = useContext(RuntimeContext);
  const surface = useContext(SurfaceContext);
  return surface === undefined ? undefined : dropdownDepsFor(runtime, action, surface);
}

/**
 * Why a framework list is empty, in words true of EVERY way it can be empty.
 *
 * "No other panels to choose from" was wrong in the most ordinary workspace there is: open two
 * panels, link one to the other, then reopen the list on the sink. It is empty because the only
 * candidate is ALREADY a source, not because no other panel exists — `linkCandidates` excludes the
 * sink itself and everything it already follows. "Available to follow" is the property that ran out.
 *
 * Keyed by action rather than hard-coded, because this resolver is generic: a second framework list
 * would otherwise inherit a sentence about panels. The fallback is deliberately neutral.
 */
function emptyFrameworkListReason(action: ActionModel): string {
  return action.id === LINK_PANEL_FROM_LIST_ACTION
    ? 'No panels available to follow'
    : 'Nothing to choose from';
}

/**
 * The framework-resolved state for an action, or undefined when it has none (#119).
 *
 * Read on every render rather than requested on open, because that is what the values ARE: a live
 * mirror of the windows this session has. There is nothing to cancel and nothing to retain.
 */
function localOptionsState(
  runtime: DropdownOptionsRuntime | undefined,
  action: ActionModel,
  // The surface, because one framework list is per-SURFACE rather than app-wide: "Link to…" offers a
  // different set in each panel header (never the panel itself, never one it already follows), and
  // `instance` is the panel id for that container. `undefined` where there is no surface — a menu bar
  // — which resolves to no options, which is the honest answer for "link WHICH panel?".
  surface: DropdownSurface | undefined
): DropdownOptionsState | undefined {
  const values = runtime?.localOptionsFor?.(action, surface);
  if (values === undefined) {
    return undefined;
  }
  // An EMPTY framework list disables the control and says why, rather than opening on nothing
  // (#173). It became reachable when the link list stopped carrying a "Pick on screen…" row that
  // was always present — a panel that is the only one open, or that already follows everything,
  // now yields none. The two surfaces fail differently and both badly: a submenu opens as a blank
  // `role="menu"` box with focus stranded in it (the shape menu-nodes documents for §7's error
  // path), and an AntD `Select` shows its default "No data". Both read as broken rather than as
  // "there is nothing to pick", and neither says why. The affordance already exists on both — the
  // submenu renders `aria-disabled` + `title` from a reason, and `ActionControl` folds one into
  // `enabled`; only the reason was missing.
  //
  // Recomputed every render, which is what keeps it out of §7's latch territory (see the contract
  // on `localOptionsFor` above): it clears by itself when a window appears or a link is cut.
  if (values.length === 0) {
    return {
      values,
      busy: false,
      truncated: false,
      disabledReason: emptyFrameworkListReason(action),
    };
  }
  return { values, busy: false, truncated: false };
}

/** {@link localOptionsState} against the surface's own runtime — the `ActionControl` half. */
export function useLocalOptions(action: ActionModel): DropdownOptionsState | undefined {
  return localOptionsState(useContext(RuntimeContext), action, useContext(SurfaceContext));
}

/**
 * The `optionsOf` a menu needs, resolved from the same context.
 *
 * With no surface it resolves NOTHING, exactly as {@link useDropdownDeps} does. A substituted
 * `none/none` surface looked harmless and was the shape #143 says to delete: two provider-less menus
 * would share one surface key and cancel each other's requests, which presents as a dropdown that
 * intermittently fails to populate. The declared enum is the documented fallback; a shared sentinel
 * identity is not.
 */
export function useMenuOptionsOf(refresh: () => void): MenuOptionsOf {
  const runtime = useContext(RuntimeContext);
  const surface = useContext(SurfaceContext);
  const resolve = surface === undefined ? undefined : menuOptionsOf(runtime, surface, refresh);
  return (action) => resolve?.(action);
}

/**
 * A surface nested inside another — the menu a toolbar opens, whose controls are DIFFERENT live
 * copies from the ones in the strip beside it.
 *
 * Suffixing the parent's container rather than naming a new one keeps the two related and distinct at
 * once, and means a surface added later inherits whatever its parent declared instead of inventing an
 * identity that might collide.
 */
export function DropdownSurfaceNested({
  suffix,
  children,
}: {
  suffix: string;
  children: ReactNode;
}): ReactElement {
  const parent = useContext(SurfaceContext);
  return (
    <SurfaceContext.Provider
      value={
        parent === undefined
          ? undefined
          : {
              container: `${parent.container}:${suffix}`,
              instance: parent.instance,
              selectionKeys: parent.selectionKeys,
            }
      }
    >
      {children}
    </SurfaceContext.Provider>
  );
}
