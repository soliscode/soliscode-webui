/**
 * One rendered action, for every React surface (ADR-0029 §2/§3, #148 slice 1b-2).
 *
 * The surfaces used to call `presentAction` inline, which was fine while an action's state came only
 * from the action. A **bound** toggle observes a live subscription, and that needs a hook — and a hook
 * cannot live inside the `for` loop a toolbar builds its children with. So each action becomes a
 * component, and the hook has somewhere to be.
 *
 * The split is worth stating: `presentAction` maps an action onto a **model**, and stays pure. This
 * adds the part that is per-surface and stateful — the observer, its subject set, and the pending
 * entries those subjects own.
 */
import { LabeledAction, plainOptions, type LabelStyle } from '@soliscode/components';
import type { CommandDefinition } from '@soliscode/components';
import type { ConnectionClient } from '@soliscode/connection';
import type { CommandTracker } from '@soliscode/data';
import type { ExprContext } from '@soliscode/expr';
import { useEffect, useReducer, type ReactElement } from 'react';

import { presentAction, type PresentOptions } from './action-presentation.js';
import {
  cancelOptions,
  currentOptions,
  requestOptions,
  useDropdownDeps,
  useLocalOptions,
} from './dropdown-options.js';
import type { ActionModel } from './interpreter.js';
import { commandTargetOf, submitToggle } from './toggle-invoke.js';
import { toggleKey, type TogglePendingStore } from './toggle-pending.js';
import { useBoundToggle } from './use-bound-toggle.js';

/** What a surface must supply for a BOUND toggle to observe and act. Omit it and one renders inert. */
export interface BoundToggleRuntime {
  connection: Pick<ConnectionClient, 'subscribe'> | undefined;
  pending: TogglePendingStore;
  /** This surface's identity — the first component of a pending key. */
  surfaceKey: string;
  /**
   * An ACCESSOR, not a captured tracker. A connection swap replaces it, and a value captured when
   * the surface first rendered would submit through a tracker nobody is listening to — the same
   * reason the editing services next door are accessors. It also keeps the shell's builder from
   * dereferencing a ref during render, which the React compiler rightly refuses.
   */
  tracker: () => Pick<CommandTracker, 'submit'> | null;
  command: (id: string) => CommandDefinition | undefined;
  onFailure: (message: string) => void;
}

export interface ActionControlProps {
  action: ActionModel;
  ctx: ExprContext;
  enabled: boolean;
  labelStyle: LabelStyle;
  size?: 'small' | 'middle' | 'large';
  /** Emitted as `data-action`; surfaces use it for tests and e2e. */
  name?: string;
  /** Extra `data-*` attributes the surface attaches (the menu bar tags its target kind). */
  data?: Record<string, string>;
  settings?: PresentOptions['settings'];
  onInvoke: () => void;
  onSelect?: (value: string) => void;
  /**
   * Run after ANY activation, whichever path took it — the surface's own housekeeping.
   *
   * A transient surface dismisses itself on invoke, and used to do that inside `onInvoke`. A bound
   * toggle REPLACES `onInvoke` with its own submit, so the dismissal silently stopped happening for
   * exactly one control type: the row menu stayed open after a bound toggle was clicked, which is
   * the one thing every caller of it assumes cannot occur.
   */
  afterInvoke?: () => void;
  bound?: BoundToggleRuntime;
}

export function ActionControl({
  action,
  ctx,
  enabled,
  labelStyle,
  size,
  name,
  data,
  settings,
  onInvoke,
  onSelect,
  afterInvoke,
  bound,
}: ActionControlProps): ReactElement {
  const binding = useBoundToggle(action, ctx, bound?.connection);
  // A pending change is not a DATA change, so no delta carries it: `begin` fires on the click and
  // `fail` on a reject or timeout, both while the observation sits still. Without this the control
  // submits and never says so — the exact defect slice 1b-1b found on the inline surface, arriving
  // here because this surface was written after it and did not inherit the fix.
  const [, bump] = useReducer((n: number) => n + 1, 0);
  const pendingStore = bound?.pending;
  useEffect(() => pendingStore?.subscribe(bump), [pendingStore]);

  // Pending is keyed PER SUBJECT, not per surface and not per subject-SET. A subject that leaves the
  // set — the selection changed, the row scrolled out — must stop contributing to what this control
  // shows without completing or failing its entry: the command is still in flight for that row, and
  // the row is still the thing it will be confirmed against. Keying by the set would lose the entry
  // the moment the set moved, which is precisely when it matters.
  const keys = binding?.keys ?? [];
  const pendingKey = (subject: string): string =>
    toggleKey(bound?.surfaceKey ?? '', action.id, subject);
  const anyPending =
    bound !== undefined &&
    binding !== undefined &&
    keys.some((subject) =>
      bound.pending.isPending(
        pendingKey(subject),
        binding.state === 'mixed' ? undefined : binding.state
      )
    );

  // `'mixed'` is not a state a toggle can SHOW — §2 is determinate-only, so the control renders
  // unchecked-and-unavailable rather than inventing a third glyph. It is still distinct from unknown
  // in what it means, which is why the observer keeps them apart even though the surface does not.
  const shown = binding === undefined || binding.state === 'mixed' ? undefined : binding.state;

  // A bound toggle needs somewhere to send its set. Without a tracker or a resolvable command it can
  // still OBSERVE — its state is true information — but it cannot act, and rendering it enabled would
  // make it a control that answers a click by doing nothing. Folding this into `enabled` also makes
  // every refusal inside `submit` unreachable from a click, which is what lets `afterInvoke` fire
  // unconditionally without dismissing a menu over a control that did nothing.
  // Redraw when a reply lands: the resolved list lives in the loader, and this control reads it on
  // render, so something has to bring it back.
  const [, refreshOptions] = useReducer((n: number) => n + 1, 0);

  // What this dropdown should show right now. A lookup, not a subscription: `currentOptions` reports
  // the retained answer for the CURRENT question, so a control the server disabled comes back to life
  // the moment the selection, the action or the metadata moves.
  // Resolved from CONTEXT, not from a prop. There are eleven `ActionControl` render sites and four
  // review rounds each found another that had not been passed one — an optional prop across eleven
  // sites is a shape that guarantees the next miss, which is #143's lesson. A surface declares its
  // container once at its root; every control inside it, including ones added later, can ask.
  const options = useDropdownDeps(action);
  // The framework's own values, when this is one of its actions (#119) — resolved locally, so it
  // precedes both the declared enum and §7's round trip and brings none of the latter's semantics.
  const local = useLocalOptions(action);
  const dropdown =
    local ??
    (options === undefined
      ? { values: plainOptions(action.choiceValues ?? []), busy: false, truncated: false }
      : currentOptions(action, options));

  const commandTarget = commandTargetOf(action);
  const actionable =
    binding === undefined ||
    (bound?.tracker() != null &&
      commandTarget !== undefined &&
      bound.command(commandTarget.command) !== undefined);

  const submit = (): void => {
    // Unconditional, and before the guards: `afterInvoke` is the surface's housekeeping for "the
    // user activated this", not for "the command went out". A transient menu must close on the
    // click either way, or a refused submit leaves it open over a control that did nothing.
    afterInvoke?.();
    const target = commandTarget;
    const tracker = bound?.tracker();
    if (!bound || !binding || !target || !tracker || shown === undefined || anyPending) {
      return;
    }
    const command = bound.command(target.command);
    if (!command) {
      return;
    }
    // ONE command for the whole subject set — the author binds it (`selection.keys` with
    // `bulk: "array"`, or a single key), reusing the invocation machinery rather than inventing a
    // per-subject fan-out. N pending entries, though, all handed to the submitter together: each
    // row's confirmation clears its own, and a rejection clears every one of them. Beginning the
    // extras HERE, outside the submitter, left them pending forever when the command failed.
    submitToggle(target, command, ctx, {
      tracker,
      pending: bound.pending,
      keys: keys.map(pendingKey),
      request: { current: shown, next: !shown },
      onFailure: bound.onFailure,
    });
  };

  return (
    <LabeledAction
      {...(name === undefined ? {} : { name })}
      {...(size === undefined ? {} : { size })}
      {...(data === undefined ? {} : { data })}
      labelStyle={labelStyle}
      action={presentAction(action, {
        enabled:
          enabled &&
          actionable &&
          !anyPending &&
          (binding === undefined || shown !== undefined) &&
          // §7's latch: an error, a timeout or an empty option list disables the control until the
          // selection, the action or the metadata changes. `currentOptions` answers for the CURRENT
          // question, so the control comes back by itself rather than waiting to be invalidated.
          dropdown.disabledReason === undefined,
        options: {
          ...dropdown,
          ...(options === undefined
            ? {}
            : {
                onOpen: () => {
                  // TWO redraws, and both are load-bearing. The reply has to redraw this control —
                  // `currentOptions` is a lookup taken during render, so without it the request
                  // lands, the loader retains it, and the list goes on showing the declared values.
                  // And firing the request has to redraw it too, or §7's busy state never appears
                  // and the user sees the declared enum until the answer replaces it — which is
                  // precisely the "list that changes under the cursor" §7 refuses.
                  const pending = requestOptions(action, options);
                  refreshOptions();
                  void pending?.then(refreshOptions);
                },
                onClose: () => {
                  cancelOptions(action, options);
                },
              }),
        },
        ...(settings === undefined ? {} : { settings }),
        ...(binding === undefined ? {} : { toggle: { state: shown, pending: anyPending } }),
        onInvoke:
          binding === undefined
            ? () => {
                onInvoke();
                afterInvoke?.();
              }
            : submit,
        ...(onSelect === undefined
          ? {}
          : {
              onSelect: (value: string) => {
                onSelect(value);
                afterInvoke?.();
              },
            }),
      })}
    />
  );
}
