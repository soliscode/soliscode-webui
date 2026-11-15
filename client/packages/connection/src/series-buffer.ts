/**
 * SeriesBuffer: the per-chart-series data-plane buffer (data-layer.md §Series buffers;
 * features/charts.md T3/T5/T6). It retains up to `historyDepth` raw `(x, y)` points fed from
 * SNAPSHOT/DELTA (or query backfill) and, on demand, returns a render array downsampled to the
 * panel's pixel budget with **LTTB** (Largest-Triangle-Three-Buckets). Raw retention is kept
 * separate from the render output, so zooming re-downsamples from the raw points rather than from a
 * previously-downsampled array.
 *
 * Two append semantics (T5), chosen by the caller from the table key vs the series x-binding:
 * - `append` — a monotonic time series; each point is added at its `x` (a later point with the same
 *   `x` replaces the last). LTTB applies.
 * - `update` — a keyed/category series (e.g. a live value per symbol); a point replaces the value
 *   for an existing `x`, else is appended. Returned as-is (no LTTB — the x values are categorical).
 *
 * Pure and host-agnostic: the buffer is fed by `push`/`pushMany` and read by `renderData`; the
 * chart wrapper owns the rAF flush (charts.md). OHLC aggregation is not modeled here: a bar series
 * (the finance pack's candlestick) reads server-side bars through `update`-mode buffers keyed by bar time.
 */

export interface SeriesPoint {
  x: number;
  y: number;
}

export interface SeriesBufferOptions {
  /** Max raw points retained (the ring cap); from the view config `historyDepth`. */
  historyDepth: number;
  /** Append (time-series) vs update (keyed/category) semantics (features/charts.md T5). */
  mode?: 'append' | 'update';
  /**
   * The most points rendered after downsampling (view config `maxPoints`). Before the first
   * `setWindow` it is the budget; after, it caps the width-derived one (charts.md T6, #341).
   */
  maxPoints?: number;
}

/** An inclusive x-range the render output is clipped to (zoom window); raw retention is unaffected. */
export interface SeriesRange {
  min: number;
  max: number;
}

/**
 * Largest-Triangle-Three-Buckets downsampling: reduce `data` (ascending x) to at most `threshold`
 * points while preserving the visual shape, always keeping the first and last point. Returns the
 * input unchanged when it already fits or `threshold < 3`.
 */
export function lttb(data: readonly SeriesPoint[], threshold: number): SeriesPoint[] {
  const n = data.length;
  if (threshold >= n || threshold < 3) {
    return data.slice();
  }
  const at = (i: number): SeriesPoint => {
    const p = data[i];
    if (p === undefined) {
      throw new RangeError(`lttb: index ${String(i)} out of range`);
    }
    return p;
  };

  const sampled: SeriesPoint[] = [at(0)];
  const bucketSize = (n - 2) / (threshold - 2);
  let a = 0; // index of the previously-selected point (anchor of the triangle)

  for (let i = 0; i < threshold - 2; i++) {
    // Average point of the NEXT bucket — the third triangle vertex.
    const nextStart = Math.floor((i + 1) * bucketSize) + 1;
    const nextEnd = Math.min(Math.floor((i + 2) * bucketSize) + 1, n);
    let avgX = 0;
    let avgY = 0;
    for (let j = nextStart; j < nextEnd; j++) {
      avgX += at(j).x;
      avgY += at(j).y;
    }
    const span = nextEnd - nextStart || 1;
    avgX /= span;
    avgY /= span;

    // Pick the point in THIS bucket forming the largest triangle with the anchor + next average.
    const rangeStart = Math.floor(i * bucketSize) + 1;
    const rangeEnd = Math.floor((i + 1) * bucketSize) + 1;
    const anchor = at(a);
    let maxArea = -1;
    let chosen = rangeStart;
    for (let j = rangeStart; j < rangeEnd; j++) {
      const pj = at(j);
      const area = Math.abs(
        (anchor.x - avgX) * (pj.y - anchor.y) - (anchor.x - pj.x) * (avgY - anchor.y)
      );
      if (area > maxArea) {
        maxArea = area;
        chosen = j;
      }
    }
    sampled.push(at(chosen));
    a = chosen;
  }

  sampled.push(at(n - 1));
  return sampled;
}

export class SeriesBuffer {
  private readonly cap: number;
  private readonly mode: 'append' | 'update';
  /** Raw points in x-order (append mode). */
  private readonly points: SeriesPoint[] = [];
  /** x → y, insertion-ordered (update mode). */
  private readonly keyed = new Map<number, number>();
  private budget: number;
  /** The configured `maxPoints` ceiling, or undefined when the width alone sets the budget (#341). */
  private readonly maxPoints: number | undefined;
  private range: SeriesRange | undefined;
  private dirtyFlag = true;
  /** Count of append-mode points ignored for arriving with an older x than the newest retained point. */
  private outOfOrderDropped = 0;
  /**
   * The x values currently held from a {@link seed} rather than observed live (#136). A seed belongs
   * to one epoch/scope, so the NEXT seed must be able to take the previous one's points back —
   * merging on top would leave a chart showing a restarted source's dropped samples, or a
   * re-pointed chart showing the previous instrument's past. An x drops out of this set the moment
   * a live push claims it: from then on it is an observation, not a backfill.
   */
  private seededX = new Set<number>();

  constructor(opts: SeriesBufferOptions) {
    this.cap = Math.max(1, Math.floor(opts.historyDepth));
    this.mode = opts.mode ?? 'append';
    // A non-finite maxPoints is no cap: NaN would otherwise survive every min() in setWindow.
    this.maxPoints =
      opts.maxPoints === undefined || !Number.isFinite(opts.maxPoints)
        ? undefined
        : Math.max(2, Math.floor(opts.maxPoints));
    this.budget = this.maxPoints ?? Math.max(2, this.cap);
  }

  /** Append/update a point (semantics per the buffer's mode). */
  push(x: number, y: number): void {
    if (this.mode === 'update') {
      if (!this.keyed.has(x) && this.keyed.size >= this.cap) {
        const oldest = this.keyed.keys().next().value;
        if (oldest !== undefined) {
          this.keyed.delete(oldest);
        }
      }
      this.keyed.set(x, y);
      this.seededX.delete(x);
    } else {
      const last = this.points[this.points.length - 1];
      if (last !== undefined && x === last.x) {
        // Same timestamp re-emitted → last-writer-wins: replace the last point's value in place.
        last.y = y;
        this.seededX.delete(x); // a live observation at this x: no longer the seed's to reclaim
      } else if (last !== undefined && x < last.x) {
        // OLDER timestamp. Append mode's contract is a monotonic time series (see the file header), so an
        // out-of-order point is out-of-contract. IGNORE it rather than overwrite the newest point:
        // overwriting destroyed the true latest value AND still regressed the axis (the very thing the old
        // `x <= last.x` guard's comment claimed to prevent), and LTTB downstream then preserved the stale
        // tail as the series' last point. Ignoring keeps the newest point and the ascending-x invariant
        // LTTB requires. The drop is COUNTED (never silent) — a nonzero count means the feed is delivering
        // out of order, which a live financial chart's owner should be able to see. Ordered insertion
        // (preserving the observation) is a different contract — mutable history/backfill — deferred to a
        // follow-up if a genuinely out-of-order-but-valid feed needs it (charts.md).
        this.outOfOrderDropped += 1;
        return; // no data changed → do NOT mark dirty
      } else {
        this.points.push({ x, y });
        this.seededX.delete(x); // a live observation at this x: no longer the seed's to reclaim
        // Lazy trim with 25% slack so steady-state appends stay amortized O(1).
        if (this.points.length > this.cap * 1.25) {
          this.points.splice(0, this.points.length - this.cap);
        }
      }
    }
    this.dirtyFlag = true;
  }

  pushMany(points: readonly SeriesPoint[]): void {
    for (const p of points) {
      this.push(p.x, p.y);
    }
  }

  /**
   * Install a batch of HISTORICAL points (a one-shot backfill, #136) — deliberately not `pushMany`.
   * `push` in append mode is the streaming contract: it drops any `x < last.x` and counts the drop
   * in {@link outOfOrderDrops}. Backfill is older than whatever is already here almost by
   * definition, so pushing it would discard the history AND light up a diagnostic that means
   * "an upstream feed is delivering out of order" — which would then be a lie.
   *
   * Merges by x with the points already retained, keeping the EXISTING value on a collision: a live
   * point is the authoritative observation for its instant, and a backfill row for the same instant
   * is at best a duplicate of it. Sorts ascending (the invariant LTTB requires) and trims to the
   * ring from the OLD end. Idempotent, and safe to call repeatedly — a re-seed after a re-snapshot
   * clear rebuilds the same series.
   */
  seed(points: readonly SeriesPoint[]): void {
    // An EMPTY seed is meaningful, not a no-op: it is how a consumer says "this scope/epoch has no
    // history", and the previously seeded points must go even so.
    if (points.length === 0 && this.seededX.size === 0) {
      return;
    }
    if (this.mode === 'update') {
      // Update mode is keyed by x already, so there is no ordering contract to violate — but seed
      // OWNERSHIP still has to hold, or this mode would quietly keep a superseded scope's points
      // while append mode reclaims them. No production path seeds an update-mode feed today (the
      // seriesKey fan-out is append mode); the primitive should not have two different contracts
      // waiting for one.
      for (const x of this.seededX) {
        this.keyed.delete(x);
      }
      this.seededX.clear();
      for (const p of points) {
        if (!this.keyed.has(p.x) && Number.isFinite(p.x) && Number.isFinite(p.y)) {
          this.push(p.x, p.y); // push evicts by the ring bound and clears any stale attribution
          if (this.keyed.has(p.x)) {
            this.seededX.add(p.x); // …so re-attribute only what actually survived
          }
        }
      }
      this.dirtyFlag = true;
      return;
    }
    // The LIVE points are everything not still attributed to the previous seed; anything that IS
    // belongs to an epoch or scope this seed supersedes, and is dropped.
    const liveX = new Set<number>();
    const merged = new Map<number, number>();
    for (const p of points) {
      if (Number.isFinite(p.x) && Number.isFinite(p.y)) {
        merged.set(p.x, p.y);
      }
    }
    for (const p of this.points) {
      if (!this.seededX.has(p.x)) {
        merged.set(p.x, p.y); // live wins on a collision
        liveX.add(p.x);
      }
    }
    const sorted = [...merged].sort((a, b) => a[0] - b[0]).map(([x, y]) => ({ x, y }));
    this.points.length = 0;
    this.points.push(...sorted.slice(Math.max(0, sorted.length - this.cap)));
    // An x is now the seed's iff it survived the trim and no live point claimed it.
    this.seededX = new Set(this.points.map((p) => p.x).filter((x) => !liveX.has(x)));
    this.dirtyFlag = true;
  }

  /** Drop all retained points (on re-snapshot / GAP — charts.md: no mixed-epoch series). */
  clear(): void {
    this.points.length = 0;
    this.keyed.clear();
    this.seededX.clear();
    this.dirtyFlag = true;
  }

  /**
   * Set the render budget from the panel's pixel width (≈ 2× width, charts.md downsampling handoff),
   * capped by `maxPoints` when the view sets one (T6: `min(maxPoints, 2 · width)`). It used to
   * replace `maxPoints` outright, so the option stopped applying at the first resize, which runs at
   * mount (#341). Marks the buffer dirty so the next `renderData` re-downsamples.
   *
   * <p>Deliberately does NOT touch the clip. It used to take an optional range and assign it
   * unconditionally, so a RESIZE — which never has one to pass — silently cleared the chart's active
   * range (#137). The clip has exactly one owner, {@link setClip}.
   */
  setWindow(widthPx: number): void {
    const byWidth = Math.max(2, Math.ceil(widthPx * 2));
    this.budget = this.maxPoints === undefined ? byWidth : Math.min(this.maxPoints, byWidth);
    this.dirtyFlag = true;
  }

  /**
   * Clip rendering to an inclusive x range — the chart's active RANGE (features/charts.md T22/#137),
   * separate from {@link setWindow}'s pixel budget so a resize and a range don't overwrite each
   * other. Raw retention is untouched: clearing the clip restores the whole retained series.
   *
   * <p>Clipping here rather than at the axis is the point (T23): the clip runs BEFORE LTTB, so a
   * short range over dense history downsamples the window rather than downsampling the whole
   * retention and then showing a slice of the result.
   *
   * <p>Idempotent by VALUE — an unchanged clip does not mark the buffer dirty. The chart re-applies
   * the same range on every flush, and a dirty buffer is what schedules a repaint; without this an
   * idle chart with a range would repaint forever and never pause while hidden.
   */
  setClip(range: SeriesRange | undefined): void {
    const current = this.range;
    if (
      range === undefined
        ? current === undefined
        : current !== undefined && current.min === range.min && current.max === range.max
    ) {
      return;
    }
    this.range = range;
    this.dirtyFlag = true;
  }

  /** The newest retained x, or undefined when empty — the chart anchors a trailing range on it. */
  newestX(): number | undefined {
    if (this.mode === 'update') {
      let max: number | undefined;
      for (const x of this.keyed.keys()) {
        if (max === undefined || x > max) {
          max = x;
        }
      }
      return max;
    }
    return this.points[this.points.length - 1]?.x;
  }

  /** True since the last `renderData` if points changed or the window moved. */
  get dirty(): boolean {
    return this.dirtyFlag;
  }

  /**
   * How many append-mode points this buffer has ignored for arriving out of order (an x older than the
   * newest retained point). Monotonic. Zero in the normal monotonic case; a nonzero value means the feed
   * is delivering out of order — surfaced here so the loss is observable rather than silent (a store-level
   * rollup exposes it to a future client metric; see {@link SeriesBuffer} docs).
   */
  get outOfOrderDrops(): number {
    return this.outOfOrderDropped;
  }

  /**
   * Number of raw points exposed to rendering (the logical retention, ≤ historyDepth). The append
   * ring keeps up to 25% slack internally for amortized trimming; that slack is not exposed here or
   * by {@link renderData}.
   */
  get rawLength(): number {
    return this.mode === 'update' ? this.keyed.size : Math.min(this.points.length, this.cap);
  }

  /** The current render budget: what {@link renderData} downsamples append-mode points to. */
  get renderBudget(): number {
    return this.budget;
  }

  /**
   * The RAW points a stack group aligns from (features/charts/line-bar-area.md T26, #280), sorted by
   * x: the retained points inside the clip, plus `carry`, the last retained point BEFORE the clip's
   * minimum — the value this series held when the window opens. Not {@link renderData}: that has
   * already dropped the carry-in to the clip and LTTB-thinned the rest, and aligning its output gives
   * a member its previous KEPT point where an exact retained sample existed. Sorted because an
   * update-mode buffer is a map in insertion order. Marks the buffer clean, as `renderData` does: the
   * flush consumes a stacked member through this instead.
   */
  alignPoints(): { points: SeriesPoint[]; carry?: SeriesPoint } {
    this.dirtyFlag = false;
    const raw =
      this.mode === 'update'
        ? Array.from(this.keyed, ([x, y]) => ({ x, y })).sort((a, b) => a.x - b.x)
        : this.points.slice(Math.max(0, this.points.length - this.cap));
    const r = this.range;
    if (r === undefined) {
      return { points: raw };
    }
    let carry: SeriesPoint | undefined;
    const points: SeriesPoint[] = [];
    for (const p of raw) {
      if (p.x < r.min) {
        carry = p;
      } else if (p.x <= r.max) {
        points.push(p);
      }
    }
    return carry !== undefined ? { points, carry } : { points };
  }

  /**
   * The render array for the current window: raw points clipped to the zoom range, then (append
   * mode) LTTB-downsampled to the budget. Marks the buffer clean.
   */
  renderData(): SeriesPoint[] {
    this.dirtyFlag = false;
    const raw =
      this.mode === 'update'
        ? Array.from(this.keyed, ([x, y]) => ({ x, y }))
        : this.points.slice(Math.max(0, this.points.length - this.cap));

    const r = this.range;
    const windowed = r === undefined ? raw : raw.filter((p) => p.x >= r.min && p.x <= r.max);

    if (this.mode === 'update' || windowed.length <= this.budget) {
      return windowed;
    }
    return lttb(windowed, this.budget);
  }
}
