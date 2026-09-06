/**
 * A panel's stable link identity (ADR-0031).
 *
 * The rest of the shell identifies a panel by `(window key, panelId)`, which is the right identity
 * for state the panel OWNS — its view state, its settings — because that state lives and dies with
 * the panel's position. A link is not that: it is stored on the panel that RECEIVES and it NAMES the
 * panel it receives from, so the reference has to outlive both endpoints' positions. Under
 * `(window key, panelId)` a cross-window move leaves every edge naming the panel's old home; the
 * edges then dangle, pruning deletes relations the user never touched, and reopening that panel id
 * in the old window re-binds the survivors to a panel nobody linked.
 *
 * So a panel carries an instance id: minted **if absent** whenever the panel becomes live, and
 * carried through reload, restore and a move. "If absent" rather than "on open" is load-bearing —
 * `reloadPanel` is `closePanel` + `openWith` on the same id, and a mint-on-open would hand the panel
 * a new identity on every O8 reload badge, silently orphaning everything that follows it.
 */

/**
 * The builtin notifications panel's id. Defined HERE, and imported by the shell, so the exclusion
 * below and the shell's own branch for this panel cannot drift apart: two copies of the literal
 * would keep agreeing with each other — and with the tests that assert against the same string —
 * while a rename quietly gave the real notifications panel an identity.
 */
export const NOTIFICATIONS_PANEL_ID = 'panel.sc-notifications';

/** Panel ids that never participate in linking, so they are never given an identity. */
const UNLINKABLE_PANEL_IDS: ReadonlySet<string> = new Set([NOTIFICATIONS_PANEL_ID]);

/**
 * Mint a fresh instance id.
 *
 * Same shape and the same non-secure-context fallback as the saved-window key: a second id scheme
 * would be a second thing to get wrong in a browser that does not expose `randomUUID`.
 */
export function mintInstanceId(): string {
  return typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? `i-${crypto.randomUUID()}`
    : `i-${String(Math.floor(Math.random() * 1_000_000_000))}`;
}

/**
 * Whether this panel takes part in linking at all. The builtin notifications panel does not: it has
 * no `linking` metadata to emit or consume with, and — like its exclusion from panel settings — it
 * should not accrue framework state it can never use.
 */
export function isLinkablePanel(panelId: string): boolean {
  return !UNLINKABLE_PANEL_IDS.has(panelId);
}

/**
 * Give `panelId` an instance id if it does not already have one, mutating `framework` in place (the
 * shell shares one map instance with serialize/restore and link membership — never reassign it).
 *
 * Returns true when it minted, so callers can tell whether anything needs persisting. Restore needs
 * that: it runs under a guard that makes `scheduleSave` a no-op, so a restore that minted has to
 * flush a save once the guard clears or the fresh ids live only in memory and the next reload mints
 * different ones.
 */
export function ensureInstanceId(
  framework: Map<string, { instanceId?: string }>,
  panelId: string
): boolean {
  if (!isLinkablePanel(panelId)) {
    return false;
  }
  const entry = framework.get(panelId);
  if (entry?.instanceId !== undefined) {
    return false;
  }
  framework.set(panelId, { ...entry, instanceId: mintInstanceId() });
  return true;
}

/**
 * Mint for every live panel that lacks an id, returning true when any were minted.
 *
 * Restore is the one path that cannot be driven off the framework entries: it rebuilds panels from a
 * dock layout, and in every document written before ADR-0031 a panel with neither a channel nor
 * settings has no entry AT ALL — which is most panels. Enumerating entries would mint nothing, and
 * the invariant the linking model rests on (every live panel has an identity) would be empty on the
 * first restore of an existing workspace.
 */
export function ensureInstanceIds(
  framework: Map<string, { instanceId?: string }>,
  livePanelIds: readonly string[]
): boolean {
  let minted = false;
  for (const panelId of livePanelIds) {
    if (ensureInstanceId(framework, panelId)) {
      minted = true;
    }
  }
  return minted;
}
