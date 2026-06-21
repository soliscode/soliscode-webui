/**
 * PanelStore hot-path benchmarks (grid.md Performance notes; doc 14 R2). The grid's steady-state cost is
 * applying DELTA batches into the keyed row model and reading the index-ordered rows each frame. These
 * benchmarks report throughput so the "25k changed cells/s sustained" budget keeps comfortable headroom.
 *
 * Not part of the gate (`vitest run` ignores *.bench.ts); run on demand with `pnpm bench`.
 */
import { bench, describe } from 'vitest';

import { PanelStore } from './panel-store.js';
import type { DecodedDelta, DecodedRow } from './status.js';

const COLS = 6;

function makeRows(count: number, generation = 0): DecodedRow[] {
  const rows: DecodedRow[] = [];
  for (let i = 0; i < count; i += 1) {
    const fields: Record<string, number> = {};
    for (let c = 0; c < COLS; c += 1) {
      fields[`c${String(c)}`] = generation + i + c;
    }
    rows.push({ index: i, key: `k${String(i)}`, fields });
  }
  return rows;
}

function patchDelta(count: number, generation: number): DecodedDelta {
  return { upserts: [], patches: makeRows(count, generation), deletes: [], moves: [], totalRows: count };
}

// A synchronous rAF so applyDelta() applies + flushes in-line — we measure the apply, not scheduling.
const syncStore = (): PanelStore =>
  new PanelStore((cb) => {
    cb();
  });

describe('PanelStore.apply throughput', () => {
  bench('snapshot 10k rows × 6 cols (60k cell upserts)', () => {
    const store = syncStore();
    store.applySnapshot(makeRows(10_000), 10_000);
  });

  // Steady state: re-patch every loaded row each frame (30k changed cells). ops/sec × 30k ≈ cells/sec,
  // which should sit well above the 25k cells/s budget (grid.md), i.e. with broad R2 headroom.
  const patchStore = syncStore();
  patchStore.applySnapshot(makeRows(5_000), 5_000);
  const patch = patchDelta(5_000, 1);
  bench('patch 5k rows × 6 cols (30k changed cells)', () => {
    patchStore.applyDelta(patch);
  });

  const moveStore = syncStore();
  moveStore.applySnapshot(makeRows(5_000), 5_000);
  const moves: DecodedDelta = {
    upserts: [],
    patches: [],
    deletes: [],
    moves: Array.from({ length: 1_000 }, (_, i) => ({
      key: `k${String(i)}`,
      fromIndex: i,
      toIndex: 5_000 - i,
    })),
    totalRows: 5_000,
  };
  bench('move 1k rows', () => {
    moveStore.applyDelta(moves);
  });
});

describe('PanelStore.rows() read (called per frame)', () => {
  const store = syncStore();
  store.applySnapshot(makeRows(5_000), 5_000);
  bench('sort 5k loaded rows by index', () => {
    store.rows();
  });
});
