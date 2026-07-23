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

export function createLinkMembership(
  connection: ConnectionClient,
  /** The `panelId → channel` map; mutated in place (shared with the shell's serialize/restore). */
  framework: Map<string, string>
): HostLinkMembership {
  const subscribers = new Set<(panelId: string, channel: string) => void>();
  const notify = (panelId: string, channel: string): void => {
    for (const cb of subscribers) {
      cb(panelId, channel);
    }
  };
  return {
    channels: DEFAULT_CHANNELS,
    get: (panelId) => framework.get(panelId) ?? CHANNEL_NONE,
    set: (panelId, channel) => {
      if (channel === CHANNEL_NONE) {
        framework.delete(panelId);
        connection.linkBus.leave(panelId);
      } else {
        framework.set(panelId, channel);
        connection.linkBus.join(panelId, channel);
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
      framework.set(panelId, channel);
      connection.linkBus.join(panelId, channel);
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
          framework.delete(panelId);
          notify(panelId, CHANNEL_NONE);
        }
      }
    },
  };
}
