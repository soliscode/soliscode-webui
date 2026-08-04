/**
 * Window identity + saver authority via Web Locks (layout-manager.md §Multi-window v2; #34).
 * Names are scoped `swp:<appId>:<workspaceId>:…` — Web Locks are origin-wide, and same-origin
 * apps/workspaces must not contend. Environments without `navigator.locks` (unit tests; solo
 * rungs below the browser floor) degrade to immediate grants — a single window needs no mutual
 * exclusion, and every multi-window path in production has locks (they are what the ADR-0005
 * fallback already requires).
 */

/** The identity claim's outcome: whether THIS window embodies the saved key, and its epoch. */
export interface WindowClaim {
  granted: boolean;
  /** The lock-minted incarnation counter (fences registry fragments); 0 when not granted. */
  epoch: number;
  /** Release the claim (page teardown; the browser also releases on window death). */
  release(): void;
}

interface LockManagerLike {
  request(
    name: string,
    options: { mode: 'exclusive'; ifAvailable?: boolean },
    callback: (lock: unknown) => Promise<void> | void
  ): Promise<unknown>;
}

/** Injectable surface for tests; production uses the real primitives. */
export interface WindowLockOptions {
  locks?: LockManagerLike;
  storage?: Pick<Storage, 'getItem' | 'setItem'>;
}

function realLocks(): LockManagerLike | undefined {
  return typeof navigator === 'undefined'
    ? undefined
    : (navigator as { locks?: LockManagerLike }).locks;
}

function realStorage(): Pick<Storage, 'getItem' | 'setItem'> | undefined {
  try {
    return typeof localStorage === 'undefined' ? undefined : localStorage;
  } catch {
    return undefined; // privacy modes can throw on access
  }
}

/** Scoped lock/storage name parts (Codex design gate: scope the epoch key like the locks). */
function scopePrefix(appId: string, workspaceId: string): string {
  return `swp:${appId}:${workspaceId}`;
}

/**
 * Mint the persisted per-key incarnation epoch — call ONLY while holding the identity lock
 * (single writer ⇒ monotonic). Storage-less environments return 0 — "no valid epoch": a fake
 * constant would let a DELAYED fragment from a dead incarnation outrank the live one (same
 * epoch, higher seq), so multi-window persistence is DISABLED instead (fragment publishing
 * guards on epoch 0; the window still works, solo — Codex !284).
 */
function mintEpoch(
  storage: Pick<Storage, 'getItem' | 'setItem'> | undefined,
  appId: string,
  workspaceId: string,
  key: string
): number {
  if (!storage) {
    return 0;
  }
  const storageKey = `${scopePrefix(appId, workspaceId)}:window-epoch:${key}`;
  try {
    const raw = storage.getItem(storageKey);
    const prior = raw === null ? 0 : Number.parseInt(raw, 10);
    const next = (Number.isFinite(prior) && prior >= 0 ? prior : 0) + 1;
    storage.setItem(storageKey, String(next));
    return next;
  } catch {
    return 0; // storage threw mid-mint — same rule: no valid epoch, no multi-window persistence
  }
}

/**
 * Claim the identity of saved window `key` (`ifAvailable` — never queues): granted ⇒ this window
 * IS that saved window (epoch minted under the lock); denied ⇒ another live window already
 * embodies it (the caller boots scratch). Lock-less environments always grant.
 */
export function claimWindowIdentity(
  appId: string,
  workspaceId: string,
  key: string,
  options: WindowLockOptions = {}
): Promise<WindowClaim> {
  const locks = options.locks ?? realLocks();
  const storage = options.storage ?? realStorage();
  if (!locks) {
    return Promise.resolve({
      granted: true,
      epoch: mintEpoch(storage, appId, workspaceId, key),
      release: () => undefined,
    });
  }
  return new Promise<WindowClaim>((resolve) => {
    void locks.request(
      `${scopePrefix(appId, workspaceId)}:window:${key}`,
      { mode: 'exclusive', ifAvailable: true },
      (lock) => {
        if (lock === null) {
          resolve({ granted: false, epoch: 0, release: () => undefined });
          return undefined; // denied — nothing held, callback returns immediately
        }
        // Granted: hold the lock until release() (or window death — the browser releases then).
        return new Promise<void>((releaseLock) => {
          resolve({
            granted: true,
            epoch: mintEpoch(storage, appId, workspaceId, key),
            release: releaseLock,
          });
        });
      }
    );
  });
}

/**
 * Queue for the SAVER lock; `onAccession` fires when (possibly much later) this window becomes
 * the only saver — succession is the browser granting the next queued request when the holder
 * dies (layout-manager.md: this is how secondaries outliving the main keep persisting). Returns
 * a cancel that releases/abandons the claim. Lock-less environments accede immediately.
 */
export function acquireSaverRole(
  appId: string,
  workspaceId: string,
  onAccession: () => void,
  options: WindowLockOptions = {}
): () => void {
  const locks = options.locks ?? realLocks();
  let cancelled = false;
  let releaseLock: (() => void) | undefined;
  if (!locks) {
    // Single-window environment: this window is trivially the saver.
    queueMicrotask(() => {
      if (!cancelled) {
        onAccession();
      }
    });
    return () => {
      cancelled = true;
    };
  }
  void locks.request(
    `${scopePrefix(appId, workspaceId)}:saver`,
    { mode: 'exclusive' },
    () =>
      new Promise<void>((resolve) => {
        if (cancelled) {
          resolve();
          return;
        }
        releaseLock = resolve;
        onAccession();
      })
  );
  return () => {
    cancelled = true;
    releaseLock?.();
    releaseLock = undefined;
  };
}
