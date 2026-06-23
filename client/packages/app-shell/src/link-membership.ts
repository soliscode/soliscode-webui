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

/** A {@link LinkMembership} plus the host-only `reconcile` for closed panels. */
export interface HostLinkMembership extends LinkMembership {
  /** Leave + forget the channel of any panel not in `livePanelIds` (e.g. closed/torn-off). */
  reconcile(livePanelIds: Set<string>): void;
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
