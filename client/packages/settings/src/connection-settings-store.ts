import type { ConnectionClient } from '@soliscode/connection';

import type { Scope, ScopedValue, SettingsStore, Unsubscribe } from './types.js';

/** The connection surface this store needs: WS_* resource CRUD + the live cross-window change feed (#99). */
type SettingsConnection = Pick<ConnectionClient, 'resources' | 'onResourceChange'>;

/**
 * A {@link SettingsStore} backed by the connection's owner-scoped WS_* resource CRUD (kind
 * {@code settings}) → the server {@code SettingsRepository} (issue #54; settings-framework.md
 * §Persistence). Lives in {@code @soliscode/settings} (which may import {@code @soliscode/connection}),
 * mirroring {@link createConnectionThemeStore}.
 *
 * <p><b>One document per scope PATH.</b> Rather than one WS_* resource per setting, all of a scope's
 * values persist as a single {@code {settingId: value}} JSON document, keyed by the scope path:
 * {@code global} for global scope, {@code app:<appId>} for app scope. So the whole cascade hydrates from
 * a handful of documents in one {@code list()} at login, and the server stays scope-agnostic (it stores
 * the document verbatim; the id scheme is owned here).
 *
 * <p><b>Global/app only.</b> {@code panel}- and {@code view}-scope values ride the Workspace document
 * (so they clone with cross-window moves / named workspaces, settings-framework.md), NOT this resource.
 * Saving such a scope here is REJECTED (throws) rather than silently dropped, so the caller's optimistic
 * write rolls back visibly instead of losing the change.
 *
 * <p><b>Debounced, coalesced, serialized.</b> Writes to one scope path are debounced (default 500 ms,
 * settings-framework.md) and coalesced: the whole current map is written as one document, so rapid edits
 * across settings in a scope collapse to a single round trip (a superset of per-(id,scope) debouncing;
 * multi-tab conflict is last-writer-wins on the whole document, matching the MVP T11 policy). Puts for a
 * scope path are serialized. On a rejected/failed write the desired map reverts to the last server-
 * confirmed document (no resurrection of a rolled-back value) and every pending waiter rejects, so
 * {@link SettingsService} rolls its optimistic values back consistently.
 */
export function createConnectionSettingsStore(
  connection: SettingsConnection,
  opts: ConnectionSettingsStoreOptions = {}
): SettingsStore {
  const client = connection.resources('settings');
  const debounceMs = opts.debounceMs ?? DEFAULT_DEBOUNCE_MS;
  const timer = opts.timer ?? REAL_TIMER;
  const docs = new Map<string, ScopeDoc>();

  function docFor(pathId: string): ScopeDoc {
    let doc = docs.get(pathId);
    if (doc === undefined) {
      doc = {
        desired: new Map(),
        confirmed: EMPTY_DOC,
        timer: undefined,
        flushing: false,
        waiters: [],
        dirty: new Set(),
      };
      docs.set(pathId, doc);
    }
    return doc;
  }

  /** Push a waiter for the next converged/failed flush of this scope path and (re)arm its debounce. */
  function arm(pathId: string): Promise<void> {
    const doc = docFor(pathId);
    return new Promise<void>((resolve, reject) => {
      doc.waiters.push({ resolve, reject });
      if (doc.timer !== undefined) {
        timer.clear(doc.timer);
      }
      doc.timer = timer.set(() => {
        doc.timer = undefined;
        void pump(pathId);
      }, debounceMs);
    });
  }

  /** Write the scope path's current map if it differs from the last confirmed document; recurse until
   *  converged (releasing waiters) or a write fails (reverting + rejecting). Serialized per scope path. */
  async function pump(pathId: string): Promise<void> {
    const doc = docFor(pathId);
    if (doc.flushing) {
      return; // a put is in flight; it re-pumps on completion, picking up any newer edits
    }
    const serialized = serialize(doc.desired);
    if (serialized === doc.confirmed) {
      releaseWaiters(doc); // nothing to write — everyone waiting is already satisfied
      return;
    }
    // Snapshot the exact per-id state THIS flush persists, so dirty ids clear generation-aware on success
    // (Codex): an id stays dirty if a same-id edit lands mid-flight and diverges from the flushed value.
    const flushedMap = new Map(doc.desired);
    doc.flushing = true;
    // Claim the waiters accumulated up to THIS flush as its generation. Settling them by generation (not
    // globally) is what lets an earlier coalesced write resolve on its own success even if a LATER write
    // fails — so SettingsService keeps the earlier value it confirmed rather than rolling past it.
    const batch = doc.waiters.splice(0);
    try {
      const stored = await client.save(pathId, '', serialized);
      doc.flushing = false;
      if (stored === undefined) {
        throw new Error(`settings save rejected by the server for "${pathId}" (resource limit)`);
      }
      doc.confirmed = serialized;
      // Clear the ids this flush durably persisted from `dirty` — but only where the current state still
      // matches the flushed state, so a same-id edit made while the put was in flight stays dirty (#99).
      for (const id of [...doc.dirty]) {
        const wasPresent = flushedMap.has(id);
        const nowPresent = doc.desired.has(id);
        if (
          wasPresent === nowPresent &&
          (!wasPresent || doc.desired.get(id) === flushedMap.get(id))
        ) {
          doc.dirty.delete(id);
        }
      }
      for (const waiter of batch) {
        waiter.resolve(); // this generation is durably persisted
      }
      await pump(pathId); // flush any newer edits (their own generation); else release converged waiters
    } catch (err) {
      doc.flushing = false;
      // Revert to the last confirmed document so a failed edit can't be resurrected by a later write, and
      // reject this generation AND any edits that arrived mid-flight (their edits are reverted too) so
      // SettingsService rolls each back to its baseline — no waiter is left unsettled. The reverted local
      // edits are no longer pending, so the dirty set clears with them.
      doc.desired = deserialize(doc.confirmed);
      doc.dirty.clear();
      const failed = [...batch, ...doc.waiters.splice(0)];
      for (const waiter of failed) {
        waiter.reject(err);
      }
    }
  }

  return {
    async load(): Promise<ScopedValue[]> {
      const entries = await client.list();
      const out: ScopedValue[] = [];
      for (const entry of entries) {
        const path = parseScopePath(entry.id);
        if (path === null) {
          continue; // an unrecognized id scheme — skip rather than mis-scope it
        }
        const map = parseDocument(entry.document);
        if (map === null) {
          continue; // a corrupt / non-object document must never break the boot (skip it)
        }
        // Seed the mirror so a subsequent save writes the full merged map, not just its one delta.
        const doc = docFor(entry.id);
        doc.desired = new Map(map);
        doc.confirmed = serialize(doc.desired);
        for (const [id, value] of map) {
          out.push({ scope: path.scope, key: path.key, id, value });
        }
      }
      return out;
    },

    async save(value: ScopedValue): Promise<void> {
      const pathId = scopePathId(value.scope, value.key); // throws for panel/view (not this resource)
      const doc = docFor(pathId);
      doc.desired.set(value.id, value.value);
      doc.dirty.add(value.id); // an unconfirmed local edit — a concurrent external change must not clobber it
      return arm(pathId);
    },

    async remove(scope: Scope, key: string, id: string): Promise<void> {
      const pathId = scopePathId(scope, key); // throws for panel/view
      const doc = docFor(pathId);
      doc.desired.delete(id);
      doc.dirty.add(id); // an unconfirmed local removal — preserved against a concurrent external change
      return arm(pathId); // the reduced (possibly empty '{}') map is written on the next flush
    },

    subscribe(onExternal): Unsubscribe {
      // Live cross-window sync (#99, settings.md T10): another window committed a settings write. Merge the
      // remote document per id — adopt the remote's non-dirty ids, drop remote-removed non-dirty ids, keep
      // locally dirty ids — then hand the reconciled (scope, key) set to the service.
      return connection.onResourceChange('settings', (pathId, document) => {
        const path = parseScopePath(pathId);
        if (path === null) {
          return; // an unrecognized id scheme — ignore
        }
        // A delete fans out an empty document (authoritative empty); a put fans the committed JSON. A
        // corrupt/non-object body is skipped rather than allowed to clobber the mirror.
        let pushed: Map<string, unknown>;
        if (document === '') {
          pushed = new Map();
        } else {
          const parsed = parseDocument(document);
          if (parsed === null) {
            return;
          }
          pushed = parsed;
        }
        const doc = docFor(pathId);
        for (const [id, value] of pushed) {
          if (!doc.dirty.has(id)) {
            doc.desired.set(id, value); // adopt the remote value for a non-dirty id
          }
        }
        for (const id of [...doc.desired.keys()]) {
          if (!doc.dirty.has(id) && !pushed.has(id)) {
            doc.desired.delete(id); // a remote reset of a non-dirty id
          }
        }
        doc.confirmed = serialize(pushed); // the server's current truth (for the pump diff)
        // If a locally dirty id still differs from the server truth, write the MERGED document back so a
        // stale in-flight flush can't drop the remote's unrelated key — it self-heals on this pump (Codex).
        if (serialize(doc.desired) !== doc.confirmed) {
          void pump(pathId);
        }
        const entries = [...doc.desired].map(([id, value]) => ({ id, value }));
        onExternal(path.scope, path.key, entries);
      });
    },
  };
}

/** settings-framework.md: persistence is debounced per scope at 500 ms. */
const DEFAULT_DEBOUNCE_MS = 500;
/** The canonical serialization of an empty scope-path map (the initial "confirmed" baseline). */
const EMPTY_DOC = '{}';

/** An injectable timer seam (real {@code setTimeout} by default) so tests drive flushes deterministically. */
export interface SettingsStoreTimer {
  set(fn: () => void, ms: number): unknown;
  clear(handle: unknown): void;
}

export interface ConnectionSettingsStoreOptions {
  /** Debounce window per scope path (ms); default 500 (settings-framework.md). */
  debounceMs?: number;
  /** Timer seam; default real {@code setTimeout}/{@code clearTimeout}. */
  timer?: SettingsStoreTimer;
}

interface ScopeDoc {
  /** The current target map ({settingId → value}) for this scope path. */
  desired: Map<string, unknown>;
  /** Canonical serialization of the last server-confirmed document. */
  confirmed: string;
  /** The armed debounce handle, or undefined when idle. */
  timer: unknown;
  /** True while a put for this scope path is in flight (writes are serialized). */
  flushing: boolean;
  /** Callers awaiting the next converged (resolve) / failed (reject) flush. */
  waiters: Array<{ resolve: () => void; reject: (err: unknown) => void }>;
  /**
   * Setting ids with an UNCONFIRMED local edit (a `save` or a `remove` not yet durably persisted; #99).
   * A live external change from another window adopts only the ids NOT in this set — so a locally dirty id
   * wins for THAT id alone (not the whole document), and cross-window merges never drop an unrelated key.
   * Cleared generation-aware: an id leaves `dirty` on a flush only if its current state still matches what
   * that flush persisted, so a same-id edit made mid-flight stays dirty for the next pump.
   */
  dirty: Set<string>;
}

const REAL_TIMER: SettingsStoreTimer = {
  set: (fn, ms) => setTimeout(fn, ms),
  clear: (handle) => {
    clearTimeout(handle as ReturnType<typeof setTimeout>);
  },
};

function releaseWaiters(doc: ScopeDoc): void {
  const waiters = doc.waiters.splice(0);
  for (const waiter of waiters) {
    waiter.resolve();
  }
}

/**
 * The scope-path id for a (scope, key). {@code global → 'global'}; {@code app → 'app:<encodedAppId>'}.
 * {@code panel}/{@code view} throw — they persist inside the Workspace document, not this resource.
 */
function scopePathId(scope: Scope, key: string): string {
  switch (scope) {
    case 'global':
      return 'global';
    case 'app':
      return `app:${encodeURIComponent(key)}`;
    default:
      throw new Error(
        `the settings resource persists only global/app scope; "${scope}" rides the workspace document`
      );
  }
}

/** Reverse of {@link scopePathId}: the (scope, key) a stored document id addresses, or null if unknown. */
function parseScopePath(pathId: string): { scope: Scope; key: string } | null {
  if (pathId === 'global') {
    return { scope: 'global', key: '' };
  }
  if (pathId.startsWith('app:')) {
    try {
      return { scope: 'app', key: decodeURIComponent(pathId.slice('app:'.length)) };
    } catch {
      return null; // a malformed percent-escape (e.g. "app:%") — skip rather than throw and break boot
    }
  }
  return null;
}

/** Parse a stored scope-path document into a value map; null for a corrupt / non-object body. */
function parseDocument(document: string): Map<string, unknown> | null {
  let raw: unknown;
  try {
    raw = JSON.parse(document);
  } catch {
    return null;
  }
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return null;
  }
  return new Map(Object.entries(raw as Record<string, unknown>));
}

/** Canonical (sorted-key) JSON for a value map — deterministic so the confirmed-vs-desired diff is exact. */
function serialize(map: Map<string, unknown>): string {
  const obj: Record<string, unknown> = {};
  for (const key of [...map.keys()].sort()) {
    obj[key] = map.get(key);
  }
  return JSON.stringify(obj);
}

function deserialize(document: string): Map<string, unknown> {
  return new Map(Object.entries(JSON.parse(document) as Record<string, unknown>));
}
