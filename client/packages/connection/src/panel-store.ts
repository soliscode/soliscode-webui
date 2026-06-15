/**
 * PanelStore: the window-side row model for one subscription (data-layer, doc 14 task 7). It
 * applies decoded SNAPSHOT/DELTA batches into a keyed map (rows ordered by their server-assigned
 * index — the client never sorts) and coalesces updates onto a single animation frame so a burst of
 * deltas yields one render (L3 main-thread budget). Pure and host-agnostic; the rAF is injectable.
 */
import type { DecodedDelta, DecodedRow, FieldVal } from './status.js';

export interface PanelRow {
  key: string;
  index: number;
  fields: Record<string, FieldVal>;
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
