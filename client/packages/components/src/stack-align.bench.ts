/**
 * The cost bound for stack alignment (features/charts/line-bar-area.md T26 §Cost): a 128-core
 * machine's per-core chart, 128 members at historyDepth 600, a 2 × 1200 px budget. Two clocks: every
 * member on one sampling sweep (the union is 600 x values), and the worst case, every member on its own
 * clock (the union is 76,800).
 */
import { bench, describe } from 'vitest';

import { alignStack, type AlignMember } from './stack-align.js';

const MEMBERS = 128;
const DEPTH = 600;
const BUDGET = 2400;

function group(offsetClocks: boolean): AlignMember[] {
  return Array.from({ length: MEMBERS }, (_, m) => ({
    points: Array.from({ length: DEPTH }, (_, i) => ({
      x: 1_700_000_000_000 + i * 1000 + (offsetClocks ? m * 7 : 0),
      y: (m * 31 + i * 17) % 100,
    })),
  }));
}

const shared = group(false);
const offset = group(true);

/** The existing unstacked render path's work for the same members: one `[x, y]` tuple per point. */
function renderUnstacked(members: readonly AlignMember[]): number[][][] {
  return members.map((m) => m.points.map((p) => [p.x, p.y]));
}

describe('alignStack at 128 members x 600 points', () => {
  bench('baseline: the unstacked render of the same members', () => {
    renderUnstacked(shared);
  });
  bench('one sampling clock', () => {
    alignStack(shared, BUDGET);
  });
  bench('a clock per member (worst case)', () => {
    alignStack(offset, BUDGET);
  });
});
