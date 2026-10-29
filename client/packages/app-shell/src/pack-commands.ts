/**
 * A pack panel's `ctx.commands` (ADR-0048 D2/D3, #299): the intents its view type declared, sent as the
 * application mapped them for this view. The pack sees intents and outcomes only, never the command.
 *
 * Three fences, each checked on EVERY call (`available` and `send`):
 * - the ACTIVE latch, turned off by the pack view before it calls the pack's `dispose`, so a pack that
 *   keeps `ctx.commands` after unmount, or sends from inside `dispose`, sends nothing;
 * - the MOUNT KEY: the view's interpreted definition and each command its mapping names, as of mount,
 *   compared with the live model. A badged panel keeps running on its old definition (app-shell's
 *   reload badge), so without this it could send through a mapping the application changed. INVARIANT:
 *   the key changes only on a change that also badges the panel (a view change reloads a pack view; a
 *   mapped command's change is breaking, `model-diff.ts`), so a stale send always has a badge to reload
 *   from. The bound table is deliberately NOT in it: an added column badges nothing (review round 5);
 * - the PENDING-RELOAD set the badge shows from, which covers what the key does not (a column retype is
 *   breaking, so it is pending in the same synchronous turn that swaps the model).
 *
 * Steps up to the submit run synchronously, so no model swap can fall between a fence and the send. Where
 * the browser reports it (`navigator.userActivation`), a send outside a user's transient activation is
 * refused too: the contract says a pack sends only in response to the user.
 *
 * The server's per-command role and param checks apply to every send, as for a form; these fences are
 * the client's API discipline (a pack is code in the page), not the security boundary.
 */
import type { ClientNotification, CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/data';
import {
  intentParamsProblem,
  type CommandOutcome,
  type IntentValue,
  type IntentDeclaration,
  type PanelCommands,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';

import { panelViews, type AppModel, type ViewModel } from './interpreter.js';
import { submitCommand } from './submit-invoke.js';

export const CLOSED_TEXT = 'This panel is closed.';
export const STALE_TEXT = "This panel's definition changed. Reload the panel.";
export const GESTURE_TEXT = 'Commands are sent only in response to the user.';

export interface PackCommandServices {
  /** A command definition from the LIVE catalog. */
  getCommand(id: string): CommandDefinition | undefined;
  getTracker(): Pick<CommandTracker, 'submit'> | null;
  raiseNotification(notification: ClientNotification): void;
  /** The view's mount key against the LIVE model, or undefined when the view is gone from it. */
  liveMountKey(): string | undefined;
  /** Whether the shell has badged this view's panel for reload. */
  pendingReload(): boolean;
}

export interface MountedCommands {
  readonly commands: PanelCommands;
  /** The latch: after this, `available` is false and `send` is `not-sent` for good. */
  close(): void;
}

/**
 * The commands for one mount of one pack view. `mountKey` is the view's key as of this mount
 * ({@link mountKeyOf} on the model the view was mounted from).
 */
export function mountCommands(
  viewType: ViewTypeDeclaration,
  view: ViewModel,
  mountKey: string,
  services: PackCommandServices
): MountedCommands {
  let active = true;
  const declared = new Map<string, IntentDeclaration>(viewType.commands.map((i) => [i.id, i]));
  const mappings = view.commands ?? {};
  const stale = (): boolean => services.pendingReload() || services.liveMountKey() !== mountKey;
  // Mapped at mount: a declared intent, an entry for it, and a command the catalog knew then. Fixed for
  // the mount; the fences above can only take it away.
  const mapped = new Set(
    [...declared.keys()].filter(
      (id) =>
        Object.hasOwn(mappings, id) &&
        services.getCommand(mappings[id]?.command ?? '') !== undefined
    )
  );

  const send = (
    intent: string,
    params: Readonly<Record<string, unknown>>
  ): Promise<CommandOutcome> => {
    let outcome: CommandOutcome | Promise<CommandOutcome>;
    try {
      outcome = attempt(intent, params);
    } catch (error) {
      // A throwing getter or Proxy trap on the pack's params: still exactly one outcome, never a throw
      // (the contract: the promise never rejects). Nothing was sent: the submit is the last step.
      outcome = {
        status: 'not-sent',
        message: error instanceof Error ? error.message : 'the params could not be read',
      };
    }
    if (outcome instanceof Promise) {
      return outcome.then((settled) => report(intent, settled));
    }
    return Promise.resolve(report(intent, outcome));
  };

  const attempt = (
    intent: string,
    params: Readonly<Record<string, unknown>>
  ): CommandOutcome | Promise<CommandOutcome> => {
    if (!active) {
      return { status: 'not-sent', message: CLOSED_TEXT };
    }
    if (stale()) {
      return { status: 'not-sent', message: STALE_TEXT };
    }
    if (!userActive()) {
      return { status: 'not-sent', message: GESTURE_TEXT };
    }
    const declaration = declared.get(intent);
    const mapping = Object.hasOwn(mappings, intent) ? mappings[intent] : undefined;
    if (declaration === undefined || mapping === undefined || !mapped.has(intent)) {
      return { status: 'not-sent', message: `'${intent}' is not available` };
    }
    // COPIED first, own enumerable keys only, each read exactly once; then the copy is checked and the
    // copy is bound (round 6, N3): a getter cannot pass the check with one value and bind another.
    const raw: unknown = params;
    if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
      return { status: 'not-sent', message: 'params must be an object' };
    }
    const copy: Record<string, IntentValue> = Object.create(null) as Record<string, IntentValue>;
    for (const k of Object.keys(raw)) {
      copy[k] = (raw as Record<string, IntentValue>)[k] as IntentValue;
    }
    const problem = intentParamsProblem(declaration.params, copy);
    if (problem !== undefined) {
      return { status: 'not-sent', message: problem };
    }
    const command = services.getCommand(mapping.command);
    const tracker = services.getTracker();
    if (command === undefined || tracker === null) {
      return { status: 'not-sent', message: 'Not connected.' };
    }
    const intentValues: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
    for (const p of declaration.params) {
      intentValues[p.id] = copy[p.id];
    }
    // No prototype (Codex review of !490): the builder reads `values[param.id]`, so an omitted optional
    // param named like an Object member (`toString`) would read the inherited function and fail.
    const values: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
    for (const [param, expr] of Object.entries(mapping.bind)) {
      let value: unknown;
      try {
        value = expr.eval({ intent: intentValues });
      } catch {
        return { status: 'not-sent', message: `'${param}' could not be bound` };
      }
      if (value === undefined) {
        return { status: 'not-sent', message: `'${param}' could not be bound` };
      }
      values[param] = value;
    }
    const started = submitCommand(command, values, tracker);
    if (!started.sent) {
      return { status: 'not-sent', message: started.message };
    }
    return started.settled.then(
      (terminal): CommandOutcome =>
        terminal.kind === 'done'
          ? { status: 'done' }
          : { status: terminal.kind, message: terminal.message }
    );
  };

  // Every outcome but `done` is ALSO the shell's notification: a pack cannot swallow a refused order.
  const report = (intent: string, outcome: CommandOutcome): CommandOutcome => {
    if (outcome.status !== 'done') {
      const title = declared.get(intent)?.title ?? intent;
      services.raiseNotification({
        severity: 'warning',
        title: `${title}: not applied`,
        body: outcome.message,
      });
    }
    return outcome;
  };

  return {
    commands: {
      available: (intent) => active && mapped.has(intent) && !stale(),
      send,
    },
    close: () => {
      active = false;
    },
  };
}

/** The browser's transient user activation, where it reports one; true where it does not. */
function userActive(): boolean {
  const activation = (
    globalThis.navigator as { userActivation?: { isActive: boolean } } | undefined
  )?.userActivation;
  return activation === undefined || activation.isActive;
}

/**
 * A view's mount key (ADR-0048 D2): its interpreted definition except the title, and each command its
 * mapping names, as one string. Exactly the changes that badge a pack view (see the module comment).
 */
export function mountKeyOf(
  view: ViewModel,
  model: { readonly commands: ReadonlyMap<string, CommandDefinition> }
): string {
  const commands = Object.values(view.commands ?? {}).map((m) => [
    m.command,
    model.commands.get(m.command) ?? null,
  ]);
  return JSON.stringify({ view: { ...view, title: undefined }, commands });
}

/** The live view a `<panelId>/<viewId>` key names, matched exactly against every panel's leaves. */
function liveViewOf(
  model: Pick<AppModel, 'panels'>,
  viewKey: string
): { readonly panelId: string; readonly view: ViewModel } | undefined {
  for (const panel of model.panels.values()) {
    for (const view of panelViews(panel)) {
      if (`${panel.id}/${view.id}` === viewKey) {
        return { panelId: panel.id, view };
      }
    }
  }
  return undefined;
}

/**
 * The live half of the mount-key fence (ADR-0048 D2): the key of the view `viewKey` names in the LIVE
 * model, or undefined when no live panel has it. The shell passes `modelRef.current` on every call.
 */
export function liveMountKey(model: AppModel, viewKey: string): string | undefined {
  const found = liveViewOf(model, viewKey);
  return found === undefined ? undefined : mountKeyOf(found.view, model);
}

/**
 * The pending-reload fence (ADR-0048 D2): whether the panel holding `viewKey` is in the set the reload
 * badge shows from. A view gone from the live model counts as pending (its key is undefined anyway).
 */
export function pendingReloadOf(
  model: Pick<AppModel, 'panels'>,
  pending: ReadonlySet<string>,
  viewKey: string
): boolean {
  const found = liveViewOf(model, viewKey);
  return found === undefined || pending.has(found.panelId);
}
