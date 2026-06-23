import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { ConnStatus } from './status.js';
import {
  createTelemetryCollector,
  type TelemetryCollectorOptions,
  type TelemetrySink,
} from './telemetry.js';

/** A fake sink that records metric calls and lets the test drive status transitions. */
function fakeSink(): {
  sink: TelemetrySink;
  metrics: { name: string; value: number }[];
  setStatus: (s: ConnStatus) => void;
} {
  const metrics: { name: string; value: number }[] = [];
  const listeners = new Set<(s: ConnStatus) => void>();
  let current: ConnStatus = { state: 'connecting' };
  const sink: TelemetrySink = {
    onStatus(cb) {
      listeners.add(cb);
      cb(current); // replay current, like the real client
      return () => listeners.delete(cb);
    },
    recordMetric(name, value) {
      metrics.push({ name, value });
    },
  };
  const setStatus = (s: ConnStatus): void => {
    current = s;
    for (const cb of listeners) {
      cb(s);
    }
  };
  return { sink, metrics, setStatus };
}

/** A controllable PerformanceObserver: the test pushes synthetic entry batches. */
class FakeObserver {
  static instances: FakeObserver[] = [];
  static throwOnTypes: string[] = [];
  observedTypes: string[] = [];
  disconnected = false;

  constructor(private readonly cb: (list: { getEntries: () => unknown[] }) => void) {
    FakeObserver.instances.push(this);
  }

  observe(init: { type: string }): void {
    if (FakeObserver.throwOnTypes.includes(init.type)) {
      throw new Error(`unsupported: ${init.type}`);
    }
    this.observedTypes.push(init.type);
  }

  disconnect(): void {
    this.disconnected = true;
  }

  /** Test driver: deliver N long-frame entries. */
  push(count: number): void {
    this.cb({ getEntries: () => Array.from({ length: count }, () => ({})) });
  }
}

function collector(overrides: Partial<TelemetryCollectorOptions> = {}) {
  const { sink, metrics, setStatus } = fakeSink();
  let nowMs = 0;
  const options: TelemetryCollectorOptions = {
    flushIntervalMs: 1000,
    performanceObserver: FakeObserver as unknown as typeof PerformanceObserver,
    now: () => nowMs,
    ...overrides,
  };
  const dispose = createTelemetryCollector(sink, options);
  return {
    metrics,
    setStatus,
    dispose,
    setNow: (ms: number) => {
      nowMs = ms;
    },
  };
}

describe('createTelemetryCollector', () => {
  beforeEach(() => {
    FakeObserver.instances = [];
    FakeObserver.throwOnTypes = [];
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('counts long animation frames and flushes one client.long_frames sample per tick', () => {
    const c = collector();
    const obs = FakeObserver.instances[0];
    expect(obs?.observedTypes).toEqual(['long-animation-frame']);

    obs?.push(2);
    obs?.push(1);
    expect(c.metrics).toHaveLength(0); // accumulated, not yet flushed

    vi.advanceTimersByTime(1000);
    expect(c.metrics).toEqual([{ name: 'client.long_frames', value: 3 }]);

    // The counter resets after a flush — an idle tick emits nothing.
    vi.advanceTimersByTime(1000);
    expect(c.metrics).toHaveLength(1);
    c.dispose();
  });

  it('falls back to longtask when LoAF is unsupported', () => {
    FakeObserver.throwOnTypes = ['long-animation-frame'];
    const c = collector();
    const obs = FakeObserver.instances[0];
    expect(obs?.observedTypes).toEqual(['longtask']);
    obs?.push(1);
    vi.advanceTimersByTime(1000);
    expect(c.metrics).toEqual([{ name: 'client.long_frames', value: 1 }]);
    c.dispose();
  });

  it('skips LoAF entirely (no observer) when neither entry type is supported', () => {
    FakeObserver.throwOnTypes = ['long-animation-frame', 'longtask'];
    const c = collector();
    expect(FakeObserver.instances[0]?.disconnected).toBe(true);
    vi.advanceTimersByTime(2000);
    expect(c.metrics).toHaveLength(0);
    c.dispose();
  });

  it('records reconnects + resume_duration on a drop→reconnect, but not the first connect', () => {
    const c = collector();
    c.setStatus({ state: 'connected', sessionId: 's1' }); // initial connect — NOT a reconnect
    expect(c.metrics).toHaveLength(0);

    c.setNow(1000);
    c.setStatus({ state: 'disconnected' });
    c.setNow(1250);
    c.setStatus({ state: 'connecting' }); // intermediate — ignored, disconnectedAt survives
    c.setNow(1400);
    c.setStatus({ state: 'connected', sessionId: 's1', resumed: true });

    expect(c.metrics).toEqual([
      { name: 'client.ws.reconnects', value: 1 },
      { name: 'client.resume_duration', value: 400 }, // 1400 − 1000
    ]);
    c.dispose();
  });

  it('samples panel + row gauges from the provider each tick', () => {
    let panels = 2;
    let rows = 50;
    const c = collector({ gauges: () => ({ panelCount: panels, rowCount: rows }) });
    vi.advanceTimersByTime(1000);
    expect(c.metrics).toEqual([
      { name: 'client.panel_count', value: 2 },
      { name: 'client.row_count', value: 50 },
    ]);

    panels = 3;
    rows = 70;
    vi.advanceTimersByTime(1000);
    expect(c.metrics.slice(2)).toEqual([
      { name: 'client.panel_count', value: 3 },
      { name: 'client.row_count', value: 70 },
    ]);
    c.dispose();
  });

  it('omits client.row_count when the gauges provider leaves rowCount undefined', () => {
    const c = collector({ gauges: () => ({ panelCount: 2 }) });
    vi.advanceTimersByTime(1000);
    expect(c.metrics).toEqual([{ name: 'client.panel_count', value: 2 }]);
    c.dispose();
  });

  it('dispose stops the timer, the observer, and the status subscription', () => {
    const c = collector({ gauges: () => ({ panelCount: 1, rowCount: 1 }) });
    const obs = FakeObserver.instances[0];
    c.dispose();
    expect(obs?.disconnected).toBe(true);

    // No further samples after disposal.
    vi.advanceTimersByTime(5000);
    c.setStatus({ state: 'disconnected' });
    c.setStatus({ state: 'connected', sessionId: 's' });
    expect(c.metrics).toHaveLength(0);
  });
});
