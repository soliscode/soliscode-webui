import { describe, expect, it } from 'vitest';

import { alignStack, type AlignMember } from './stack-align.js';

const pts = (...xy: [number, number][]): { x: number; y: number }[] =>
  xy.map(([x, y]) => ({ x, y }));

describe('alignStack (line-bar-area.md T26, #280)', () => {
  it('puts every member on one grid of identical x values, the shape by-index stacking needs', () => {
    const out = alignStack(
      [{ points: pts([1000, 1], [2000, 2], [3000, 3]) }, { points: pts([2000, 20], [3000, 30]) }],
      100
    );
    expect(out.map((m) => m.map(([x]) => x))).toEqual([
      [1000, 2000, 3000],
      [1000, 2000, 3000],
    ]);
    // The measured ECharts defect this prevents: unaligned, the second member's x=2000 point stacked
    // onto the first member's x=1000 value (20 + 1). Aligned, index 1 is x=2000 in both.
    expect(out[0]?.[1]).toEqual([2000, 2]);
    expect(out[1]?.[1]).toEqual([2000, 20]);
  });

  it('reads each member as-of: its latest point at or before the grid x, never an interpolation', () => {
    // Two cadences: a 1 s member and a 3 s member.
    const fast: AlignMember = { points: pts([0, 1], [1, 2], [2, 3], [3, 4]) };
    const slow: AlignMember = { points: pts([0, 10], [3, 40]) };
    const [, s] = alignStack([fast, slow], 100);
    expect(s).toEqual([
      [0, 10],
      [1, 10],
      [2, 10],
      [3, 40],
    ]);
  });

  it('is null before a member has a value, which ECharts leaves out of the stack', () => {
    const [, late] = alignStack([{ points: pts([0, 1], [1, 2]) }, { points: pts([1, 20]) }], 100);
    expect(late).toEqual([
      [0, null],
      [1, 20],
    ]);
  });

  it('uses the carry-in at the left edge of a clip: a slow member does not drop out of the stack', () => {
    // Under a range, the 30 s member's last sample is BEFORE the clip; without the carry-in it would be
    // null across the left of the window and the stacked total would dip.
    const fast: AlignMember = { points: pts([60, 1], [61, 1], [62, 1]) };
    const slow: AlignMember = { points: pts([75, 7]), carry: { x: 45, y: 5 } };
    const [, s] = alignStack([fast, slow], 100);
    expect(s).toEqual([
      [60, 5],
      [61, 5],
      [62, 5],
      [75, 7],
    ]);
  });

  it('thins a long grid evenly to the budget, keeping the first and newest x', () => {
    const many = pts(...Array.from({ length: 101 }, (_, i): [number, number] => [i, i]));
    const [m] = alignStack([{ points: many }], 11);
    expect(m?.map(([x]) => x)).toEqual([0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100]);
    // As-of at the kept grid points: the member's exact value there.
    expect(m?.[3]).toEqual([30, 30]);
  });

  it('de-duplicates x values shared between members', () => {
    const [a] = alignStack([{ points: pts([1, 1], [2, 2]) }, { points: pts([1, 9], [2, 9]) }], 100);
    expect(a).toHaveLength(2);
  });

  it('handles an empty group and empty members', () => {
    expect(alignStack([], 10)).toEqual([]);
    expect(alignStack([{ points: [] }, { points: pts([1, 1]) }], 10)).toEqual([
      [[1, null]],
      [[1, 1]],
    ]);
  });
});
