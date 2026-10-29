/**
 * The framework's panel-event log (ADR-0032 §5, #176 slice 4).
 *
 * A developer wiring panel linking has no way to see what a panel emits. When a link does nothing,
 * the possibilities are indistinguishable from outside — the source emitted nothing, it emitted a
 * type the sink does not consume, the reaction did not match, or the edge was never drawn. This
 * panel is the instrument: link it to a panel and every event that panel puts on the bus is listed,
 * newest first.
 *
 * It is an **ordinary panel**, not the Notifications pattern. `mountNotificationPanel` creates a
 * portal host and nothing else; the panel header — and with it all three link controls — exists only
 * via `mountPanel`, whose builtin branch returns before it *and before the instance-id mint*. A
 * panel mounted that way cannot be linked at all, and a pick cannot even start without an identity.
 * So the log is a {@link PanelModel} whose leaf declares a builtin view TYPE, dispatched in
 * `mountViewContent` beside `table`/`form`/`chart`, and everything else comes for free.
 *
 * Layering (ADR-0032): the grid is `@soliscode/components`' own {@link SolisGrid}, fed a plain
 * {@link GridRowSource} built here. The mapping from a {@link Context} to a row lives in app-shell
 * because `Context` is a `@soliscode/connection` type and `components` may not depend on it.
 */
import { SolisGrid, type GridColumn, type GridRowSource } from '@soliscode/components';
import type { Context, PanelRow } from '@soliscode/connection';

import type { LinkCoordinator } from './link-coordinator.js';
import type { AppModel, PanelModel } from './interpreter.js';
import type { MountedView } from './panel-host.js';

/**
 * The builtin view type the log's leaf declares.
 *
 * `sc-` prefixed like `sc-notifications`, and NOT a metadata-declarable type: `mountViewContent`'s
 * fallback renders "type X is not yet supported" for anything it does not know, so an app that
 * declared this in a document would get the log's chrome with no coordinator wiring. Nothing stops
 * that today beyond the fact that a published document cannot name it usefully — the log panel is
 * injected by the shell, never parsed.
 */
export const EVENT_LOG_VIEW_TYPE = 'sc-event-log';

/**
 * The log panel's id, in the framework's own `chrome.` namespace.
 *
 * The same namespace as the framework actions and the reserved context types, for the same reason:
 * an app's panel ids come from its metadata, and a framework panel that could collide with one would
 * shadow it in `model.panels`.
 */
export const EVENT_LOG_PANEL_ID = 'chrome.event-log';

/** The framework's reserved context-type prefix (ADR-0032 §3) — what makes a payload a FRAMEWORK one. */
const FRAMEWORK_CONTEXT_PREFIX = 'chrome.';

/**
 * How many events one log panel keeps. Oldest are evicted; the footer says when that has happened.
 *
 * Module-private: the only caller is the default below, and both the unit tests and any future
 * configurability would pass an explicit capacity. An export with no importer is what `pnpm knip`
 * refuses, and rightly.
 */
const EVENT_LOG_CAPACITY = 500;

/**
 * The log panel, as the shell injects it into the app model.
 *
 * In `model.panels` rather than appended to the catalog list (the Notifications pattern), because
 * everything the log needs — the panel header's link controls, the instance-id mint, keep-alive,
 * panel settings, the catalog entry — follows from being an ordinary model panel, and none of it
 * follows from being a special case.
 */
export function eventLogPanel(): PanelModel {
  return {
    id: EVENT_LOG_PANEL_ID,
    title: 'Panel Events',
    description:
      'Lists the events arriving from the panels this one follows — link it to a panel to see what that panel emits.',
    layout: {
      kind: 'view',
      view: {
        id: 'view0',
        type: EVENT_LOG_VIEW_TYPE,
        title: 'Panel Events',
        columns: [],
        defaultSort: [],
      },
    },
    requiredRoles: [],
    intents: [],
  };
}

/**
 * Whether this leaf is the framework's log — the rule `mountViewContent` dispatches on.
 *
 * BOTH halves, and the panel half is the one that matters. `sc-event-log` is a type the shell
 * injects and never parses, but nothing physically stops a document from naming it, and the client
 * has no publish step to refuse one — the same gap the `chrome.` context reservation exists for. On
 * the view type alone, an app could mount the log inside its own panel without asking for it
 * (`chrome.eventLog`, ADR-0049), reaching a gated framework surface by writing a string.
 *
 * A predicate rather than an inline `&&`, because the rule is the thing worth pinning: the call site
 * is one line of wiring, and a test that reconstructs the wiring pins the wiring, not the rule.
 */
export function mountsEventLog(viewType: string, panelId: string): boolean {
  return viewType === EVENT_LOG_VIEW_TYPE && panelId === EVENT_LOG_PANEL_ID;
}

/** One row of the log, as rendered. Column ids are internal — nothing persists or publishes them. */
const COLUMNS: GridColumn[] = [
  { id: 'at', title: 'Time', width: 110 },
  { id: 'source', title: 'From', width: 160 },
  { id: 'type', title: 'Event', width: 190 },
  { id: 'view', title: 'View', width: 110 },
  { id: 'table', title: 'Table', width: 130 },
  { id: 'row', title: 'Row' },
];

/**
 * `12:04:31.208` — local wall clock with millis, because ORDER within a second is the whole point.
 *
 * A panel event carries the emitter's `at`; an ordinary context carries no clock at all, so the log
 * stamps its own receipt time. Both are the same machine to within a millisecond, and the column
 * exists to order what you are looking at — a blank cell on half the rows would order nothing.
 */
function formatAt(at: unknown, receivedAt: number): string {
  const stamp = typeof at === 'number' && Number.isFinite(at) ? at : receivedAt;
  const d = new Date(stamp);
  const pad = (n: number, width = 2): string => String(n).padStart(width, '0');
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`;
}

/**
 * Render what ARRIVED, whichever delivery class it came in on.
 *
 * The log lists everything on the panel's channel, not only framework events — and that is the
 * point rather than an accident. "The link does nothing" has four indistinguishable causes, and
 * seeing the declared `fdc3.instrument` land beside the framework event is what separates "the
 * source never emitted" from "the sink's reaction did not match". So both render, and the `Event`
 * column names which is which.
 *
 * For a panel event that means `row.fields`. `row.key` is a server-internal ENCODING — an
 * aggregate's composite key renders as `s6:Energy`, and the SQL plugin uses a different delimiter
 * entirely — so showing it would tell the reader the encoding rather than the fact, which is exactly
 * why ADR-0032 puts the declared key columns in `fields`. The key is the FALLBACK, for a payload
 * with no fields, which still has to say something.
 *
 * For anything else it is the context's own payload, flattened one level: `id.ticker=AAPL`. One
 * level because FDC3 contexts nest exactly that far in practice, and a recursive render would put an
 * unbounded payload in a grid cell.
 */
function formatPayload(context: Context): string {
  // Branch on the TYPE, not on the shape. The three suppressed keys below (`origin`, `at`, `row`)
  // are framework-event fields with columns of their own; treating them as framework fields in an
  // ORDINARY context would silently hide an app's payload because it happened to use one of those
  // names — a debugging surface losing exactly the field you came to look at.
  const framework = context.type.startsWith(FRAMEWORK_CONTEXT_PREFIX);
  const row = framework ? (context as unknown as Record<string, unknown>)['row'] : undefined;
  if (typeof row === 'object' && row !== null) {
    const record = row as Record<string, unknown>;
    const fields = record['fields'];
    if (typeof fields === 'object' && fields !== null) {
      const pairs = Object.entries(fields as Record<string, unknown>).map(
        ([key, value]) => `${key}=${text(value)}`
      );
      if (pairs.length > 0) {
        return pairs.join(', ');
      }
    }
    const key = record['key'];
    if (typeof key === 'string') {
      return key;
    }
  }
  const pairs: string[] = [];
  for (const [key, value] of Object.entries(context as unknown as Record<string, unknown>)) {
    if (key === 'type') {
      continue; // its own column, on every row
    }
    if (framework && (key === 'origin' || key === 'at' || key === 'row')) {
      continue; // also their own columns — but only when this context is the one that defines them
    }
    if (typeof value === 'object' && value !== null) {
      for (const [inner, nested] of Object.entries(value as Record<string, unknown>)) {
        pairs.push(`${key}.${inner}=${text(nested)}`);
      }
    } else {
      pairs.push(`${key}=${text(value)}`);
    }
  }
  return pairs.join(', ');
}

/**
 * Render an arbitrary payload value as cell text.
 *
 * Primitives only. A nested object stringifies to `[object Object]`, which is worse than nothing in
 * a debugging surface — it looks like data and carries none. The lint rule that catches this
 * (`no-base-to-string`) is the reason this is one function rather than `String(...)` at six sites.
 */
function text(value: unknown): string {
  switch (typeof value) {
    case 'string':
      return value;
    case 'number':
    case 'boolean':
    case 'bigint':
      return String(value);
    default:
      return '';
  }
}

/** A dotted path read out of a context payload, for the shallow reads the columns need. */
function readPath(context: Context, path: readonly string[]): unknown {
  let current: unknown = context;
  for (const segment of path) {
    if (typeof current !== 'object' || current === null) {
      return undefined;
    }
    current = (current as Record<string, unknown>)[segment];
  }
  return current;
}

/**
 * Turn one arriving context into a log row.
 *
 * Exported for its own test: this is where an aggregate's key becomes readable, and where a payload
 * that is not a panel event at all still has to render without throwing — the log follows a panel,
 * and a followed panel may emit anything its metadata declares.
 */
export function eventLogRow(
  context: Context,
  source: string,
  index: number,
  titleOf: (panelId: string) => string | undefined,
  receivedAt: number = Date.now()
): PanelRow {
  const originPanel = readPath(context, ['origin', 'panelId']);
  const fromId = typeof originPanel === 'string' ? originPanel : source;
  return {
    // Sequence-keyed, NOT keyed by anything in the payload: two clicks on the same row are two
    // events (ADR-0032's whole distinction between an event and a state), and a key derived from the
    // payload would make the second one replace the first in the grid.
    key: `e${String(index)}`,
    index: 0, // assigned by the buffer on read — the grid positions rows by display order
    fields: {
      at: formatAt(readPath(context, ['at']), receivedAt),
      source: titleOf(fromId) ?? fromId,
      type: context.type,
      view: text(readPath(context, ['origin', 'viewId'])),
      table: text(readPath(context, ['origin', 'tableRef'])),
      row: formatPayload(context),
    },
  };
}

/**
 * A bounded, newest-first row buffer.
 *
 * Bounded because the log keeps recording while HIDDEN behind another tab — the workflow it exists
 * for — so an unbounded one would grow for as long as the panel is open, with nobody looking at it.
 * The eviction is visible in the footer rather than silent: a log that quietly drops what you were
 * looking for is worse than one that says it did.
 */
export class EventLogBuffer {
  private readonly rows: PanelRow[] = [];
  private readonly listeners = new Set<() => void>();
  private seq = 0;
  private evicted = 0;

  constructor(private readonly capacity: number = EVENT_LOG_CAPACITY) {}

  add(row: PanelRow): void {
    this.rows.unshift(row); // newest first: the interesting end is the one you just caused
    while (this.rows.length > this.capacity) {
      this.rows.pop();
      this.evicted += 1;
    }
    this.seq += 1;
    for (const listener of this.listeners) {
      listener();
    }
  }

  /** The next sequence number, so each row's key is unique for the life of the panel. */
  nextIndex(): number {
    return this.seq;
  }

  /** How many rows have been evicted by the cap — 0 until the buffer has been full once. */
  droppedCount(): number {
    return this.evicted;
  }

  clear(): void {
    this.rows.length = 0;
    this.evicted = 0;
    for (const listener of this.listeners) {
      listener();
    }
  }

  source(): GridRowSource {
    return {
      rows: () => this.rows.map((row, index) => ({ ...row, index })),
      total: () => this.rows.length,
      onChange: (cb) => {
        this.listeners.add(cb);
        return () => this.listeners.delete(cb);
      },
    };
  }
}

/**
 * Mount the log: a grid over the buffer, fed by the panel's OWN {@link LinkCoordinator}.
 *
 * Through the coordinator rather than a shell-owned store, because `linkBus.onContext` permits
 * exactly ONE listener per panel id (last writer wins, silently) and the coordinator already owns
 * that registration. A second registration from elsewhere would race it, with the winner decided by
 * mount order. `registerConsumer` is the seam that single listener exists to fan out.
 */
export function mountEventLogView(
  container: HTMLElement,
  coordinator: LinkCoordinator,
  titleOf: (panelId: string) => string | undefined,
  capacity: number = EVENT_LOG_CAPACITY
): MountedView {
  const buffer = new EventLogBuffer(capacity);
  container.style.cssText = 'display:flex;flex-direction:column;height:100%;min-height:0';
  const gridHost = document.createElement('div');
  gridHost.style.cssText = 'flex:1 1 0;min-height:0;position:relative';
  const footer = document.createElement('div');
  footer.className = 'sc-event-log-footer';
  footer.dataset['testid'] = 'event-log-footer';
  footer.style.cssText =
    'flex:none;display:flex;align-items:center;gap:8px;padding:2px 8px;' +
    'border-top:1px solid var(--sc-color-border);color:var(--sc-color-text-muted);font-size:11px';
  const count = document.createElement('span');
  const clear = document.createElement('button');
  clear.type = 'button';
  clear.textContent = 'Clear';
  clear.style.cssText = 'margin-left:auto;font:inherit;color:inherit;cursor:pointer';
  clear.addEventListener('click', () => {
    buffer.clear();
  });
  footer.append(count, clear);
  container.append(gridHost, footer);

  const grid = new SolisGrid(gridHost, buffer.source(), { columns: COLUMNS, overscan: 10 });
  const renderFooter = (): void => {
    const dropped = buffer.droppedCount();
    // The cap is stated even before it bites, so the number in front of the user is the whole truth
    // about what the panel holds rather than a silent ceiling discovered later.
    count.textContent =
      dropped === 0
        ? `${String(buffer.source().total())} events (cap ${String(capacity)})`
        : `${String(buffer.source().total())} events · ${String(dropped)} dropped (cap ${String(capacity)})`;
  };
  renderFooter();
  const offBuffer = buffer.source().onChange(renderFooter);

  const offConsumer = coordinator.registerConsumer({
    onContext: (context, source) => {
      buffer.add(eventLogRow(context, source, buffer.nextIndex(), titleOf));
    },
    // Standing state recomputed from the remaining sources — the log has none. Cutting a link does
    // NOT clear what has already arrived: the events happened, and a record that erases itself when
    // you stop watching is the opposite of what this panel is for.
    onSourcesChanged: () => undefined,
  });

  return {
    dispose: () => {
      offConsumer();
      offBuffer();
      grid.destroy();
      container.replaceChildren();
    },
  };
}

/**
 * The model the shell actually runs, with the log panel added when the flag is on.
 *
 * ONE function, applied wherever a model is adopted — the initial prop and every live metadata
 * refresh. Two implementations of "does this model have the log" is how a panel survives boot and
 * then vanishes on the first metadata update, which looks exactly like a server-side change.
 *
 * The app's own panels win a collision: `chrome.` is the framework's namespace and a document that
 * declares an id in it is already malformed, but shadowing a panel the user can see with one they
 * cannot is the worse of the two failures.
 */
export function withEventLog(model: AppModel, enabled: boolean): AppModel {
  if (!enabled || model.panels.has(EVENT_LOG_PANEL_ID)) {
    return model;
  }
  const panels = new Map(model.panels);
  panels.set(EVENT_LOG_PANEL_ID, eventLogPanel());
  return { ...model, panels };
}
