/**
 * The ONE mapping from a registry {@link ActionModel} to the presentational {@link LabeledActionModel}
 * every surface renders (ADR-0029 §1/§4).
 *
 * Four surfaces build that shape — the menu bar, the view toolbar, the panel header and the shared
 * overflow menu — and before this existed each did it inline. That was fine while the mapping was three
 * fields copied across; a toggle makes it a *rule* (which glyph, whether `pressed` is even present),
 * and a rule implemented four times is a rule that will disagree with itself. Same reason
 * `toolbarSlot` is shared between the two toolbar surfaces.
 *
 * It deliberately does NOT decide enablement or visibility — those are `evaluateAction`'s, per surface
 * and per context.
 */
import type { LabeledActionModel } from '@soliscode/components';
import type { Scope, SettingsAccessor, SettingsService } from '@soliscode/settings';
import { useEffect, useReducer } from 'react';

import type { ExprContext } from '@soliscode/expr';

import type { ActionModel } from './interpreter.js';
import { resolveToggleState } from './toggle-state.js';
import {
  toggleKey,
  toggleRowKey,
  toggleViewKey,
  type TogglePendingStore,
} from './toggle-pending.js';

/**
 * Re-render the calling surface on ANY committed settings mutation.
 *
 * A settings-backed toggle's pressed state lives outside React, and `useSetting` subscribes to ONE id
 * — so a surface that uses it for `labelStyle` and nothing else tracks its own label style perfectly
 * while every toggle beside it goes stale, which looks identical to a working control until somebody
 * changes the value. Every surface that can host a toggle needs this, so it lives here beside
 * {@link presentAction} rather than being written out three times.
 *
 * Cheap by construction: actions are user-initiated and low-rate, so this fires only on a write and
 * never on the data plane.
 */
export function useSettingsRefresh(service: SettingsService | undefined): void {
  const [, refresh] = useReducer((n: number) => n + 1, 0);
  useEffect(() => service?.onChange(refresh), [service]);
}

export interface PresentOptions {
  /** The guard result for this surface's context; a disabled affordance still renders, greyed. */
  enabled: boolean;
  onInvoke: () => void;
  /**
   * What a settings-backed toggle needs to read its state: the service, the app id, and the surface's
   * evaluation context. NOT a ready-made accessor — the binding depends on the ACTION's write scope,
   * not the surface's (see {@link toggleAccessor}), so building it here is the only way the read and
   * the write cannot drift apart.
   *
   * Omitted by a surface that has no service; such a toggle then renders **off** rather than throwing,
   * and the tests pin per surface that no real surface is in that state.
   */
  settings?: { service: SettingsService; appId: string; ctx: Record<string, unknown> };
  /**
   * What a DATA-backed toggle needs: the surface's evaluation context, and the store holding its
   * in-flight state (ADR-0029 §2). Omitted by a surface that cannot host one — `state.when` is
   * view/row only, so the panel header and the menu bar never do.
   */
  toggles?: { ctx: ExprContext; pending: TogglePendingStore };
}

/**
 * Whether this action renders as a toggle, and — when it does — its current state.
 *
 * `undefined` for a button or dropdown, so {@link LabeledActionModel.pressed} stays absent and the
 * affordance keeps plain-button semantics. The distinction matters to assistive technology: a button
 * reporting `aria-pressed="false"` is an unpressed toggle, which is a different control.
 */
function toggleState(
  action: ActionModel,
  settings: SettingsAccessor | undefined
): boolean | undefined {
  if (action.control !== 'toggle') {
    return undefined;
  }
  if (action.target.kind === 'setting') {
    // Coerced rather than asserted: `get<T>` is a type assertion, and a mis-declared setting (a string
    // where a boolean belongs) would otherwise decide the control by truthiness — where `'no'` reads as
    // ON. Same rule the table view applies to `grid.quickSearch` (#147).
    return settings?.get(action.target.setting) === true;
  }
  return false; // data-backed toggles arrive in slice 1b; until then nothing reports a state
}

/**
 * The accessor a settings-backed toggle must both READ and WRITE through — bound to the scope the
 * action writes, not to the surface's full leaf context.
 *
 * The distinction is the whole finding (MR review round 2). A surface binds `{appId, panelId, viewId}`
 * so everything on it resolves correctly, but `accessor.get` then returns the **cascade-effective**
 * value while the write goes to `target.scope`. An inherited panel-scope toggle rendered in a row menu
 * over a view carrying a view-level override therefore reads the view's value and writes the panel's:
 * the control shows `true`, the click writes `false` one scope up, the effective value is unchanged,
 * and the toggle visibly does not move. Reading at the write scope makes a click always change what
 * the control displays.
 */
export function toggleAccessor(
  service: SettingsService,
  appId: string,
  ctx: Record<string, unknown>,
  scope: Scope
): SettingsAccessor {
  const leaf = settingsContextFrom(appId, ctx);
  // Narrowed to what the write scope can address: an `app`-scope toggle must not see a panel override,
  // and neither may see a view one.
  return service.accessor(
    scope === 'panel' && leaf.panelId !== undefined
      ? { appId: leaf.appId, panelId: leaf.panelId }
      : { appId: leaf.appId }
  );
}

/**
 * The settings context for a surface holding an evaluation `ctx` — `{ appId }` plus whichever of
 * `panelId`/`viewId` the context carries.
 *
 * Extracted because two callers need exactly this and got it slightly differently: `invokeAction`
 * builds it to WRITE, and the row menu needs the same binding to READ. A toggle whose write scope and
 * read scope are derived by two pieces of code is a toggle that will one day render one state and
 * change another.
 */
export function settingsContextFrom(
  appId: string,
  ctx: Record<string, unknown>
): { appId: string; panelId?: string; viewId?: string } {
  const idOf = (key: string): string | undefined => {
    const node = ctx[key];
    return typeof node === 'object' && node !== null ? (node as { id?: string }).id : undefined;
  };
  const panelId = idOf('panel');
  const viewId = idOf('view');
  return {
    appId,
    ...(panelId !== undefined ? { panelId } : {}),
    ...(viewId !== undefined ? { viewId } : {}),
  };
}

/** Map an action + its surface context onto the shape {@link LabeledActionModel} renders. */
export function presentAction(action: ActionModel, opts: PresentOptions): LabeledActionModel {
  const binding =
    opts.settings !== undefined && action.target.kind === 'setting'
      ? toggleAccessor(
          opts.settings.service,
          opts.settings.appId,
          opts.settings.ctx,
          action.target.scope
        )
      : undefined;
  const data =
    opts.toggles !== undefined && action.state?.kind === 'when'
      ? resolveToggleState(action, opts.toggles.ctx)
      : undefined;
  const pendingNow =
    data !== undefined && opts.toggles !== undefined
      ? opts.toggles.pending.isPending(
          toggleKey(action.id, toggleViewKey(opts.toggles.ctx), toggleRowKey(opts.toggles.ctx)),
          data.value
        )
      : false;
  // A data-backed toggle shows what the DATA says, never an optimistic flip — including while
  // pending, where it keeps the old value and is disabled rather than moving early.
  // `mixed` is ARIA's value for a disagreeing selection — still a toggle, just undecided (and
  // disabled below, so the ambiguity can never be actioned).
  const pressed =
    data !== undefined ? (data.mixed ? 'mixed' : data.value) : toggleState(action, binding);
  return {
    label: action.label,
    // A toggle's glyph IS its state, so it comes from `icons`; a button's from `icon`. The interpreter
    // has already dropped any action that declared the wrong one for its control type, so there is no
    // fallback to pick here — an absent glyph means the action declared none, and `LabeledAction`
    // shows text.
    icon: pressed === undefined ? action.icon : pressed ? action.icons?.on : action.icons?.off,
    ...(action.description !== undefined ? { description: action.description } : {}),
    // Disabled when the guard says so, while a request is in flight, and whenever the state is not
    // determinate — a `mixed` selection or an unreadable value. A toggle that cannot say what it is
    // must not accept a click that would mean something it never showed.
    disabled: !opts.enabled || pendingNow || (data !== undefined && data.value === undefined),
    ...(pressed === undefined ? {} : { pressed }),
    ...(pendingNow ? { pending: true } : {}),
    onInvoke: opts.onInvoke,
  };
}
