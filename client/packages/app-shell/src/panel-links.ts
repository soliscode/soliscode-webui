/**
 * Direct panel-to-panel links (ADR-0031): the edge store that replaces colour-channel membership.
 *
 * Every panel implicitly owns a channel named after its instance id, broadcasts its user selections
 * on that channel and on nothing else, and *links* by joining the channels of the panels it wants to
 * follow. So an edge is a subscription, stored on the **sink** and naming the **source** — which is
 * why it is an instance id rather than a panel id: the reference has to survive the source moving
 * between windows, and panel ids repeat across windows.
 *
 * Three things fall out of that shape, and each is the reason for a piece of this file:
 *
 * - **A panel never broadcasts into a channel it listens to**, so a mutual pair cannot ping-pong. The
 *   loop safety that channels needed suppression for is structural here.
 * - **Only the owning window may write a panel's framework state.** The saver takes every other
 *   window's map straight from that window's published fragment, so a local edit to a peer's entry is
 *   silently overwritten by its next publish. Cutting an edge that lives elsewhere is therefore a
 *   *request*, never a write — see {@link LinkCut}.
 * - **An edge whose source is not open is inert, not an error.** That is the normal state mid-restore
 *   and after a window closes, so nothing here treats it as a failure.
 */
import type { ConnectionClient } from '@soliscode/connection';

import type { PanelFramework } from './workspace-document.js';

/** The prefix that turns a panel instance id into its own channel name. */
export const PANEL_CHANNEL_PREFIX = 'panel:';

/**
 * The channel a panel instance broadcasts on — and that its followers join.
 *
 * The name carries no window, deliberately: a panel keeps its instance id across a cross-window move
 * and across a reload, so its channel name is stable through both. A `(windowId, panelId)` name would
 * have to be rewritten in every follower on every move.
 */
export function channelForInstance(instanceId: string): string {
  return `${PANEL_CHANNEL_PREFIX}${instanceId}`;
}

/**
 * A re-link broadcast to every window: whoever still holds a cut naming this instance drops it.
 *
 * The cut is CLUSTER state, so its discharge has to be too. Deleting it only in the window that
 * re-linked leaves the predicate alive everywhere else — and the saver is usually somewhere else, so
 * a re-link made in one window and then closed inside the TTL is deleted again by the saver's replay
 * over its retained fragment. That is the failure this ADR names in advance; a window-local delete
 * moves it one window over rather than fixing it, and (in the other direction) suppresses the replay
 * for retained followers the user never re-linked.
 */
export interface LinkRelink {
  instanceId: string;
  /** When, so a discharge cannot answer a cut that was issued after it. */
  at: number;
}

/** Parse a cross-window payload as a {@link LinkRelink}, or null for anything else. */
export function parseLinkRelink(payload: unknown, scope: string): LinkRelink | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as {
    swpLink?: unknown;
    scope?: unknown;
    instanceId?: unknown;
    at?: unknown;
  };
  if (record.swpLink !== 'relink' || record.scope !== scope) {
    return null;
  }
  const at = record.at;
  return typeof record.instanceId === 'string' &&
    record.instanceId !== '' &&
    typeof at === 'number' &&
    Number.isFinite(at)
    ? // Clamped like the cut's, and for the same reason: a future-dated discharge would answer every
      // cut for that instance forever.
      { instanceId: record.instanceId, at: Math.min(at, Date.now()) }
    : null;
}

/** A cut broadcast to every window: drop every edge naming this instance (ADR-0031). */
export interface LinkCut {
  /** The instance whose edges are being severed — in both directions. */
  instanceId: string;
  /** Who asked, for the audit trail: the applying window records the event, attributed to them. */
  by: string;
  /** When, so a peer can tell a re-link from a fragment that predates the cut. */
  at: number;
}

/**
 * Parse a cross-window payload as a {@link LinkCut}, or null for anything else.
 *
 * Structural and scope-checked, like the registry's own parser: this message DELETES user links, so
 * a malformed or foreign-scope one must be inert rather than partially applied. Same-origin windows
 * of a different app/workspace share the broadcast bus and must ignore each other.
 */
export function parseLinkCut(payload: unknown, scope: string): LinkCut | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as { swpLink?: unknown; scope?: unknown; cut?: unknown };
  if (record.swpLink !== 'cut' || record.scope !== scope) {
    return null;
  }
  const cut = record.cut as Partial<LinkCut> | null;
  if (
    typeof cut !== 'object' ||
    cut === null ||
    typeof cut.instanceId !== 'string' ||
    cut.instanceId === '' ||
    typeof cut.by !== 'string' ||
    typeof cut.at !== 'number' ||
    !Number.isFinite(cut.at)
  ) {
    return null;
  }
  // `at` is clamped to receipt: a future-dated stamp would make `now - at > TTL` never true, and a
  // predicate that cannot expire is exactly what the TTL exists to prevent. Clamped HERE, in the pure
  // parser every caller goes through, rather than at one call site where it can be deleted for free.
  return { instanceId: cut.instanceId, by: cut.by, at: Math.min(cut.at, Date.now()) };
}

/** How long a cut is honoured before it expires (ms). See {@link PanelLinks.applyCut}. */
export const LINK_CUT_TTL_MS = 30_000;

export interface PanelLinks {
  /** The channel this panel broadcasts on, or undefined before it has an identity. */
  ownChannel(panelId: string): string | undefined;
  /** The instance ids this panel receives from, in the order they were added. */
  sources(panelId: string): readonly string[];
  /** Follow `sourceInstanceId`. Idempotent, and refuses to make a panel follow itself. */
  link(panelId: string, sourceInstanceId: string): void;
  /**
   * Cut every edge touching this panel — the sources it follows AND the edges other panels hold onto
   * it. Returns the cut to broadcast, or undefined when the panel has no identity to cut.
   */
  unlinkAll(panelId: string): LinkCut | undefined;
  /** Apply a peer's cut to this window's own panels. Idempotent; ignores an expired one. */
  applyCut(cut: LinkCut, now?: number): void;
  /**
   * Establish `sources` for a panel WITHOUT auditing — a restored move capture, or a first-run
   * default. Neither is a user action, so neither records `panel.link`; both must still write, join
   * and NOTIFY, or the chrome shows a panel following nothing while it demonstrably follows.
   */
  seed(panelId: string, sources: readonly string[]): void;
  /**
   * Drop the bus memberships of panels that have closed.
   *
   * It does NOT prune edges whose source has gone: a live window cannot tell "that instance is gone
   * for good" from "its window is merely closed", and the second is a relation the user expects back
   * when they reopen the window. Pruning is the saver's, at merge time, against the union it is
   * already assembling.
   */
  reconcile(livePanelIds: ReadonlySet<string>): void;
  /** Observe edge changes for a panel (the chrome redraws; the shell persists). */
  subscribe(cb: (panelId: string) => void): () => void;
}

/**
 * Build the edge store over the connection's link bus and the window's framework map.
 *
 * `framework` is mutated **in place** — the shell shares one map instance with serialize/restore and
 * with panel settings, so this never reassigns it, and every write is field-level.
 */
export function createPanelLinks(
  connection: ConnectionClient,
  framework: Map<string, PanelFramework>
): PanelLinks {
  const subscribers = new Set<(panelId: string) => void>();
  const notify = (panelId: string): void => {
    for (const cb of subscribers) {
      cb(panelId);
    }
  };

  const instanceOf = (panelId: string): string | undefined => framework.get(panelId)?.instanceId;

  const setSources = (panelId: string, sources: readonly string[]): void => {
    const entry = framework.get(panelId);
    const next: PanelFramework = { ...entry };
    if (sources.length > 0) {
      next.linkSources = [...sources];
    } else {
      // An empty array is not the same as no array in a document diff, and `asPanelFramework`
      // normalizes one away — drop it here too so the two agree.
      delete next.linkSources;
    }
    framework.set(panelId, next);
  };

  /** Which local panels currently follow `instanceId`. */
  const followersOf = (instanceId: string): string[] =>
    [...framework]
      .filter(([, entry]) => entry.linkSources?.includes(instanceId) === true)
      .map(([panelId]) => panelId);

  return {
    ownChannel: (panelId) => {
      const instanceId = instanceOf(panelId);
      return instanceId === undefined ? undefined : channelForInstance(instanceId);
    },
    sources: (panelId) => framework.get(panelId)?.linkSources ?? [],
    link: (panelId, sourceInstanceId) => {
      const own = instanceOf(panelId);
      if (own === sourceInstanceId) {
        return; // a panel following itself would receive nothing (origin exclusion) and read as broken
      }
      const current = framework.get(panelId)?.linkSources ?? [];
      if (current.includes(sourceInstanceId)) {
        return;
      }
      setSources(panelId, [...current, sourceInstanceId]);
      connection.linkBus.join(panelId, channelForInstance(sourceInstanceId));
      connection.recordAction('panel.link', {
        panelId,
        detail: { source: sourceInstanceId },
      });
      notify(panelId);
    },
    unlinkAll: (panelId) => {
      // The panel's OWN sources go first and unconditionally — before the identity check, because an
      // entry can hold sources without an id (a duplicate id dropped at parse, a link written onto a
      // panel mid-open). Returning early there would leave the user pressing Unlink on a panel that
      // goes on following everything, with no signal at all.
      const existingSources = framework.get(panelId)?.linkSources ?? [];
      if (existingSources.length > 0) {
        for (const source of existingSources) {
          connection.linkBus.leave(panelId, channelForInstance(source));
          // Audited HERE, per edge, because this window is the one APPLYING them — the same rule the
          // follower half follows. Without it the only `panel.unlink` events production ever emits
          // are for INBOUND edges, so unlinking a panel that follows three sources left a trail
          // saying nothing happened.
          connection.recordAction('panel.unlink', {
            panelId,
            detail: { source, by: connection.windowId() },
          });
        }
        setSources(panelId, []);
        notify(panelId);
      }
      const instanceId = instanceOf(panelId);
      if (instanceId === undefined) {
        return undefined; // nothing others could be following, so nothing to broadcast
      }
      const cut: LinkCut = { instanceId, by: connection.windowId(), at: Date.now() };
      // Followers in THIS window are cut here rather than waiting for our own broadcast to come back:
      // `broadcastToWindows` excludes the sender, so the common intra-window case would otherwise be
      // the one case a cross-window mechanism does not cover.
      applyCutLocally(cut);
      return cut;
    },
    applyCut: (cut, now = Date.now()) => {
      if (now - cut.at > LINK_CUT_TTL_MS) {
        // A cut outlives its usefulness: the window that issued it may be gone, and a predicate with
        // no expiry lives forever in every peer and can undo a re-link made long afterwards. The TTL
        // is generous against the save debounce that makes the cut durable, and short enough that a
        // stale one cannot survive a working session.
        return;
      }
      applyCutLocally(cut);
    },
    seed: (panelId, sources) => {
      if (sources.length === 0) {
        return;
      }
      setSources(panelId, sources);
      for (const source of sources) {
        connection.linkBus.join(panelId, channelForInstance(source));
      }
      notify(panelId);
    },
    reconcile: (livePanelIds) => {
      for (const panelId of [...framework.keys()]) {
        if (livePanelIds.has(panelId)) {
          continue;
        }
        // The panel closed. Three things go, and each has bitten this codebase separately:
        //  - its bus memberships, keyed by (windowId, panelId), or a stale member fans context at a
        //    panel that no longer exists;
        //  - its framework ENTRY, identity and panel-scope overrides included — ADR-0028 adopted
        //    that pruning rather than letting a closed panel's state outlive it, and the shell
        //    relies on the deletion to clear the settings service alongside it;
        //  - and therefore its identity, which is what makes reopening a closed panel a NEW panel
        //    with no inherited followers rather than a resurrection of the old one.
        connection.linkBus.leave(panelId);
        framework.delete(panelId);
        notify(panelId);
      }
    },
    subscribe: (cb) => {
      subscribers.add(cb);
      return () => subscribers.delete(cb);
    },
  };

  function applyCutLocally(cut: LinkCut): void {
    for (const panelId of followersOf(cut.instanceId)) {
      const current = framework.get(panelId)?.linkSources ?? [];
      setSources(
        panelId,
        current.filter((id) => id !== cut.instanceId)
      );
      connection.linkBus.leave(panelId, channelForInstance(cut.instanceId));
      // Audited by whoever APPLIES the edge, attributed to the initiator: the initiator cannot
      // enumerate edges held by windows it cannot see, so auditing there would silently omit exactly
      // the cuts nobody else is watching. Every edge is held by exactly one window, so this is
      // exactly-once.
      connection.recordAction('panel.unlink', {
        panelId,
        detail: { source: cut.instanceId, by: cut.by },
      });
      notify(panelId);
    }
  }
}

/**
 * Coalesce link reconciles onto a microtask (issue #58 item 1). A within-window dockview
 * reposition SHOULD emit a move, but — depending on the dockview version — could emit a synchronous
 * remove→add pair; each fires a layout change, and the transient remove (panel momentarily absent from the
 * live set) would make an *immediate* reconcile leave the bus + forget the panel's edges before the re-add. By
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
