/**
 * PanelStore APPLY-STAGE benchmarks (grid.md Performance notes; doc 14 R2). These isolate the client's
 * data-side hot path — applying DELTA batches into the keyed row model and reading the index-ordered
 * rows each frame — and report its throughput. NOTE the scope: this measures apply()/rows() ONLY, not
 * the end-to-end render path (rows() → grid DOM writes → flash/recycle); the apply stage is one
 * component of the freshness budget, and the end-to-end main-thread responsiveness is covered by the
 * opt-in Playwright long-frame smoke (dev-harness e2e/perf.spec.ts). A large apply-stage margin over
 * the 25k changed-cells/s budget shows the data side leaves that budget almost entirely to rendering.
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
  return {
    upserts: [],
    patches: makeRows(count, generation),
    deletes: [],
    moves: [],
    totalRows: count,
  };
}

// A synchronous rAF so applyDelta() applies + flushes in-line — we measure the apply, not scheduling.
const syncStore = (): PanelStore =>
  new PanelStore((cb) => {
    cb();
  });

describe('PanelStore.apply throughput', () => {
  // Pre-build the rows + store outside the timed fn so we measure apply(), not array construction.
  // Re-applying the same snapshot each iteration re-upserts the same keys (idempotent overwrite).
  const snapStore = syncStore();
  const snapRows = makeRows(10_000);
  bench('snapshot 10k rows × 6 cols (60k cell upserts)', () => {
    snapStore.applySnapshot(snapRows, 10_000);
  });

  // Steady state: re-patch every loaded row each frame (30k changed cells). ops/sec × 30k ≈ apply-stage
  // cells/sec, which should sit far above the 25k cells/s budget (grid.md) — i.e. the apply stage leaves
  // that budget almost entirely to the render path.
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
