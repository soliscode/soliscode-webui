import type { ConnectionClient, ResourceClient, ResourceEntry } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import {
  createConnectionSettingsStore,
  type SettingsStoreTimer,
} from './connection-settings-store.js';

/** A fake `resources('settings')` client over an in-memory map, recording each save + a one-shot reject. */
function fakeConnection() {
  const rows = new Map<string, { document: string; revision: number }>();
  const saves: Array<{ id: string; document: string }> = [];
  let rejectOnce = false;
  const entry = (id: string, document: string, revision: number): ResourceEntry => ({
    id,
    name: '',
    document,
    revision,
    modifiedMs: 1,
  });
  const client: ResourceClient = {
    save: (id, _name, document) => {
      saves.push({ id, document });
      if (rejectOnce) {
        rejectOnce = false;
        return Promise.resolve(undefined); // the server rejected it (cap / over-size)
      }
      const revision = (rows.get(id)?.revision ?? 0) + 1;
      rows.set(id, { document, revision });
      return Promise.resolve(entry(id, document, revision));
    },
    load: (id) => {
      const row = rows.get(id);
      return Promise.resolve(row ? entry(id, row.document, row.revision) : undefined);
    },
    list: () =>
      Promise.resolve(
        [...rows.entries()].map(([id, row]) => entry(id, row.document, row.revision))
      ),
    remove: (id) => {
      rows.delete(id);
      return Promise.resolve();
    },
  };
  // Live cross-window feed (#99): the worker fans another window's committed settings write to this one.
  const resourceListeners = new Map<string, Set<(id: string, document: string) => void>>();
  const connection: Pick<ConnectionClient, 'resources' | 'onResourceChange'> = {
    resources: () => client,
    onResourceChange: (resource, cb) => {
      let set = resourceListeners.get(resource);
      if (set === undefined) {
        set = new Set();
        resourceListeners.set(resource, set);
      }
      set.add(cb);
      return () => set.delete(cb);
    },
  };
  return {
    connection,
    rows,
    saves,
    rejectNextSave: () => {
      rejectOnce = true;
    },
    /** Simulate another window's committed settings write arriving over the worker fan-out. */
    emitChange: (id: string, document: string) => {
      for (const cb of resourceListeners.get('settings') ?? []) {
        cb(id, document);
      }
    },
  };
}

/** A manual debounce timer — the store arms a single pending flush that a test fires deterministically. */
function manualTimer() {
  let pending: (() => void) | undefined;
  const timer: SettingsStoreTimer = {
    set: (fn) => {
      pending = fn;
      return 1;
    },
    clear: () => {
      pending = undefined;
    },
  };
  return {
    timer,
    fire: () => {
      pending?.();
    },
  };
}

describe('createConnectionSettingsStore', () => {
  it('coalesces rapid edits across a scope into one document write', async () => {
    const fc = fakeConnection();
    const tm = manualTimer();
    const store = createConnectionSettingsStore(fc.connection, { timer: tm.timer });

    const p1 = store.save({ scope: 'global', key: '', id: 'a', value: 1 });
    const p2 = store.save({ scope: 'global', key: '', id: 'b', value: 2 });
    tm.fire();
    await Promise.all([p1, p2]);

    expect(fc.saves).toHaveLength(1); // one coalesced round trip, not two
    expect(fc.saves[0]?.id).toBe('global');
    expect(JSON.parse(fc.saves[0]?.document ?? '')).toEqual({ a: 1, b: 2 });
  });

  it('routes global and app scope to distinct scope-path documents (app id encoded)', async () => {
    const fc = fakeConnection();
    const tm = manualTimer();
    const store = createConnectionSettingsStore(fc.connection, { timer: tm.timer });

    const g = store.save({ scope: 'global', key: '', id: 'x', value: 1 });
    tm.fire();
    await g;
    const a = store.save({ scope: 'app', key: 'my app', id: 'y', value: 2 });
    tm.fire();
    await a;

    expect([...fc.rows.keys()]).toEqual(['global', 'app:my%20app']);
  });

  it('rejects panel/view scope (they ride the workspace document, not this resource)', async () => {
    const fc = fakeConnection();
    const store = createConnectionSettingsStore(fc.connection, { timer: manualTimer().timer });
    await expect(store.save({ scope: 'panel', key: 'p', id: 'x', value: 1 })).rejects.toThrow(
      /workspace document/
    );
    await expect(store.remove('view', 'p/v', 'x')).rejects.toThrow(/workspace document/);
    expect(fc.saves).toHaveLength(0);
  });

  it('hydrates the cascade from stored documents and skips corrupt/unknown ones', async () => {
    const fc = fakeConnection();
    fc.rows.set('global', { document: '{"a":1}', revision: 1 });
    fc.rows.set('app:market-app', { document: '{"b":2}', revision: 1 });
    fc.rows.set('app:corrupt', { document: 'not-json', revision: 1 }); // corrupt body — skipped
    fc.rows.set('weird', { document: '{"c":3}', revision: 1 }); // unknown id scheme — skipped
    const store = createConnectionSettingsStore(fc.connection, { timer: manualTimer().timer });

    const loaded = await store.load();
    expect(loaded).toContainEqual({ scope: 'global', key: '', id: 'a', value: 1 });
    expect(loaded).toContainEqual({ scope: 'app', key: 'market-app', id: 'b', value: 2 });
    expect(loaded).toHaveLength(2); // corrupt + unknown skipped, boot intact
  });

  it('skips a document whose id has a malformed percent-escape (does not break the boot)', async () => {
    const fc = fakeConnection();
    fc.rows.set('app:%', { document: '{"a":1}', revision: 1 }); // decodeURIComponent would throw
    fc.rows.set('global', { document: '{"g":1}', revision: 1 });
    const store = createConnectionSettingsStore(fc.connection, { timer: manualTimer().timer });

    const loaded = await store.load();
    expect(loaded).toEqual([{ scope: 'global', key: '', id: 'g', value: 1 }]);
  });

  it('merges a later save into the loaded document rather than clobbering it', async () => {
    const fc = fakeConnection();
    fc.rows.set('global', { document: '{"a":1}', revision: 1 });
    const tm = manualTimer();
    const store = createConnectionSettingsStore(fc.connection, { timer: tm.timer });
    await store.load();

    const p = store.save({ scope: 'global', key: '', id: 'z', value: 9 });
    tm.fire();
    await p;
    expect(JSON.parse(fc.saves.at(-1)?.document ?? '')).toEqual({ a: 1, z: 9 });
  });

  it('rejects the write and reverts on a server rejection — no resurrection of the failed value', async () => {
    const fc = fakeConnection();
    const tm = manualTimer();
    const store = createConnectionSettingsStore(fc.connection, { timer: tm.timer });

    const seed = store.save({ scope: 'global', key: '', id: 'a', value: 1 });
    tm.fire();
    await seed; // confirmed {a:1}

    fc.rejectNextSave();
    const bad = store.save({ scope: 'global', key: '', id: 'b', value: 2 });
    tm.fire();
    await expect(bad).rejects.toThrow(/rejected/);

    // A later successful write must NOT resurrect the reverted 'b'.
    const good = store.save({ scope: 'global', key: '', id: 'c', value: 3 });
    tm.fire();
    await good;
    expect(JSON.parse(fc.saves.at(-1)?.document ?? '')).toEqual({ a: 1, c: 3 });
  });

  it('resolves an earlier coalesced write on its own flush even if a later flush fails', async () => {
    // Manually-gated saves so a test can interleave: flush {x:1} in flight → edit x=2 arrives → {x:1}
    // succeeds (resolving its write) → the follow-up {x:2} flush fails. The earlier write must NOT reject.
    const gates: Array<{
      document: string;
      resolve: (v: ResourceEntry | undefined) => void;
      reject: (e: unknown) => void;
    }> = [];
    const client: ResourceClient = {
      save: (id, _name, document) =>
        new Promise((resolve, reject) => {
          gates.push({ document, resolve, reject });
        }),
      load: () => Promise.resolve(undefined),
      list: () => Promise.resolve([]),
      remove: () => Promise.resolve(),
    };
    const connection: Pick<ConnectionClient, 'resources' | 'onResourceChange'> = {
      resources: () => client,
      onResourceChange: () => () => undefined, // this gated fake drives no external changes
    };
    const tm = manualTimer();
    const store = createConnectionSettingsStore(connection, { timer: tm.timer });
    const gate = (i: number) => {
      const g = gates[i];
      if (g === undefined) {
        throw new Error(`no flush #${String(i)}`);
      }
      return g;
    };

    const p1 = store.save({ scope: 'global', key: '', id: 'x', value: 1 });
    tm.fire(); // flush F1 ({x:1}) begins, in flight
    const p2 = store.save({ scope: 'global', key: '', id: 'x', value: 2 }); // arrives mid-flight

    gate(0).resolve({
      id: 'global',
      name: '',
      document: gate(0).document,
      revision: 1,
      modifiedMs: 1,
    });
    await p1; // the earlier write resolved on its OWN flush's success
    expect(gates).toHaveLength(2); // the recursive pump started F2 ({x:2})

    gate(1).reject(new Error('down'));
    await expect(p2).rejects.toThrow('down');
  });

  it('writes an empty document when the last value in a scope is removed', async () => {
    const fc = fakeConnection();
    const tm = manualTimer();
    const store = createConnectionSettingsStore(fc.connection, { timer: tm.timer });

    const add = store.save({ scope: 'global', key: '', id: 'a', value: 1 });
    tm.fire();
    await add;
    const del = store.remove('global', '', 'a');
    tm.fire();
    await del;

    expect(JSON.parse(fc.saves.at(-1)?.document ?? '')).toEqual({});
  });
});

describe('createConnectionSettingsStore — live cross-window sync (#99)', () => {
  type Emitted = { scope: string; key: string; entries: Array<{ id: string; value: unknown }> };

  it('adopts an external settings put into the mirror and emits the merged set', () => {
    const fc = fakeConnection();
    const store = createConnectionSettingsStore(fc.connection);
    const emitted: Emitted[] = [];
    store.subscribe?.((scope, key, entries) => emitted.push({ scope, key, entries }));

    fc.emitChange('global', JSON.stringify({ theme: 'ocean' }));

    expect(emitted.at(-1)).toMatchObject({
      scope: 'global',
      key: '',
      entries: [{ id: 'theme', value: 'ocean' }],
    });
    expect(fc.saves).toHaveLength(0); // no local dirty edit ⇒ mirror matches the server ⇒ no write-back
  });

  it('treats an empty external document as an authoritative empty map, not a parse error', () => {
    const fc = fakeConnection();
    const store = createConnectionSettingsStore(fc.connection);
    const emitted: Emitted[] = [];
    store.subscribe?.((scope, key, entries) => emitted.push({ scope, key, entries }));

    // A delete fans an empty document; `JSON.parse('')` would throw, so a corrupt-body path would drop it
    // silently — this asserts the empty-doc branch fires onExternal with an empty set instead.
    fc.emitChange('global', '');

    expect(emitted.at(-1)).toMatchObject({ scope: 'global', key: '', entries: [] });
  });

  it('merges an external change per id, preserving a locally dirty unrelated edit', async () => {
    const fc = fakeConnection();
    const tm = manualTimer();
    const store = createConnectionSettingsStore(fc.connection, { timer: tm.timer });
    const emitted: Emitted[] = [];
    store.subscribe?.((scope, key, entries) => emitted.push({ scope, key, entries }));

    // This window has an unconfirmed local edit to `b` (dirty; timer armed, not yet flushed).
    const p = store.save({ scope: 'global', key: '', id: 'b', value: 'B' });
    // Another window's committed write for the UNRELATED id `a` arrives.
    fc.emitChange('global', JSON.stringify({ a: 'A' }));

    // The service is handed the merged set — `a` adopted, `b` preserved — not the bare remote document.
    expect(emitted.at(-1)?.entries).toEqual(
      expect.arrayContaining([
        { id: 'a', value: 'A' },
        { id: 'b', value: 'B' },
      ])
    );
    // And the reconcile write-back persists the MERGED document, so neither key is lost.
    await p;
    expect(JSON.parse(fc.saves.at(-1)?.document ?? '')).toEqual({ a: 'A', b: 'B' });
  });

  it('keeps a same-id edit dirty across an external change until its own flush confirms', async () => {
    const gates: Array<{
      document: string;
      resolve: (e: ResourceEntry) => void;
      reject: (err: unknown) => void;
    }> = [];
    const client: ResourceClient = {
      save: (_id, _name, document) =>
        new Promise((resolve, reject) => {
          gates.push({ document, resolve, reject });
        }),
      load: () => Promise.resolve(undefined),
      list: () => Promise.resolve([]),
      remove: () => Promise.resolve(),
    };
    const listeners = new Set<(id: string, document: string) => void>();
    const connection: Pick<ConnectionClient, 'resources' | 'onResourceChange'> = {
      resources: () => client,
      onResourceChange: (_resource, cb) => {
        listeners.add(cb);
        return () => listeners.delete(cb);
      },
    };
    const emit = (id: string, document: string): void => {
      for (const cb of listeners) {
        cb(id, document);
      }
    };
    const tm = manualTimer();
    const store = createConnectionSettingsStore(connection, { timer: tm.timer });
    store.subscribe?.(() => undefined);
    const gate = (i: number) => {
      const g = gates[i];
      if (g === undefined) {
        throw new Error(`no flush #${String(i)}`);
      }
      return g;
    };

    const p1 = store.save({ scope: 'global', key: '', id: 'x', value: 1 });
    tm.fire(); // F1 ({x:1}) begins, in flight
    const p2 = store.save({ scope: 'global', key: '', id: 'x', value: 2 }); // mid-flight edit → x dirty, x=2

    // Another window says x=1. Because x is locally dirty, it must NOT be adopted (the local x=2 wins).
    emit('global', JSON.stringify({ x: 1 }));

    // F1 confirms (it persisted x=1). x is STILL dirty (desired x=2 ≠ flushed x=1), so a follow-up F2 writes
    // x=2 — a membership-only dirty clear would have wrongly dropped x here.
    gate(0).resolve({
      id: 'global',
      name: '',
      document: gate(0).document,
      revision: 1,
      modifiedMs: 1,
    });
    await p1;
    expect(gates).toHaveLength(2);
    expect(JSON.parse(gate(1).document)).toEqual({ x: 2 });

    gate(1).resolve({
      id: 'global',
      name: '',
      document: gate(1).document,
      revision: 2,
      modifiedMs: 1,
    });
    await p2;
  });
});
