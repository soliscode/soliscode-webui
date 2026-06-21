/**
 * PanelStore: the window-side row model for one subscription (data-layer, doc 14 task 7). It
 * applies decoded SNAPSHOT/DELTA batches into a keyed map (rows ordered by their server-assigned
 * index — the client never sorts) and coalesces updates onto a single animation frame so a burst of
 * deltas yields one render (L3 main-thread budget). Pure and host-agnostic; the rAF is injectable.
 */
import { SeriesBuffer } from './series-buffer.js';
import type { DecodedDelta, DecodedRow, FieldVal } from './status.js';

export interface PanelRow {
  key: string;
  index: number;
  fields: Record<string, FieldVal>;
}

/** A chart series bound to this store's rows (charts.md / data-layer.md §Series buffers). */
export interface SeriesBinding {
  /** Column whose value is the x coordinate (a timestamp for a time series). */
  xColumn: string;
  /** Column whose value is the y coordinate. */
  yColumn: string;
  /** Restrict to one row by key (one series drawn from a multi-key table). */
  keyFilter?: string;
  /** Append (monotonic time series) vs update (keyed/category) semantics (features/charts.md T5). */
  mode?: 'append' | 'update';
  /** Raw points retained per series (the ring bound; view config `historyDepth`). */
  depth: number;
  /** Max rendered points after LTTB downsampling (view config `maxPoints`). */
  maxPoints?: number;
}

/** Coerce a decoded field to a finite number (decimals arrive as number or numeric string), else undefined. */
function toNum(value: FieldVal | undefined): number | undefined {
  if (typeof value === 'number') {
    return Number.isFinite(value) ? value : undefined;
  }
  if (typeof value === 'string') {
    const n = Number(value);
    return Number.isFinite(n) ? n : undefined;
  }
  return undefined;
}

type Raf = (cb: () => void) => void;

const defaultRaf: Raf = (cb) => {
  if (typeof requestAnimationFrame === 'function') {
    requestAnimationFrame(() => {
      cb();
    });
  } else {
    setTimeout(cb, 16);
  }
};

export class PanelStore {
  private readonly byKey = new Map<string, PanelRow>();
  private readonly pending: DecodedDelta[] = [];
  private readonly listeners = new Set<() => void>();
  private readonly raf: Raf;
  private rowTotal = 0;
  private scheduled = false;

  constructor(raf: Raf = defaultRaf) {
    this.raf = raf;
  }

  /** Enqueue a decoded delta; applied and notified on the next animation frame (coalesced). */
  applyDelta(delta: DecodedDelta): void {
    this.pending.push(delta);
    this.schedule();
  }

  /** Enqueue a snapshot chunk (rows are full upserts at their indices). */
  applySnapshot(rows: DecodedRow[], totalRows: number): void {
    this.applyDelta({ upserts: rows, patches: [], deletes: [], moves: [], totalRows });
  }

  /** Apply all pending batches now and notify (also the rAF callback). */
  flush(): void {
    this.scheduled = false;
    if (this.pending.length === 0) {
      return;
    }
    for (const delta of this.pending) {
      this.apply(delta);
    }
    this.pending.length = 0;
    for (const cb of this.listeners) {
      cb();
    }
  }

  /** Visible rows ordered by their server-assigned index. */
  rows(): PanelRow[] {
    return [...this.byKey.values()].sort((a, b) => a.index - b.index);
  }

  total(): number {
    return this.rowTotal;
  }

  size(): number {
    return this.byKey.size;
  }

  onChange(cb: () => void): () => void {
    this.listeners.add(cb);
    return () => {
      this.listeners.delete(cb);
    };
  }

  /**
   * A per-series buffer fed from this store's row deltas (charts.md). On each post-flush notify, the
   * bound row's x/y columns are pushed: `append` accumulates a time series (the SeriesBuffer dedups
   * a same/earlier x), `update` replaces the value per x (one point per key). The feed stops on
   * {@link dispose}.
   */
  series(binding: SeriesBinding): SeriesBuffer {
    const buffer = new SeriesBuffer({
      historyDepth: binding.depth,
      mode: binding.mode,
      maxPoints: binding.maxPoints,
    });
    const pump = (row: PanelRow): void => {
      const x = toNum(row.fields[binding.xColumn]);
      const y = toNum(row.fields[binding.yColumn]);
      if (x !== undefined && y !== undefined) {
        buffer.push(x, y);
      }
    };
    const feed = (): void => {
      if (binding.keyFilter !== undefined) {
        const row = this.byKey.get(binding.keyFilter);
        if (row !== undefined) {
          pump(row);
        }
      } else {
        for (const row of this.byKey.values()) {
          pump(row);
        }
      }
    };
    feed(); // seed from the rows already present
    this.onChange(feed);
    return buffer;
  }

  /** Stop all listeners/feeds (charts/grids call this on unmount). */
  dispose(): void {
    this.listeners.clear();
  }

  private schedule(): void {
    if (this.scheduled) {
      return;
    }
    this.scheduled = true;
    this.raf(() => {
      this.flush();
    });
  }

  private apply(delta: DecodedDelta): void {
    for (const row of delta.upserts) {
      this.byKey.set(row.key, { key: row.key, index: row.index, fields: { ...row.fields } });
    }
    for (const row of delta.patches) {
      const existing = this.byKey.get(row.key);
      // A patch carries only changed fields. A patch for a key we don't have signals a missed
      // upsert (a gap) — drop it rather than render a permanently partial row; v1 has no gap
      // recovery, and the server only patches keys it has already sent as upserts.
      if (existing) {
        existing.index = row.index;
        Object.assign(existing.fields, row.fields);
      }
    }
    for (const ref of delta.deletes) {
      this.byKey.delete(ref.key);
    }
    for (const move of delta.moves) {
      const existing = this.byKey.get(move.key);
      if (existing) {
        existing.index = move.toIndex;
      }
    }
    this.rowTotal = delta.totalRows;
  }
}
