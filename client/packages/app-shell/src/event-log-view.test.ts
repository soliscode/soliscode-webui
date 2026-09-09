/**
 * The framework panel-event log (ADR-0032 §5, #176 slice 4).
 *
 * The properties pinned here are the ones that would otherwise be discovered by a developer who
 * trusted the panel: an event that replaces the previous one instead of following it, a key shown in
 * its server-internal encoding, a buffer that grows without bound behind a hidden tab, and a log that
 * survives boot and then disappears on the first metadata refresh.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';

import type { Context } from '@soliscode/connection';

import {
  EVENT_LOG_PANEL_ID,
  EVENT_LOG_VIEW_TYPE,
  EventLogBuffer,
  eventLogPanel,
  eventLogRow,
  mountEventLogView,
  mountsEventLog,
  withEventLog,
} from './event-log-view.js';
import type { LinkCoordinator } from './link-coordinator.js';
import type { AppModel, PanelModel } from './interpreter.js';

/** A panel event as slice 2 puts it on the bus. */
const event = (over: Record<string, unknown> = {}): Context => ({
  type: 'chrome.panel.selection',
  origin: { panelId: 'panel.watchlist', viewId: 'view0', tableRef: 'prices' },
  row: { key: 'AAPL', fields: { symbol: 'AAPL' } },
  at: Date.UTC(2026, 0, 1),
  ...over,
});

const titles = (id: string): string | undefined =>
  id === 'panel.watchlist' ? 'Watchlist' : undefined;

describe('eventLogRow', () => {
  it('renders row.fields, NOT the server-internal key encoding', () => {
    // The case ADR-0032 §2 exists for: an aggregate's composite key renders as `s6:Energy`, and the
    // SQL plugin uses a different delimiter entirely. Showing it would tell the reader the encoding
    // rather than the fact — the whole reason the emitter pairs the declared key columns with their
    // values.
    const row = eventLogRow(
      event({ row: { key: 's6:Energy', fields: { sector: 'Energy' } } }),
      'i-src',
      0,
      titles
    );
    expect(row.fields['row']).toBe('sector=Energy');
    expect(String(row.fields['row'])).not.toContain('s6:');
  });

  it('renders every key column, in order', () => {
    const row = eventLogRow(
      event({ row: { key: 'x', fields: { venue: 'XNAS', symbol: 'AAPL' } } }),
      'i-src',
      0,
      titles
    );
    expect(row.fields['row']).toBe('venue=XNAS, symbol=AAPL');
  });

  it('falls back to the key only when there are no fields to read', () => {
    // A payload with no fields still has to say something. The key is the FALLBACK, never the
    // display — asserted in both directions so "always shows the key" cannot pass.
    const row = eventLogRow(event({ row: { key: 's6:Energy', fields: {} } }), 'i-src', 0, titles);
    expect(row.fields['row']).toBe('s6:Energy');
  });

  it('names the source panel by TITLE, and by id when the model does not know it', () => {
    expect(eventLogRow(event(), 'i-src', 0, titles).fields['source']).toBe('Watchlist');
    const foreign = event({ origin: { panelId: 'panel.gone', viewId: 'v', tableRef: 't' } });
    expect(eventLogRow(foreign, 'i-src', 0, titles).fields['source']).toBe('panel.gone');
  });

  it('keys each row by SEQUENCE, so the same row clicked twice is two events', () => {
    // The event-vs-state distinction, at the log's own altitude. A key derived from the payload
    // would make the second click REPLACE the first in the grid — the repeat is the point.
    const a = eventLogRow(event(), 'i-src', 0, titles);
    const b = eventLogRow(event(), 'i-src', 1, titles);
    expect(a.key).not.toBe(b.key);
  });

  it('renders an ORDINARY context too — the declared broadcast, beside the framework event', () => {
    // Not a tolerated edge case: the log lists everything on the panel's channel, because seeing the
    // declared `fdc3.instrument` land beside the framework event is what separates "the source never
    // emitted" from "the sink's reaction did not match". A row that rendered blank would collapse
    // the two back together.
    const row = eventLogRow(
      { type: 'fdc3.instrument', id: { ticker: 'AAPL' } },
      'i-src',
      0,
      titles
    );
    expect(row.fields['type']).toBe('fdc3.instrument');
    expect(row.fields['row']).toBe('id.ticker=AAPL');
  });

  it('stamps RECEIPT time when the payload carries no clock of its own', () => {
    // An ordinary context has no `at`. A blank cell on half the rows would order nothing, which is
    // the one thing the column is for.
    //
    // The expectation is DERIVED from the supplied timestamp rather than matched against a shape:
    // a `/\d\d:\d\d:\d\d\.\d\d\d/` regex passes just as well when `receivedAt` is ignored and the
    // formatter falls back to `Date.now()`. Local-time getters, so this holds in any timezone.
    const received = Date.UTC(2026, 0, 1, 12, 34, 56) + 789;
    const clock = new Date(received);
    const pad = (n: number, width = 2): string => String(n).padStart(width, '0');
    const noClock = eventLogRow(
      { type: 'fdc3.instrument', id: { ticker: 'AAPL' } },
      'i-src',
      0,
      titles,
      received
    );
    expect(noClock.fields['at']).toBe(
      `${pad(clock.getHours())}:${pad(clock.getMinutes())}:${pad(clock.getSeconds())}.789`
    );
  });

  it('prefers the emitter clock over receipt when the payload HAS one', () => {
    // Both directions, so "always uses receipt" cannot pass either. A panel event's `at` is the
    // emitter's, and it is the more accurate of the two.
    const emitted = Date.UTC(2026, 0, 1, 8, 0, 0) + 111;
    const clock = new Date(emitted);
    const pad = (n: number, width = 2): string => String(n).padStart(width, '0');
    const row = eventLogRow(event({ at: emitted }), 'i-src', 0, titles, emitted + 5_000);
    expect(row.fields['at']).toBe(
      `${pad(clock.getHours())}:${pad(clock.getMinutes())}:${pad(clock.getSeconds())}.111`
    );
  });

  it("does not suppress an ORDINARY context's fields just because they are named like framework ones", () => {
    // `origin`, `at` and `row` have their own columns — but only for a framework event, which is
    // what defines them. Suppressing them everywhere would silently hide an app's payload because
    // it happened to pick one of those names: a debugging surface losing the field you came for.
    const row = eventLogRow(
      { type: 'org.soliscode.trade', row: 'block', origin: 'desk-3', at: 'open' },
      'i-src',
      0,
      titles
    );
    expect(row.fields['row']).toBe('row=block, origin=desk-3, at=open');
  });

  it('does not repeat the columns it already has in the payload cell', () => {
    // `type`, `origin` and `at` each have a column. Flattening them into the payload cell as well
    // would push the one thing that is NOT elsewhere — the row identity — off the visible width.
    const row = eventLogRow(event(), 'i-src', 0, titles);
    expect(row.fields['row']).toBe('symbol=AAPL');
  });
});

describe('EventLogBuffer', () => {
  it('lists newest first and renumbers the display index', () => {
    const buffer = new EventLogBuffer(10);
    buffer.add(eventLogRow(event(), 's', 0, titles));
    buffer.add(eventLogRow(event(), 's', 1, titles));
    const rows = buffer.source().rows();
    expect(rows.map((r) => r.key)).toEqual(['e1', 'e0']);
    expect(rows.map((r) => r.index)).toEqual([0, 1]);
  });

  it('caps the buffer and REPORTS what it dropped', () => {
    // Bounded because the log records while hidden behind another tab — the workflow it exists for —
    // so an unbounded one grows with nobody watching. The count is asserted because a silent
    // eviction is worse than a visible one: the reader loses the event AND the fact that they did.
    const buffer = new EventLogBuffer(2);
    for (let i = 0; i < 5; i += 1) {
      buffer.add(eventLogRow(event(), 's', i, titles));
    }
    expect(buffer.source().total()).toBe(2);
    expect(
      buffer
        .source()
        .rows()
        .map((r) => r.key)
    ).toEqual(['e4', 'e3']);
    expect(buffer.droppedCount()).toBe(3);
  });

  it('notifies on add and on clear', () => {
    const buffer = new EventLogBuffer(10);
    const cb = vi.fn();
    const off = buffer.source().onChange(cb);
    buffer.add(eventLogRow(event(), 's', 0, titles));
    expect(cb).toHaveBeenCalledTimes(1);
    buffer.clear();
    expect(cb).toHaveBeenCalledTimes(2);
    expect(buffer.source().total()).toBe(0);
    off();
    buffer.add(eventLogRow(event(), 's', 1, titles));
    expect(cb).toHaveBeenCalledTimes(2);
  });

  it('keeps minting distinct keys across a clear', () => {
    // `clear` empties what is shown; it does not rewind the sequence. Reusing `e0` after a clear
    // would collide with a row the grid may still be holding mid-render.
    const buffer = new EventLogBuffer(10);
    buffer.add(eventLogRow(event(), 's', buffer.nextIndex(), titles));
    buffer.clear();
    buffer.add(eventLogRow(event(), 's', buffer.nextIndex(), titles));
    expect(buffer.source().rows()[0]?.key).toBe('e1');
  });
});

describe('withEventLog', () => {
  const model = (panels: PanelModel[]): AppModel =>
    ({ panels: new Map(panels.map((p) => [p.id, p])) }) as unknown as AppModel;

  it('adds the panel when the flag is on, and nothing when it is off', () => {
    const base = model([]);
    expect(withEventLog(base, true).panels.has(EVENT_LOG_PANEL_ID)).toBe(true);
    expect(withEventLog(base, false).panels.has(EVENT_LOG_PANEL_ID)).toBe(false);
  });

  it('does not mutate the model it was given', () => {
    // The refresh path diffs `prev` against the adopted model; mutating in place would make the two
    // the same object and every change read as "unchanged".
    const base = model([]);
    withEventLog(base, true);
    expect(base.panels.has(EVENT_LOG_PANEL_ID)).toBe(false);
  });

  it('never shadows an app panel that already claims the id', () => {
    const mine = { id: EVENT_LOG_PANEL_ID, title: 'Mine' } as unknown as PanelModel;
    const out = withEventLog(model([mine]), true);
    expect(out.panels.get(EVENT_LOG_PANEL_ID)?.title).toBe('Mine');
  });

  it('declares a BUILTIN view type — the panel is not a table', () => {
    // The type is what `mountViewContent` dispatches on, and what `panelConsumeTypes` and
    // `panelHasLinking` recognise. A `table` here would mount a grid against a table id that does
    // not exist, and drop the log out of keep-alive.
    const layout = eventLogPanel().layout;
    expect(layout.kind === 'view' && layout.view.type).toBe(EVENT_LOG_VIEW_TYPE);
  });
});

describe('mountsEventLog', () => {
  it('needs the framework PANEL as well as the view type', () => {
    // The panel half is the security-shaped one: `sc-event-log` is a type the shell injects and
    // never parses, but the client has no publish step to refuse a document that names it — the same
    // gap the `chrome.` context reservation exists for. On the type alone, an app reaches a
    // flag-gated framework surface by writing a string into its own panel.
    expect(mountsEventLog(EVENT_LOG_VIEW_TYPE, EVENT_LOG_PANEL_ID)).toBe(true);
    expect(mountsEventLog(EVENT_LOG_VIEW_TYPE, 'panel.mine')).toBe(false);
    expect(mountsEventLog('table', EVENT_LOG_PANEL_ID)).toBe(false);
  });
});

describe('mountEventLogView', () => {
  let host: HTMLElement;
  beforeEach(() => {
    host = document.createElement('div');
    document.body.append(host);
  });

  /** A coordinator that records the single consumer the log registers. */
  const coordinator = (): {
    coordinator: LinkCoordinator;
    deliver: (context: Context, source: string) => void;
    registrations: () => number;
  } => {
    const consumers = new Set<{ onContext(c: Context, s: string): void }>();
    return {
      coordinator: {
        panelId: EVENT_LOG_PANEL_ID,
        emit: () => undefined,
        event: () => undefined,
        registerConsumer: (consumer: { onContext(c: Context, s: string): void }) => {
          consumers.add(consumer);
          return () => consumers.delete(consumer);
        },
        dispose: () => undefined,
      },
      deliver: (context, source) => {
        for (const consumer of consumers) {
          consumer.onContext(context, source);
        }
      },
      registrations: () => consumers.size,
    };
  };

  it('records an arriving event into the GRID, and the same event twice as two rows', () => {
    const { coordinator: coord, deliver } = coordinator();
    const mounted = mountEventLogView(host, coord, titles, 10);
    deliver(event(), 'i-src');
    deliver(event(), 'i-src'); // byte-identical, same `at` — a repeat is the point
    // The rendered grid, not just the footer: a footer count is computed from the buffer, so it
    // reads exactly the same if the grid was never handed the row source at all.
    expect(host.querySelectorAll('.sc-grid-body .sc-row')).toHaveLength(2);
    expect(host.querySelector('.sc-grid-body .sc-row [data-col="type"]')?.textContent).toBe(
      'chrome.panel.selection'
    );
    expect(host.querySelector('[data-testid="event-log-footer"]')?.textContent).toContain(
      '2 events'
    );
    mounted.dispose();
  });

  it('unregisters its consumer on dispose — a closed log stops recording', () => {
    const { coordinator: coord, deliver, registrations } = coordinator();
    const mounted = mountEventLogView(host, coord, titles, 10);
    expect(registrations()).toBe(1);
    mounted.dispose();
    expect(registrations()).toBe(0);
    deliver(event(), 'i-src'); // must not throw into a torn-down view
  });

  it('shows the cap before it bites, and the drop count after', () => {
    const { coordinator: coord, deliver } = coordinator();
    const mounted = mountEventLogView(host, coord, titles, 2);
    const footer = (): string =>
      host.querySelector('[data-testid="event-log-footer"]')?.textContent ?? '';
    deliver(event(), 'i-src');
    expect(footer()).toContain('cap 2');
    expect(footer()).not.toContain('dropped');
    deliver(event(), 'i-src');
    deliver(event(), 'i-src');
    expect(footer()).toContain('1 dropped');
    mounted.dispose();
  });
});
