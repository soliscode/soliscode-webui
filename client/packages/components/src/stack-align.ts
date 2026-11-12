/**
 * Stack alignment (features/charts/line-bar-area.md T26, #280). ECharts stacks series by array
 * POSITION on `time` and `value` axes (echarts 6.1.0 `lib/data/helper/dataStackHelper.js`: `byIndex` is
 * forced unless the base dimension is ordinal), so members whose x values are not identical element
 * for element stack onto the wrong points. This lines a stack group up on one shared x grid first:
 *
 * - the grid is the sorted union of the members' x values (each member's raw points inside the clip);
 * - each member's value at a grid x is its AS-OF value — its latest point at or before that x, else its
 *   carry-in (the last point before the clip), else `null`, which ECharts leaves out of the stack;
 * - a grid longer than the budget is thinned evenly by position, keeping the first and newest x.
 *
 * Pure, so it unit-tests without ECharts.
 */

import type { ChartSeries } from './chart-config.js';

/**
 * A template's stack key (T26): the group and its y axis together, so two groups of one name on
 * different axes never sum into one. Publish refuses a group that spans both axes; this keeps a
 * document that reached the client anyway from adding bytes to percent.
 */
export function stackKeyOf(template: ChartSeries): string | undefined {
  return template.stack === undefined ? undefined : `${template.yAxis ?? 'left'}:${template.stack}`;
}

/** A point on a series. */
export interface AlignPoint {
  x: number;
  y: number;
}

/** One stack member's input: its raw points, sorted by x, and its carry-in. */
export interface AlignMember {
  points: readonly AlignPoint[];
  carry?: AlignPoint;
}

/** One aligned datum: the grid x and the member's as-of value (`null` before it has one). */
export type AlignedDatum = [number, number | null];

/** A member's x values, already sorted (the caller's contract). */
function xsOf(member: AlignMember): Float64Array {
  const xs = new Float64Array(member.points.length);
  for (let i = 0; i < xs.length; i += 1) {
    xs[i] = (member.points[i] as AlignPoint).x;
  }
  return xs;
}

/** Merge two sorted arrays, dropping duplicates. */
function mergeUnique(a: Float64Array, b: Float64Array): Float64Array {
  const out = new Float64Array(a.length + b.length);
  let i = 0;
  let j = 0;
  let n = 0;
  while (i < a.length || j < b.length) {
    const x =
      j >= b.length || (i < a.length && (a[i] as number) <= (b[j] as number))
        ? (a[i++] as number)
        : (b[j++] as number);
    if (n === 0 || x !== out[n - 1]) {
      out[n] = x;
      n += 1;
    }
  }
  return out.subarray(0, n);
}

/** True when every member has exactly the first member's x sequence (one sampling clock). */
function sharesOneClock(members: readonly AlignMember[]): boolean {
  const first = members[0]?.points ?? [];
  for (let m = 1; m < members.length; m += 1) {
    const points = (members[m] as AlignMember).points;
    if (points.length !== first.length) {
      return false;
    }
    for (let i = 0; i < points.length; i += 1) {
      if ((points[i] as AlignPoint).x !== (first[i] as AlignPoint).x) {
        return false;
      }
    }
  }
  return true;
}

/**
 * The sorted, de-duplicated union of every member's x values. Members on one sampling clock (the
 * common case: a source that samples every row in one sweep) share their grid outright; otherwise the
 * already-sorted members are merged pairwise, log2(k) linear passes rather than a sort of all k·n.
 */
function unionGrid(members: readonly AlignMember[]): Float64Array {
  if (members.length === 0) {
    return new Float64Array(0);
  }
  if (sharesOneClock(members)) {
    return mergeUnique(xsOf(members[0] as AlignMember), new Float64Array(0));
  }
  let level = members.map(xsOf);
  while (level.length > 1) {
    const next: Float64Array[] = [];
    for (let i = 0; i < level.length; i += 2) {
      const a = level[i] as Float64Array;
      const b = level[i + 1];
      next.push(b === undefined ? a : mergeUnique(a, b));
    }
    level = next;
  }
  return level[0] as Float64Array;
}

/** Thin a grid evenly by position to `budget` entries, keeping the first and the newest x. */
function thin(grid: Float64Array, budget: number): Float64Array {
  const n = grid.length;
  const keep = Math.max(2, Math.floor(budget));
  if (n <= keep) {
    return grid;
  }
  const out = new Float64Array(keep);
  for (let i = 0; i < keep; i += 1) {
    out[i] = grid[Math.round((i * (n - 1)) / (keep - 1))] as number;
  }
  return out;
}

/**
 * Align a stack group's members onto one x grid. Returns one aligned array per member, in member order,
 * every array the same length with the same x values — the shape ECharts' by-index stacking needs.
 */
export function alignStack(members: readonly AlignMember[], budget: number): AlignedDatum[][] {
  const grid = thin(unionGrid(members), budget);
  return members.map((member) => {
    const out: AlignedDatum[] = new Array<AlignedDatum>(grid.length);
    const points = member.points;
    let cursor = -1; // the index of the latest point at or before the current grid x
    for (let g = 0; g < grid.length; g += 1) {
      const x = grid[g] as number;
      while (cursor + 1 < points.length && (points[cursor + 1] as AlignPoint).x <= x) {
        cursor += 1;
      }
      const held = cursor >= 0 ? (points[cursor] as AlignPoint).y : member.carry?.y;
      out[g] = [x, held ?? null];
    }
    return out;
  });
}
