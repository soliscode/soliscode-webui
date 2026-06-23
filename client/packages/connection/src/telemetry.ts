import type { ConnStatus } from './status.js';

/**
 * The slice of {@link ConnectionClient} the collector needs. Narrowed so the collector unit-tests
 * against a tiny fake rather than a full worker-backed client, and so callers can fan it out.
 */
export interface TelemetrySink {
  onStatus(cb: (s: ConnStatus) => void): () => void;
  recordMetric(name: string, value: number, tags?: Record<string, string>): void;
}

/** A periodic snapshot of window-wide counts (sampled once per flush tick). */
export interface TelemetryGauges {
  /** Open panels across this window's workspace. */
  panelCount: number;
  /**
   * Total windowed rows held across all of this window's subscriptions. Optional: omit it when the
   * window has no row-count source wired (the server's authoritative {@code swp.subscriptions.rows}
   * gauge already covers row capacity per session). When omitted, no {@code client.row_count} sample
   * is emitted (rather than a misleading 0).
   */
  rowCount?: number;
}

export interface TelemetryCollectorOptions {
  /**
   * Provider for the periodic gauges ({@code client.panel_count} / {@code client.row_count}); sampled
   * once per flush tick. Omit to skip the gauges (e.g. before the workspace store exists).
   */
  gauges?: () => TelemetryGauges;
  /**
   * Period for this collector's gauge sample + long-frame-count flush (default 10 000 ms). Note this
   * is the WINDOW-side sampling cadence and is deliberately coarser than — and independent of — the
   * worker's 1 Hz CLIENT_METRICS frame flush: gauges (panel/row counts) don't need per-second
   * resolution, and each `recordMetric` is already coalesced into ≤ 1 frame/s by the worker.
   */
  flushIntervalMs?: number;
  /** Injectable timer fns (default the globals) — tests drive them with fake timers. */
  setIntervalFn?: typeof setInterval;
  clearIntervalFn?: typeof clearInterval;
  /**
   * Injectable {@code PerformanceObserver} ctor (default {@code globalThis.PerformanceObserver}). When
   * absent (or the entry type is unsupported), Long-Animation-Frame capture is silently skipped.
   */
  performanceObserver?: typeof PerformanceObserver;
  /** Epoch-millis clock for resume-duration timing (default {@code Date.now}). */
  now?: () => number;
}

/**
 * Window-side telemetry collector (doc 10 §Client). It observes Long Animation Frames + connection
 * transitions and ships coarse health samples through {@link TelemetrySink.recordMetric}; the worker
 * batches those into CLIENT_METRICS frames at ≤ 1 Hz (lowest-priority lane). Returns a disposer that
 * tears down the observer, the flush timer, and the status subscription.
 *
 * <p>Captured now: {@code client.long_frames} (LoAF count), {@code client.ws.reconnects},
 * {@code client.resume_duration}, {@code client.panel_count}, {@code client.row_count}. Deferred to
 * later M6.24/M7 work (the full catalog lives in the server's {@code AuditGateway}): freshness,
 * apply/input latency, memory_estimate, link.* — these need apply-loop / input / linking hooks that
 * don't exist yet.
 */
export function createTelemetryCollector(
  sink: TelemetrySink,
  options: TelemetryCollectorOptions = {}
): () => void {
  const flushMs = options.flushIntervalMs ?? 10_000;
  const setIntervalFn = options.setIntervalFn ?? setInterval;
  const clearIntervalFn = options.clearIntervalFn ?? clearInterval;
  const now = options.now ?? (() => Date.now());
  const ObsCtor =
    options.performanceObserver ??
    (typeof PerformanceObserver !== 'undefined' ? PerformanceObserver : undefined);

  let longFrames = 0; // accumulated since the last flush; one COUNTER increment per flush
  let disconnectedAt: number | undefined; // set on a drop; cleared (→ resume_duration) on reconnect

  // ── Long Animation Frames (responsiveness proxy) ──────────────────────────────────────────────
  let observer: PerformanceObserver | undefined;
  if (ObsCtor !== undefined) {
    observer = new ObsCtor((list) => {
      longFrames += list.getEntries().length;
    });
    // Prefer LoAF; fall back to the older longtask API; if neither is supported, drop the observer.
    const observed =
      tryObserve(observer, 'long-animation-frame') || tryObserve(observer, 'longtask');
    if (!observed) {
      observer.disconnect();
      observer = undefined;
    }
  }

  // ── Connection transitions (reconnect count + resume duration) ────────────────────────────────
  // onStatus replays the current status synchronously; the first 'connected' is the initial connect
  // (disconnectedAt undefined ⇒ not counted as a reconnect). 'connecting' between a drop and a
  // reconnect is ignored, so disconnectedAt survives the gap. Both metrics count EVERY drop→reconnect
  // — a true RESUMED and a fresh-session WELCOME alike — since resume_duration measures the
  // user-perceived outage gap regardless of whether the server honoured resume.
  const offStatus = sink.onStatus((s) => {
    if (s.state === 'disconnected') {
      disconnectedAt ??= now();
    } else if (s.state === 'connected' && disconnectedAt !== undefined) {
      sink.recordMetric('client.ws.reconnects', 1);
      sink.recordMetric('client.resume_duration', Math.max(0, now() - disconnectedAt));
      disconnectedAt = undefined;
    }
  });

  // ── Periodic flush (long-frame count + gauges) ────────────────────────────────────────────────
  const flush = (): void => {
    if (longFrames > 0) {
      sink.recordMetric('client.long_frames', longFrames);
      longFrames = 0;
    }
    if (options.gauges !== undefined) {
      const g = options.gauges();
      sink.recordMetric('client.panel_count', g.panelCount);
      if (g.rowCount !== undefined) {
        sink.recordMetric('client.row_count', g.rowCount);
      }
    }
  };
  const timer = setIntervalFn(flush, flushMs);

  return () => {
    clearIntervalFn(timer);
    observer?.disconnect();
    offStatus();
  };
}

/** observe() throws on an unsupported entry type; treat that as "not observed" rather than fatal. */
function tryObserve(observer: PerformanceObserver, type: string): boolean {
  try {
    observer.observe({ type, buffered: true });
    return true;
  } catch {
    return false;
  }
}
