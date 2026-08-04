import { describe, expect, it, vi } from 'vitest';

import { acquireSaverRole, claimWindowIdentity } from './window-locks.js';

/** A fake Web Locks manager: per-name exclusive, FIFO queue, honouring ifAvailable. */
function fakeLocks() {
  const held = new Map<string, { release: () => void }>();
  const queues = new Map<string, (() => void)[]>();
  const grant = (name: string, callback: (lock: unknown) => Promise<void> | void): void => {
    const result = callback({ name });
    void Promise.resolve(result).then(() => {
      held.delete(name);
      const next = queues.get(name)?.shift();
      next?.();
    });
    held.set(name, { release: () => undefined });
  };
  return {
    request(
      name: string,
      options: { mode: 'exclusive'; ifAvailable?: boolean },
      callback: (lock: unknown) => Promise<void> | void
    ): Promise<unknown> {
      if (held.has(name)) {
        if (options.ifAvailable) {
          return Promise.resolve(callback(null));
        }
        const queue = queues.get(name) ?? [];
        queues.set(name, queue);
        queue.push(() => {
          grant(name, callback);
        });
        return Promise.resolve();
      }
      grant(name, callback);
      return Promise.resolve();
    },
  };
}

function memoryStorage(): Pick<Storage, 'getItem' | 'setItem'> {
  const map = new Map<string, string>();
  return {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => void map.set(k, v),
  };
}

const flush = (): Promise<void> => new Promise((r) => setTimeout(r, 0));

describe('window locks (layout-manager.md §Multi-window v2; #34)', () => {
  it('grants the first identity claim with a minted monotonic epoch; denies a duplicate', async () => {
    const locks = fakeLocks();
    const storage = memoryStorage();
    const first = await claimWindowIdentity('app', 'default', 'w-main', { locks, storage });
    expect(first.granted).toBe(true);
    expect(first.epoch).toBe(1);

    const duplicate = await claimWindowIdentity('app', 'default', 'w-main', { locks, storage });
    expect(duplicate.granted).toBe(false); // another live window embodies w-main

    // Release then re-claim: a fresh incarnation, HIGHER epoch (fences stale fragments).
    first.release();
    await flush();
    const reborn = await claimWindowIdentity('app', 'default', 'w-main', { locks, storage });
    expect(reborn.granted).toBe(true);
    expect(reborn.epoch).toBe(2);
  });

  it('scopes lock names by app + workspace (same-origin apps never contend)', async () => {
    const locks = fakeLocks();
    const storage = memoryStorage();
    const appA = await claimWindowIdentity('app-a', 'default', 'w-main', { locks, storage });
    const appB = await claimWindowIdentity('app-b', 'default', 'w-main', { locks, storage });
    expect(appA.granted).toBe(true);
    expect(appB.granted).toBe(true); // different scope — no contention
  });

  it('the saver role queues and succeeds automatically when the holder releases', async () => {
    const locks = fakeLocks();
    const accessions: string[] = [];
    const cancelA = acquireSaverRole('app', 'default', () => accessions.push('A'), { locks });
    acquireSaverRole('app', 'default', () => accessions.push('B'), { locks });
    await flush();
    expect(accessions).toEqual(['A']); // B queues behind the holder

    cancelA(); // A closes: the browser (fake) grants the next queued request
    await flush();
    expect(accessions).toEqual(['A', 'B']); // succession — secondaries keep persisting
  });

  it('degrades to immediate grants without navigator.locks (single-window environments)', async () => {
    const claim = await claimWindowIdentity('app', 'default', 'w-main', {
      locks: undefined,
      storage: memoryStorage(),
    });
    expect(claim.granted).toBe(true);
    const acceded = vi.fn();
    acquireSaverRole('app', 'default', acceded, { locks: undefined });
    await flush();
    expect(acceded).toHaveBeenCalledOnce();
  });
});
