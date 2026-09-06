/**
 * The host implementation of the layout package's {@link LinkMembership} (ADR-0016). It bridges the
 * panel-header link picker to the worker {@link LinkBus} and to the framework-owned panel state the
 * shell persists in the Workspace:
 *
 * - `set` joins/leaves the bus, mutates the framework map, audits the action, and notifies subscribers.
 * - `reconcile` drops the bus membership + framework state of panels that have closed.
 *
 * It mutates the passed `framework` map **in place** (never reassigns it), so the shell's
 * serialize/restore and this membership always share one stable map instance. Persistence is NOT a
 * concern here: the shell subscribes (in an effect) and schedules the workspace save on each change —
 * so this factory takes no render-phase callbacks, keeping it free of the refs lint heuristic.
 */
import type { ConnectionClient } from '@soliscode/connection';
import { CHANNEL_NONE, DEFAULT_CHANNELS, type LinkMembership } from '@soliscode/layout';

import type { PanelFramework } from './workspace-document.js';

/** A {@link LinkMembership} plus the host-only `reconcile` (closed panels) + `seed` (first-run defaults). */
export interface HostLinkMembership extends LinkMembership {
  /** Leave + forget the channel of any panel not in `livePanelIds` (e.g. closed/torn-off). */
  reconcile(livePanelIds: Set<string>): void;
  /**
   * Join a panel to a channel WITHOUT auditing — the first-run default seeding (#92) is not a user
   * action, so it must not record a `panel.link` audit event (like the first-run `panel.open`, which
   * also bypasses audit). Same bus/framework/notify as {@link LinkMembership.set}, minus `recordAction`.
   */
  seed(panelId: string, channel: string): void;
}

/**
 * Coalesce link-membership reconciles onto a microtask (issue #58 item 1). A within-window dockview
 * reposition SHOULD emit a move, but — depending on the dockview version — could emit a synchronous
 * remove→add pair; each fires a layout change, and the transient remove (panel momentarily absent from the
 * live set) would make an *immediate* reconcile leave + forget the panel's channel before the re-add. By
 * deferring to a microtask and coalescing, reconcile reads the live set only after the synchronous burst
 * settles — a moved panel is live again (kept), while a genuinely closed panel is still absent (forgotten,
 * one tick later). `schedule` is injectable so tests drive it deterministically (default `queueMicrotask`).
 */
export function coalesceReconcile(
  reconcile: () => void,
  schedule: (task: () => void) => void = queueMicrotask
): () => void {
  let scheduled = false;
  return () => {
    if (scheduled) {
      return;
    }
    scheduled = true;
    schedule(() => {
      scheduled = false;
      reconcile();
    });
  };
}

/** Set the channel, preserving any panel-scope settings already in the entry (ADR-0028). */
function setChannel(
  framework: Map<string, PanelFramework>,
  panelId: string,
  channel: string
): void {
  framework.set(panelId, { ...framework.get(panelId), linkChannel: channel });
}

/**
 * Clear the channel WITHOUT discarding the entry's settings. Deleting the entry here — as this did
 * before ADR-0028, when a channel was all an entry held — would silently drop a panel's settings the
 * moment a user unlinked it.
 */
function clearChannel(framework: Map<string, PanelFramework>, panelId: string): void {
  const entry = framework.get(panelId);
  if (entry === undefined) {
    return;
  }
  const rest: PanelFramework = { ...entry };
  delete rest.linkChannel;
  if (Object.keys(rest).length === 0) {
    framework.delete(panelId);
  } else {
    framework.set(panelId, rest);
  }
}

export function createLinkMembership(
  connection: ConnectionClient,
  /**
   * The `panelId → PanelFramework` map; mutated in place (shared with the shell's serialize/restore).
   *
   * Since ADR-0028 an entry holds panel-scope SETTINGS as well as the link channel, so every mutation
   * here is field-level: unlinking clears `linkChannel` and leaves `settings` alone. Deleting a whole
   * entry is reserved for {@link HostLinkMembership.reconcile} — a panel that has closed — because
   * that is the one case where all of its framework state is genuinely gone.
   */
  framework: Map<string, PanelFramework>
): HostLinkMembership {
  /**
   * Move a panel onto `channel`, leaving whatever colour it was on first.
   *
   * `LinkBus.join` used to do the leave implicitly, and stopped when membership became a set
   * (ADR-0031) — a panel may now be on several channels at once. For the palette that is not a
   * feature but a bug waiting: without the explicit leave a colour switch leaves the panel on BOTH
   * colours, receiving from each, which reads as the picker being ignored rather than as an error.
   *
   * One implementation for both writers. `seed` is the same transition as `set` minus the audit, and
   * its stale-entry case is unreachable today only because of another module's microtask scheduling
   * — the kind of reachability this codebase has decided not to rely on.
   */
  const switchChannel = (panelId: string, channel: string): void => {
    // No `previous !== CHANNEL_NONE` clause: no writer ever stores the sentinel in `linkChannel`
    // (`set` routes it to `clearChannel`, restore filters it out), so the check could not fail — and
    // a guard that cannot fail reads exactly like one that passes.
    const previous = framework.get(panelId)?.linkChannel;
    if (previous !== undefined && previous !== channel) {
      connection.linkBus.leave(panelId, previous);
    }
    setChannel(framework, panelId, channel);
    connection.linkBus.join(panelId, channel);
  };
  const subscribers = new Set<(panelId: string, channel: string) => void>();
  const notify = (panelId: string, channel: string): void => {
    for (const cb of subscribers) {
      cb(panelId, channel);
    }
  };
  return {
    channels: DEFAULT_CHANNELS,
    get: (panelId) => framework.get(panelId)?.linkChannel ?? CHANNEL_NONE,
    set: (panelId, channel) => {
      if (channel === CHANNEL_NONE) {
        clearChannel(framework, panelId);
        connection.linkBus.leave(panelId);
      } else {
        switchChannel(panelId, channel);
      }
      notify(panelId, channel);
      connection.recordAction(channel === CHANNEL_NONE ? 'panel.unlink' : 'panel.link', {
        panelId,
        detail: { channel },
      });
    },
    seed: (panelId, channel) => {
      // First-run default membership (#92): no audit (not a user action). CHANNEL_NONE is a no-op.
      if (channel === CHANNEL_NONE) {
        return;
      }
      switchChannel(panelId, channel);
      notify(panelId, channel);
    },
    subscribe: (cb) => {
      subscribers.add(cb);
      return () => subscribers.delete(cb);
    },
    reconcile: (livePanelIds) => {
      for (const panelId of [...framework.keys()]) {
        if (!livePanelIds.has(panelId)) {
          connection.linkBus.leave(panelId);
          // The whole entry, settings included: the panel is gone, and ADR-0028 adopts that pruning
          // rather than letting a closed panel's overrides outlive it.
          framework.delete(panelId);
          notify(panelId, CHANNEL_NONE);
        }
      }
    },
  };
}
