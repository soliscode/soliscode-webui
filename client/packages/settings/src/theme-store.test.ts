import type { ConnectionClient, ResourceClient, ResourceEntry } from '@soliscode/connection';
import type { ColorThemeDefinition } from '@soliscode/theme';
import { describe, expect, it } from 'vitest';

import { createConnectionThemeStore } from './theme-store.js';

/** An in-memory resources('theme') client backing the store under test. */
function fakeConnection(): {
  connection: Pick<ConnectionClient, 'resources'>;
  client: ResourceClient;
} {
  const entries = new Map<string, ResourceEntry>();
  const client: ResourceClient = {
    save: (id, name, document) => {
      const stored: ResourceEntry = {
        id,
        name,
        document,
        revision: (entries.get(id)?.revision ?? 0) + 1,
        modifiedMs: 1,
      };
      entries.set(id, stored);
      return Promise.resolve(stored);
    },
    load: (id) => Promise.resolve(entries.get(id)),
    list: () => Promise.resolve([...entries.values()]),
    remove: (id) => {
      entries.delete(id);
      return Promise.resolve();
    },
  };
  return { connection: { resources: () => client }, client };
}

const SUNSET: ColorThemeDefinition = {
  id: 'sunset',
  name: 'Sunset',
  kind: 'color',
  mode: 'dark',
  provenance: 'user',
  tokens: { ref: { seeds: { brand: '#3b82f6' } } },
};

describe('createConnectionThemeStore', () => {
  it('put serializes the definition over resources.save and returns the stored id', async () => {
    const { connection } = fakeConnection();
    const store = createConnectionThemeStore(connection);
    expect(await store.put(SUNSET)).toBe('sunset');
  });

  it('round-trips a definition through put → list (id + name from the entry)', async () => {
    const { connection } = fakeConnection();
    const store = createConnectionThemeStore(connection);
    await store.put(SUNSET);

    const all = await store.list();
    expect(all).toHaveLength(1);
    const [stored] = all;
    expect(stored?.id).toBe('sunset');
    expect(stored?.name).toBe('Sunset');
    expect(stored?.kind).toBe('color');
    expect(stored?.kind === 'color' && stored.mode).toBe('dark');
  });

  it('list skips a corrupt stored document rather than throwing', async () => {
    const { connection, client } = fakeConnection();
    const store = createConnectionThemeStore(connection);
    await store.put(SUNSET);
    await client.save('broken', 'Broken', 'not-json{');

    const ids = (await store.list()).map((t) => t.id);
    expect(ids).toEqual(['sunset']); // the unparseable entry is dropped
  });

  it('list skips a valid-JSON document with an unrecognized kind', async () => {
    const { connection, client } = fakeConnection();
    const store = createConnectionThemeStore(connection);
    await client.save('bogus', 'Bogus', JSON.stringify({ kind: 'nope' }));
    expect(await store.list()).toEqual([]);
  });

  it('put rejects when the server rejects the save (undefined entry)', async () => {
    const rejectingClient: ResourceClient = {
      save: () => Promise.resolve(undefined),
      load: () => Promise.resolve(undefined),
      list: () => Promise.resolve([]),
      remove: () => Promise.resolve(),
    };
    const store = createConnectionThemeStore({ resources: () => rejectingClient });
    await expect(store.put(SUNSET)).rejects.toThrow(/rejected/);
  });

  it('delete removes the resource', async () => {
    const { connection } = fakeConnection();
    const store = createConnectionThemeStore(connection);
    await store.put(SUNSET);
    await store.delete('sunset');
    expect(await store.list()).toEqual([]);
  });
});
