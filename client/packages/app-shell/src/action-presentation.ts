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
import { plainOptions } from '@soliscode/components';
import type { ActionChoice, ChoiceOption, LabeledActionModel } from '@soliscode/components';
import type { Scope, SettingsAccessor, SettingsService } from '@soliscode/settings';
import { useEffect, useReducer } from 'react';

import type { ActionModel } from './interpreter.js';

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
   * A DATA-backed toggle's resolved state and in-flight flag (ADR-0029 §2). The surface resolves
   * these — it is the one that holds the row and the pending store — and this only presents them.
   */
  toggle?: { state: boolean | undefined; pending: boolean };
  /**
   * A dropdown's RESOLVED values, when the action asks the server for them (ADR-0029 §7, #152).
   *
   * Supplied the same way `toggle` is, and for the same reason: this function maps an action onto a
   * model and stays pure, so the round trip that decides the values happens outside it. Absent, the
   * declared enum is what renders — which is every action that does not opt in, and the documented
   * fallback for the ones that do when the deployment cannot answer.
   */
  options?: {
    values: readonly ChoiceOption[];
    busy: boolean;
    disabledReason?: string;
    truncated?: boolean;
    /** Fired when the list opens — this is what asks the server (§7). */
    onOpen?: () => void;
    onClose?: () => void;
  };
  /**
   * What a DROPDOWN does with the value the user picks (ADR-0029 §3).
   *
   * Only the callback: the value SET comes off the action, resolved once at interpret time, because
   * that is the only place that has already proved the param usable. A surface that had to re-derive
   * it would be one of six copies of a rule with one owner.
   *
   * Omitted by a surface with no invocation path; the dropdown then renders with its values and does
   * nothing on pick, which is the degraded state such a surface genuinely is.
   */
  onSelect?: (value: string) => void;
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
    // ON. The same coercion rule the table view applies to its own settings (#147).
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
  // A data-backed toggle shows what the DATA says, never an optimistic flip — including while
  // pending, where it keeps the old value and is disabled rather than moving early.
  const pressed = opts.toggle !== undefined ? opts.toggle.state : toggleState(action, binding);
  // `choice` present ⇒ a dropdown, exactly as `pressed` present ⇒ a toggle. The two are mutually
  // exclusive by control type and the interpreter already enforces that, so no surface has to.
  // The resolved list wins when there is one. `busy` renders as an EMPTY list (§7: never the declared
  // values as a placeholder, because a list that changes under the user's cursor is worse than one
  // that is briefly bare) — which the surface pairs with its own busy row.
  // The DECLARED fallback adapts here: a metadata enum's values are their own labels, and saying so
  // once at the boundary is what lets every renderer read one shape (#119).
  const values: readonly ChoiceOption[] | undefined =
    action.control === 'dropdown'
      ? (opts.options?.values ??
        (action.choiceValues === undefined ? undefined : plainOptions(action.choiceValues)))
      : undefined;
  const choice: ActionChoice | undefined =
    values === undefined
      ? undefined
      : {
          values,
          onSelect: opts.onSelect ?? ((): void => undefined),
          // The round trip rides on the CHOICE, so every renderer of a dropdown gets it: the AntD
          // `Select`, the row-inline popup, and the value submenu all read one model.
          ...(opts.options?.onOpen === undefined ? {} : { onOpen: opts.options.onOpen }),
          ...(opts.options?.onClose === undefined ? {} : { onClose: opts.options.onClose }),
          ...(opts.options?.busy === true ? { busy: true } : {}),
          ...(opts.options?.truncated === true
            ? { truncatedNote: `showing the first ${String(values.length)}` }
            : {}),
        };
  return {
    label: action.label,
    // A toggle's glyph IS its state, so it comes from `icons`; a button's from `icon`. The interpreter
    // has already dropped any action that declared the wrong one for its control type, so there is no
    // fallback to pick here — an absent glyph means the action declared none, and `LabeledAction`
    // shows text.
    icon: pressed === undefined ? action.icon : pressed ? action.icons?.on : action.icons?.off,
    ...(action.description !== undefined ? { description: action.description } : {}),
    // AFTER the action's own description, so it WINS. §7 disables the control "with the error in its
    // tooltip"; spread before it, the reason was masked by any action that declared a description —
    // which is most of them, and precisely the ones whose failure a user would want explained.
    ...(opts.options?.disabledReason === undefined
      ? {}
      : { description: opts.options.disabledReason }),
    disabled: !opts.enabled,
    ...(pressed === undefined ? {} : { pressed }),
    ...(opts.toggle?.pending === true ? { pending: true } : {}),
    ...(choice === undefined ? {} : { choice }),
    onInvoke: opts.onInvoke,
  };
}
