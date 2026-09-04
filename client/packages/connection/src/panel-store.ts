/**
 * PanelStore: the window-side row model for one subscription (data-layer, doc 14 task 7). It
 * applies decoded SNAPSHOT/DELTA batches into a keyed map (rows ordered by their server-assigned
 * index — the client never sorts) and coalesces updates onto a single animation frame so a burst of
 * deltas yields one render (L3 main-thread budget). Pure and host-agnostic; the rAF is injectable.
 */
import { onNextFrame } from './frame-wakeup.js';
import type { Raf } from './frame-scheduler.js';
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
  /**
   * x is a wire `timestamp` (epoch MICROS) feeding a millis-based time axis: divide by 1000
   * (#111). NOTE for future zoom clipping: a SeriesBuffer x-range (setWindow's `range`) must
   * then be expressed in CONVERTED (millis) units, never raw row micros.
   */
  xMicrosToMillis?: boolean;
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

const defaultRaf: Raf = (cb) => {
  if (typeof requestAnimationFrame === 'function') {
    requestAnimationFrame(() => {
      cb();
    });
  } else {
    setTimeout(cb, 16);
  }
};

/** Keep-alive flush cadence for a hidden panel (data-layer.md: "1 Hz keep-alive only"). */
const KEEP_ALIVE_MS = 1000;

/**
 * The store's data-epoch health (data-layer.md §rAF flush scheduler / failure modes): `live` normally,
 * `gap_recovering` between a gap re-snapshot being armed and the atomic swap to the new epoch. (Server
 * source health — STALE/ERROR — is a separate axis carried by `SubscriptionChannel.onStatus`.)
 */
export type PanelStoreStatus = 'live' | 'gap_recovering';

export class PanelStore {
  private readonly byKey = new Map<string, PanelRow>();
  private readonly pending: DecodedDelta[] = [];
  private readonly listeners = new Set<() => void>();
  private readonly statusListeners = new Set<() => void>();
  /** Live series buffers (charts) — cleared on a re-snapshot swap so no points cross the epoch boundary. */
  private readonly buffers = new Set<SeriesBuffer>();
  /** Out-of-order drops from buffers no longer live (evicted / disposed), so the rollup stays monotonic. */
  private outOfOrderDropsClosed = 0;
  private readonly raf: Raf;
  private rowTotal = 0;
  private scheduled = false;
  /** Cancels the pending frame/timer pair, so a disposed or re-armed store has exactly one wake-up. */
  private cancelWake: (() => void) | undefined;
  /** True from a gap re-snapshot being armed until the swap completes (status `gap_recovering`). */
  private recovering = false;
  /** True once the re-snapshot is confirmed (SUBSCRIBED echo): the next flush clears + swaps the epoch. */
  private resetPending = false;
  /** True when a link `resubscribe` repoint asked to drop the prior scope's rows + series points on the
   *  next flush — the same atomic clear as a re-snapshot, but WITHOUT the `gap_recovering` status (a
   *  deliberate, healthy re-scope, not a connection gap; issue #58 item 4). */
  private repointPending = false;
  /** When true, coalesce flushes at ~1 Hz instead of per-frame (a hidden keep-alive panel). */
  private keepAlive = false;
  private keepAliveTimer: ReturnType<typeof setTimeout> | undefined;

  constructor(raf: Raf = defaultRaf) {
    this.raf = raf;
  }

  /** Enqueue a decoded delta; applied and notified on the next animation frame (coalesced). */
  applyDelta(delta: DecodedDelta): void {
    this.pending.push(delta);
    this.schedule();
  }

  /**
   * Enqueue a snapshot chunk (rows are full upserts at their indices). Like any batch it rides the
   * scheduler, so under keep-alive a snapshot enqueued while hidden applies on the next ~1 Hz tick.
   */
  applySnapshot(rows: DecodedRow[], totalRows: number): void {
    this.applyDelta({ upserts: rows, patches: [], deletes: [], moves: [], totalRows });
  }

  /** Apply all pending batches now and notify (also the rAF callback). */
  flush(): void {
    this.scheduled = false;
    this.cancelWake?.();
    this.cancelWake = undefined;
    // Nothing to do unless there are pending deltas OR a committed re-snapshot swap / repoint clear to
    // perform (the latter two must run even with no new rows — an empty re-snapshot still has to drop the
    // stale epoch, and a repoint clear drops the prior scope even before the new rows arrive).
    if (this.pending.length === 0 && !this.resetPending && !this.repointPending) {
      return;
    }
    // Atomic epoch swap / repoint clear: drop the old rows + series points FIRST, then apply the new
    // deltas, all before notifying — so listeners (grid render, chart feeds) never observe an empty or
    // mixed-epoch state, only old (last frame) → new (this frame). Buffer clear is store-driven (not a
    // consumer's job) so it precedes the feed listeners that re-push from the rebuilt rows. A gap
    // re-snapshot additionally clears the `gap_recovering` status; a repoint is a healthy re-scope, so it
    // shares the clear but leaves the status untouched.
    const swapped = this.resetPending;
    if (swapped || this.repointPending) {
      this.byKey.clear();
      this.rowTotal = 0; // the new epoch starts empty; pending deltas (if any) set the new total below
      for (const buffer of this.buffers) {
        buffer.clear();
      }
      this.resetPending = false;
      this.repointPending = false;
      if (swapped) {
        this.recovering = false;
      }
    }
    for (const delta of this.pending) {
      this.apply(delta);
    }
    this.pending.length = 0;
    for (const cb of this.listeners) {
      cb();
    }
    if (swapped) {
      this.notifyStatus();
    }
  }

  /** The store's data-epoch status (data-layer.md): `gap_recovering` while a re-snapshot is in flight. */
  status(): PanelStoreStatus {
    return this.recovering ? 'gap_recovering' : 'live';
  }

  /** Observe data-epoch status changes (enter/leave `gap_recovering`). */
  onStatusChange(cb: () => void): () => void {
    this.statusListeners.add(cb);
    return () => {
      this.statusListeners.delete(cb);
    };
  }

  /**
   * Store-LIFETIME total of append-mode points ignored for arriving out of order across all of this
   * store's series buffers, live and already-evicted (charts.md). Monotonic — a buffer's count is folded
   * into {@link outOfOrderDropsClosed} when it is disposed/evicted or on store dispose, so a config-change
   * readopt (which disposes the store's buffers) does not reset it. Normally zero; a nonzero, growing
   * value means an upstream feed is delivering a series non-monotonically. The natural aggregation point
   * for a future `client.chart.*` metric — the loss is counted here rather than dropped silently.
   */
  outOfOrderDrops(): number {
    let total = this.outOfOrderDropsClosed;
    for (const buffer of this.buffers) {
      total += buffer.outOfOrderDrops;
    }
    return total;
  }

  /**
   * ARM a gap re-snapshot (data-layer.md failure modes): the worker is re-SUBSCRIBING this stream after
   * a gap / non-resumed reconnect. Drop any unflushed pre-gap deltas (they're stale-epoch) and enter
   * `gap_recovering` — but keep the current rows rendered (no flush scheduled here). The swap is deferred
   * to {@link commitResnapshot} so a stale already-scheduled flush can't blank the panel early.
   */
  beginResnapshot(): void {
    this.pending.length = 0;
    // Cancel any armed-but-unflushed swap: if a SECOND gap arrives before the first's swap runs, the
    // first epoch is stale too, so don't let its committed swap fire — wait for THIS gap's commit echo.
    // (Without this, two re-snapshots inside one frame would swap the first epoch then ignore the second.)
    this.resetPending = false;
    if (!this.recovering) {
      this.recovering = true;
      this.notifyStatus();
    }
  }

  /**
   * COMMIT the armed re-snapshot (call on the re-SUBSCRIBED echo): schedule the atomic swap so it runs on
   * the next flush even if the new snapshot is empty (no deltas) — otherwise an empty re-snapshot would
   * strand the panel in `gap_recovering` showing stale rows forever (a silent-staleness defect, L9). A
   * no-op unless a re-snapshot is armed (so an ordinary SUBSCRIBED echo — e.g. after a resort — is ignored).
   */
  commitResnapshot(): void {
    if (!this.recovering || this.resetPending) {
      return;
    }
    this.resetPending = true;
    this.schedule();
  }

  /**
   * Drop the current scope's rows + chart series points on the next flush — for a panel-linking
   * `resubscribe` **repoint** (ADR-0016), which re-scopes the subscription to a new instrument. Unlike a
   * single-key {@link SeriesKeyController} fan-out (which evicts departed keys on reconcile), a
   * single-series chart accumulates one static feed by x with no per-key eviction, so the prior
   * instrument's points would otherwise bleed into the new one (issue #58 item 4). This reuses the atomic
   * clear of a re-snapshot but is a **healthy re-scope**, so it does NOT enter `gap_recovering`. Idempotent
   * within a frame; the incoming filter deltas repopulate the new scope.
   *
   * Like {@link beginResnapshot}, this drops any queued-but-unflushed deltas: at repoint time they are all
   * OLD-scope (the caller repoints before the new filter's rows can arrive), so leaving them would let the
   * flush clear the epoch and then immediately re-seed it with stale rows/points.
   */
  repoint(): void {
    this.pending.length = 0;
    this.repointPending = true;
    this.schedule();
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
   * a same/earlier x), `update` replaces the value per x (one point per key). Returns the buffer plus a
   * `dispose` that stops just this feed (so a fan-out can evict a single series — issue #22); the whole
   * store's feeds also stop on {@link PanelStore.dispose}.
   */
  series(binding: SeriesBinding): { buffer: SeriesBuffer; dispose: () => void } {
    const buffer = new SeriesBuffer({
      historyDepth: binding.depth,
      mode: binding.mode,
      maxPoints: binding.maxPoints,
    });
    const pump = (row: PanelRow): void => {
      const raw = toNum(row.fields[binding.xColumn]);
      const x = raw !== undefined && binding.xMicrosToMillis === true ? raw / 1000 : raw;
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
    const off = this.onChange(feed);
    this.buffers.add(buffer); // tracked so a re-snapshot swap clears it (no mixed-epoch series)
    return {
      buffer,
      dispose: () => {
        off();
        // Fold the count only when THIS call removes the buffer from the live set, so it is folded
        // exactly once whether the per-feed dispose or store dispose() gets there first (no double-count).
        if (this.buffers.delete(buffer)) {
          this.outOfOrderDropsClosed += buffer.outOfOrderDrops;
        }
      },
    };
  }

  /**
   * Throttle to keep-alive cadence when the panel is hidden (data-layer.md): while enabled, pending
   * deltas coalesce at ~1 Hz instead of per animation frame, so a hidden keep-alive panel (e.g. a chart
   * that pauses painting, charts.md) does far less work. Switching back to visible flushes any pending
   * batch immediately so listeners see the latest at once, then resumes the per-frame cadence.
   *
   * (This is the per-store realization of the spec's 1 Hz keep-alive: while hidden the store schedules
   * its own ~1 Hz timer and never enqueues to the shared per-window `FrameScheduler`, so that scheduler
   * only ever drives — and cohort-degrades — visible panels.)
   */
  setKeepAlive(enabled: boolean): void {
    if (enabled === this.keepAlive) {
      return;
    }
    this.keepAlive = enabled;
    if (!enabled && this.keepAliveTimer !== undefined) {
      // Becoming visible with a slow flush in flight: drop it and flush now (clear timer before flush,
      // so flush's `scheduled = false` isn't re-set by a racing timer callback).
      clearTimeout(this.keepAliveTimer);
      this.keepAliveTimer = undefined;
      this.flush();
    }
  }

  /**
   * Detach all consumers and return the store to a clean, REUSABLE state.
   *
   * <p>Not just an unmount teardown: `SolisChart` disposes then re-subscribes the SAME store on every
   * additive readopt (a config change — new series/axis/colours), so dispose() must leave the store
   * schedulable again — a leftover `scheduled = true` made `schedule()` a permanent no-op, and a leftover
   * `keepAlive = true` made the re-init's `setKeepAlive(true)` early-return on the stale value, so a chart
   * hidden across the readopt froze forever (#79).
   *
   * <p>It deliberately does NOT drain pending work into `byKey`. Draining would bypass the series feed
   * pumps (the `onChange` listeners cleared here), which is where append-mode ordering lives (an older-x
   * point is ignored, #80) — so a pending older-x patch drained straight into `byKey` would regress a
   * re-seeded append series and go uncounted. Pending is left intact instead and RE-ARMED: with work
   * still armed, {@link schedule} arms a fresh timer/rAF, so a reused store always flushes it. Because
   * the reschedule is async, it runs AFTER a readopt has synchronously re-subscribed — so the batch flows
   * through the rebuilt pump (correctly ordered, #80), not around it. Re-arming (rather than only
   * resetting the flags) closes the gap where a hidden readopt on a quiet feed would otherwise strand a
   * pending batch or an armed epoch swap until an indefinitely-delayed next delta. A stale
   * `scheduled = true` with no live timer (the old freeze) can't occur: `scheduled` is reset first, then
   * re-armed only alongside a live timer/rAF.
   */
  dispose(): void {
    if (this.keepAliveTimer !== undefined) {
      clearTimeout(this.keepAliveTimer);
      this.keepAliveTimer = undefined;
    }
    // Fold the live buffers' out-of-order counts into the store-lifetime total before dropping them, so
    // the rollup below survives dispose/readopt rather than resetting to zero on every config change.
    for (const buffer of this.buffers) {
      this.outOfOrderDropsClosed += buffer.outOfOrderDrops;
    }
    this.listeners.clear();
    this.statusListeners.clear();
    this.buffers.clear();
    // Cancel BEFORE clearing the latch and re-arming below: an armed wake left alive would fire into
    // the reused store and cancel whatever `cancelWake` held by then — which is the NEW wake — so the
    // "exactly one wake-up" invariant would hold in name only (review).
    this.cancelWake?.();
    this.cancelWake = undefined;
    this.scheduled = false;
    // keepAlive is left as-is so the re-arm uses the correct cadence (the keep-alive timer while hidden —
    // which fires even in a backgrounded tab — vs the rAF while visible), and so the readopt's own
    // setKeepAlive() call reconciles it. schedule() then re-arms only when work is actually pending.
    if (this.hasPendingWork()) {
      this.schedule();
    }
  }

  /** Whether any work is armed for the next flush: buffered deltas, or a committed re-snapshot / repoint. */
  private hasPendingWork(): boolean {
    return this.pending.length > 0 || this.resetPending || this.repointPending;
  }

  private notifyStatus(): void {
    for (const cb of this.statusListeners) {
      cb();
    }
  }

  private schedule(): void {
    if (this.scheduled) {
      return;
    }
    this.scheduled = true;
    if (this.keepAlive) {
      this.keepAliveTimer = setTimeout(() => {
        this.keepAliveTimer = undefined;
        this.flush();
      }, KEEP_ALIVE_MS);
    } else {
      // A frame OR a timer (#130/#168). `scheduled` is cleared by the flush, so a frame that never
      // arrives leaves this store latched and every later `schedule()` a no-op — the same freeze #79
      // fixed for the readopt path, arriving by a different door. The keep-alive branch above already
      // rides a timer, which is why a HIDDEN chart never had this exposure and a visible one did.
      this.cancelWake = onNextFrame(this.raf, () => {
        this.flush();
      });
    }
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
