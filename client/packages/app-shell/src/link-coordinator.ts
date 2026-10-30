/**
 * Panel-linking runtime wiring (ADR-0016): bridges a view's {@link PanelSelection} to the worker
 * {@link LinkBus} per a view's metadata `linking` block.
 *
 * - **Emit**: a user selection a view `report`s is turned into an FDC3 {@link Context} from the emit
 *   field map (context-path ← column) and broadcast on the panel's OWN channel — ungated (ADR-0031).
 *   A panel's memberships are its INBOUND sources, so a panel nobody follows still has something to
 *   say; the bus retains on its own channel even with no members, so the first panel to link syncs
 *   at once.
 * - **Consume**: a context arriving on the panel's channel is matched against the view's consume rules
 *   by `type`. The **highlight** reaction maps it to a field match (column ← context value) and pushes
 *   it to the view via {@link PanelSelection.applyLink} (scroll-to + select every matching row, never
 *   re-broadcast). The **filter** and
 *   **resubscribe** reactions both map it to link filter clauses pushed via
 *   {@link PanelLinkOverlay.applyFilter}, cleared on unlink/switch; the view interprets the overlay (a
 *   table ANDs it onto the user filter, a chart re-subscribes scoped to it). Field maps are
 *   column ← context-path for consume.
 *
 * One {@link LinkCoordinator} per panel owns the single `linkBus.onContext(panelId)` registration and
 * fans each context (and clear-on-unlink) to the panel's per-view consumers (origin exclusion is
 * handled by the bus).
 */
import type { GridFilterClause } from '@soliscode/components';
import type { ConnectionClient, Context, PanelRow } from '@soliscode/connection';
import type { ConsumeRule, EmitRule, LinkBinding } from './interpreter.js';
import type { KeptEntry } from './link-kept.js';
import { PANEL_CHANNEL_PREFIX, type PanelLinks } from './panel-links.js';
import type { PanelLinkOverlay } from './panel-link-overlay.js';
import type { PanelSelection, SelectionEvent } from './panel-selection.js';

/**
 * Where a `parameter` reaction writes (ADR-0033): the view's declared params, as ONE atomic set.
 *
 * A set rather than a per-name setter, because a composite key needs every part changed together —
 * applying `pid` and then `startTime` from one context as two writes opens a subscription scoped to a
 * half-updated key, which matches nothing or, worse, matches the wrong record for one frame.
 */
export interface ParamSink {
  set(values: Readonly<Record<string, string>>): void;
}

/** A per-view consume handler: react to incoming context, and recompute when the sources change. */
interface LinkConsumer {
  /** A context arrived from `source` (the instance id behind the channel it came in on). */
  onContext(context: Context, source: string): void;
  /** The panel's source set changed: recompute standing state from what is left. */
  onSourcesChanged(sources: ReadonlySet<string>): void;
}

export interface LinkCoordinator {
  /** Broadcast a context on the panel's channel; no-op (no wire traffic) when the panel is unlinked. */
  emit(context: Context): void;
  /**
   * Deliver a panel EVENT on the panel's channel — non-retained, non-de-duped (ADR-0032).
   *
   * Separate from {@link emit} rather than a flag on it, because the difference is what they MEAN:
   * `emit` publishes the channel's current state, this reports that something happened. Only the
   * latter may repeat, and only the former should reach a panel that links in afterwards.
   */
  event(context: Context): void;
  /** Register a per-view consumer; the coordinator fans each incoming context (and clears) to all. */
  registerConsumer(consumer: LinkConsumer): () => void;
  /** The panel this coordinator speaks for — stamped into a panel event's `origin` (ADR-0032). */
  readonly panelId: string;
  /** Drop the bus subscription + membership subscription + all consumers (panel close). */
  dispose(): void;
}

/**
 * Build a per-panel coordinator over the worker link bus. `links` supplies the panel's own channel
 * for emit, and drives recompute-on-change: when the panel's sources change, every consumer
 * recomputes its standing state from the sources that remain — cutting one link must not blank the
 * effect of the others.
 */
export function createLinkCoordinator(
  connection: ConnectionClient,
  panelId: string,
  links: PanelLinks
): LinkCoordinator {
  const consumers = new Set<LinkConsumer>();
  const offContext = connection.linkBus.onContext(panelId, (context, _cause, channel) => {
    // The channel names the SOURCE instance. A panel may follow several sources, and the fan-in rule
    // ("most recent arrival per type wins") is meaningless without knowing which one spoke.
    const source = sourceOfChannel(channel);
    for (const consumer of consumers) {
      consumer.onContext(context, source);
    }
  });
  const offLinks = links.subscribe((changedPanelId) => {
    if (changedPanelId === panelId) {
      const sources = new Set(links.sources(panelId));
      for (const consumer of consumers) {
        consumer.onSourcesChanged(sources);
      }
    }
  });
  return {
    panelId,
    emit: (context) => {
      // UNGATED on whether anyone is listening (ADR-0031). Under channels this returned early for an
      // unlinked panel; under direct links a panel's memberships are its INBOUND sources, so the
      // canonical source — a watchlist nobody feeds — has none, and the old gate would have made it
      // silent forever. A panel always owns its own channel, and the bus retains there even with no
      // members so the first panel to link syncs immediately.
      const channel = links.ownChannel(panelId);
      if (channel === undefined) {
        return; // no identity yet (mid-open): nothing to broadcast on
      }
      connection.linkBus.broadcast(panelId, channel, context);
      connection.recordMetric('client.link.broadcasts', 1);
    },
    event: (context) => {
      // The non-retained class (ADR-0032). Same ownChannel, same identity guard — and deliberately
      // NOT counted by `client.link.broadcasts`: an event is not a broadcast, and doc 10 already
      // carries a note explaining that counter's ONE meaning change at ADR-0031. Folding a second,
      // much larger population into it would make that note wrong rather than merely incomplete.
      const channel = links.ownChannel(panelId);
      if (channel === undefined) {
        return; // no identity yet (mid-open): nothing to emit on
      }
      connection.linkBus.event(panelId, channel, context);
    },
    registerConsumer: (consumer) => {
      consumers.add(consumer);
      return () => consumers.delete(consumer);
    },
    dispose: () => {
      offContext();
      offLinks();
      consumers.clear();
    },
  };
}

/**
 * The framework's own context type (ADR-0032). `chrome.` is reserved: an app cannot declare it in
 * `contextTypes[]`, and therefore cannot bind an `emits`/`consumes` rule to it — which is what stops
 * a `highlight` reaction resolving a row key minted for one table as a field value in another.
 *
 * Exported for the capability intersection (ADR-0032 §4): a panel's emitted type-set is its
 * declared `emits` plus THIS, and the shell must name the same string the coordinator publishes. A
 * second literal in the shell is how a source reads pickable and then delivers nothing.
 */
export const PANEL_SELECTION_EVENT = 'chrome.panel.selection';

/**
 * Read the declared key columns back off a selected row.
 *
 * `row.key` is a server-internal encoding — an aggregate's composite key renders as `s6:Energy`, and
 * the SQL plugin uses a different delimiter entirely — so a payload carrying only the key would tell
 * a reader the encoding rather than the fact. This is the readable half, and it is free: a
 * subscription has no column projection, so a row already carries every table column.
 *
 * A key column ABSENT from the row is omitted rather than guessed: an aggregate drops a null group
 * column while the key encoding still renders it, so the two genuinely disagree, and `row.key`
 * remains the exact identity. `row.fields` is a best-effort READING of the key, never the key.
 */
function keyFieldsOf(
  keyColumns: readonly string[] | undefined,
  row: PanelRow | undefined
): Record<string, string> {
  const fields: Record<string, string> = {};
  if (!keyColumns || !row) {
    return fields;
  }
  for (const column of keyColumns) {
    // `fieldToString` rather than a `!(value instanceof Uint8Array)` deny-list: the same coercion
    // already exists in this file for context values, and the two must not drift. A deny-list is
    // also the wrong polarity for a union that can grow — a future `FieldVal` member would land in
    // `row.fields` as `"null"` instead of being omitted.
    const text = fieldToString(row.fields[column]);
    if (text !== undefined) {
      fields[column] = text;
    }
  }
  return fields;
}

/** Recover the source instance id from the channel a context arrived on. */
function sourceOfChannel(channel: string): string {
  return channel.startsWith(PANEL_CHANNEL_PREFIX)
    ? channel.slice(PANEL_CHANNEL_PREFIX.length)
    : channel;
}

/**
 * Wire one view's emit/consume bindings to the panel coordinator via its selection hub + link overlay.
 * Returns a disposer; no-op when the view declares no linking. Handles all MVP consume reactions:
 * `highlight` (→ {@link PanelSelection.applyLink}) and `filter`/`resubscribe` (→
 * {@link PanelLinkOverlay.applyFilter}, the view interpreting the overlay).
 */
export function wireViewLinking(
  binding: LinkBinding | undefined,
  selection: PanelSelection,
  overlay: PanelLinkOverlay,
  coordinator: LinkCoordinator,
  /**
   * What a panel EVENT reports about where the user acted (ADR-0032). Absent for a view that is not
   * a table — chart and form selection are out of scope for the first cut.
   */
  origin?: { viewId: string; tableRef: string; keyColumns?: readonly string[] },
  /**
   * Where a `parameter` reaction writes (ADR-0033). Absent for a view that declares no params — a
   * `parameter` rule then has nothing to write and is inert, which is what a document the server
   * rejected should do on a client that has it anyway.
   */
  params?: ParamSink,
  /**
   * Where this view's kept values live (ADR-0050 D4). Absent for a view that cannot keep — a `keep`
   * rule then behaves as `clear`, which is what it is everywhere publish refuses one.
   */
  kept?: KeptPort
): () => void {
  const offs: Array<() => void> = [];

  // The FRAMEWORK event, wired before every gate below and deliberately outside all three of them:
  // outside `!binding` (the panel this feature exists to observe is precisely one that declares no
  // linking), outside `emits.length > 0` (same reason), and outside `!sel.row` (an event needs only
  // a key). Those gates are about the app's DECLARED context; this is not that.
  //
  // It rides `onReport`, which fires for USER-initiated selection only — `applyLink` never reaches
  // it. That is what keeps a linked pair from emitting at each other forever, and it is the same
  // property ADR-0031's cycle-inertness argument depends on, so it is structural rather than a
  // check: sourcing this from the selection SET would echo a panel's own reactions back onto the bus.
  if (origin) {
    offs.push(
      selection.onReport((sel) => {
        if (sel.rowKey === undefined) {
          return; // a point/keyless selection has no coordinates to report
        }
        coordinator.event({
          type: PANEL_SELECTION_EVENT,
          origin: {
            panelId: coordinator.panelId,
            viewId: origin.viewId,
            tableRef: origin.tableRef,
          },
          row: { key: sel.rowKey, fields: keyFieldsOf(origin.keyColumns, sel.row) },
          at: Date.now(),
        });
      })
    );
  }

  if (!binding) {
    return () => {
      for (const off of offs) {
        off();
      }
    };
  }
  if (binding.emits.length > 0) {
    offs.push(
      selection.onReport((sel) => {
        if (!sel.row) {
          return; // a point/keyless selection can't be mapped to context fields yet
        }
        for (const emit of binding.emits) {
          coordinator.emit(buildContext(emit, sel.row));
        }
      })
    );
  }
  // `filter` and `resubscribe` both push a link filter overlay; the *view* interprets it — a table ANDs
  // it onto the user filter (filter), a chart re-subscribes scoped to it (resubscribe).
  const isOverlay = (reaction: string): boolean =>
    reaction === 'filter' || reaction === 'resubscribe';
  const hasReaction = binding.consumes.some(
    (rule) =>
      rule.reaction === 'highlight' ||
      isOverlay(rule.reaction) ||
      (rule.reaction === 'parameter' && params !== undefined)
  );
  if (hasReaction) {
    const clearsOverlay = binding.consumes.some((rule) => isOverlay(rule.reaction));
    /**
     * The last context per `(type, source)`, with the arrival order that decides between them.
     *
     * A panel may now follow several sources (ADR-0031), so the overlay cannot be "whatever arrived
     * last" — cutting one source has to leave the others' effect standing, and that is only possible
     * if the sink remembers what each of them said. Keyed per VIEW because the clause mapping is
     * per view: two views of one panel consume different types.
     */
    const latest = new Map<string, { context: Context; source: string; seq: number }>();
    let seq = 0;
    /**
     * The kept values per type (ADR-0050 D2): the strings, at the paths this view's `keep` rules
     * read, of the context the overlay last showed. Used by a `keep` rule while its type has no live
     * source. Read from the port's stored value by the DECLARED paths only, with `Object.hasOwn`, so
     * a hostile stored key never reaches anything but a string comparison — no context is rebuilt.
     */
    const keptPaths = keepPathsOf(binding.consumes);
    const keptValues = new Map<string, Record<string, string>>();
    if (kept !== undefined) {
      for (const entry of kept.stored ?? []) {
        const paths = keptPaths.get(entry.type);
        if (paths === undefined || keptValues.has(entry.type)) {
          continue;
        }
        const values = Object.fromEntries(
          [...paths]
            .filter((path) => Object.hasOwn(entry.values, path))
            .map((path) => [path, entry.values[path]])
            .filter((pair): pair is [string, string] => typeof pair[1] === 'string')
        );
        if (Object.keys(values).length > 0) {
          keptValues.set(entry.type, values);
        }
      }
    }
    // What was last written (or read): a write equal to it is skipped, so a reload that replays the
    // same instrument saves nothing.
    let lastWritten = keptKey(keptValues);
    /**
     * The overlay last applied, canonically — or nothing yet. An overlay is applied only when it
     * CHANGES (ADR-0050 D2): an identical re-push makes a single-series chart or pack re-point, and
     * the server sends no diff for an unchanged filter, so the panel would blank. Starts as a marker
     * distinct from `null` so the first `null` is still applied.
     */
    let lastApplied: string | undefined;
    const keyOf = (type: string, source: string): string => `${type}\u0000${source}`;
    /**
     * Recompute the overlay as ONE value and assign it — never clear-then-refill.
     *
     * The obvious implementation (clear, then re-join to trigger the bus replay) is wrong twice: the
     * replay arrives in source-add order rather than recency, so the panel can flip to an older
     * source's context than the one it was showing; and between the clear and the async worker round
     * trip the overlay is empty, so a `resubscribe` chart re-subscribes UNFILTERED — a full-history
     * fetch — and then re-filters.
     */
    const recompute = (): void => {
      if (!clearsOverlay) {
        return;
      }
      const winners = new Map<string, { context: Context; seq: number }>();
      for (const entry of latest.values()) {
        const held = winners.get(entry.context.type);
        if (held === undefined || entry.seq > held.seq) {
          winners.set(entry.context.type, { context: entry.context, seq: entry.seq });
        }
      }
      // A live winner replaces its type's kept values (ADR-0050 D2) — a re-link's replay included.
      for (const [type, paths] of keptPaths) {
        const winner = winners.get(type);
        if (winner === undefined) {
          continue;
        }
        const values = Object.fromEntries(
          [...paths]
            .map((path) => [path, getPath(winner.context, path)])
            .filter((pair): pair is [string, string] => typeof pair[1] === 'string')
        );
        if (Object.keys(values).length > 0) {
          keptValues.set(type, values);
        } else {
          keptValues.delete(type);
        }
      }
      const clauses: GridFilterClause[] = [];
      for (const consume of binding.consumes) {
        if (!isOverlay(consume.reaction)) {
          continue;
        }
        const winner = winners.get(consume.type);
        if (winner) {
          clauses.push(...contextToFilter(consume, winner.context));
        } else if (consume.onUnlink === 'keep' && kept !== undefined) {
          clauses.push(...keptToFilter(consume, keptValues.get(consume.type)));
        }
      }
      const next = clauses.length > 0 ? clauses : null;
      const key = JSON.stringify(next);
      if (key !== lastApplied) {
        lastApplied = key;
        overlay.applyFilter(next);
      }
      if (kept !== undefined) {
        const written = keptKey(keptValues);
        if (written !== lastWritten) {
          lastWritten = written;
          kept.write(
            keptValues.size > 0
              ? [...keptValues].map(([type, values]) => ({ type, values }))
              : undefined
          );
        }
      }
    };
    // The stored kept values are applied HERE, when the view is wired (ADR-0050 D4): views mount after
    // the panel's links are seeded, so nothing else would ever apply them. The overlay holds the result
    // and replays it to a reader that registers later.
    if (keptValues.size > 0) {
      recompute();
    }
    offs.push(
      coordinator.registerConsumer({
        onContext: (context, source) => {
          for (const consume of binding.consumes) {
            if (consume.type !== context.type) {
              continue;
            }
            if (consume.reaction === 'highlight') {
              // No standing state: a highlight is applied as it arrives and never recomputed.
              const sel = contextToHighlight(consume, context);
              if (sel) {
                selection.applyLink(sel);
              }
            } else if (consume.reaction === 'parameter') {
              // Like `highlight` and unlike the overlays: applied as it arrives, with no standing
              // per-source state and no recompute. A param is source-agnostic and outlives the link
              // (ADR-0033 §1) — cutting a source must not blank the record the user is reading, so
              // there is nothing to remember per source and nothing to withdraw when one leaves.
              const values = contextToParams(consume, context);
              if (values !== undefined) {
                params?.set(values);
              }
            } else if (isOverlay(consume.reaction)) {
              latest.set(keyOf(context.type, source), { context, source, seq: ++seq });
              recompute();
            }
          }
        },
        onSourcesChanged: (sources) => {
          // Drop what the departed sources said, then recompute from the rest — cutting one link
          // must not blank the effect of the others.
          for (const [key, entry] of [...latest]) {
            if (!sources.has(entry.source)) {
              latest.delete(key);
            }
          }
          recompute();
        },
      })
    );
  }
  return () => {
    for (const dispose of offs) {
      dispose();
    }
  };
}

/** Coerce a grid cell to a context string; bytes have no context representation (skip). */
function fieldToString(value: PanelRow['fields'][string] | undefined): string | undefined {
  if (typeof value === 'string') {
    return value;
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  return undefined;
}

/** Build an FDC3 Context from an emit rule + the selected row (context-path ← column). */
function buildContext(emit: EmitRule, row: PanelRow): Context {
  const context: Context = { type: emit.type };
  for (const [contextPath, column] of Object.entries(emit.fields)) {
    const value = fieldToString(row.fields[column]);
    if (value !== undefined) {
      setPath(context, contextPath, value);
    }
  }
  return context;
}

/**
 * The highlight target from a consume rule + context. The consume field map is column ← context-path;
 * the highlight reaction selects every row whose mapped **column** equals the (first) mapped context
 * value — a field match, not a row-key match. When that column is the table's key (the canonical
 * `symbol` case) this picks the one keyed row; when it isn't (an order blotter keyed by order id,
 * linked on `symbol`) it picks every matching row, so a hierarchy table can still follow a context.
 */
function contextToHighlight(consume: ConsumeRule, context: Context): SelectionEvent | undefined {
  for (const [column, contextPath] of Object.entries(consume.fields)) {
    const value = getPath(context, contextPath);
    if (typeof value === 'string') {
      return { match: { field: column, value } };
    }
  }
  return undefined;
}

/**
 * Build the link filter clauses from a consume rule + context (consume field map: column ← context-path).
 * Each mapped column becomes an equality clause `column = <context value>`; the table view ANDs these
 * onto the user's own filter. A field whose context value is missing/non-string is skipped.
 */
function contextToFilter(consume: ConsumeRule, context: Context): GridFilterClause[] {
  const clauses: GridFilterClause[] = [];
  for (const [column, contextPath] of Object.entries(consume.fields)) {
    const value = getPath(context, contextPath);
    if (typeof value === 'string') {
      clauses.push({ column, op: 'eq', values: [value] });
    }
  }
  return clauses;
}

/**
 * Read a `parameter` rule's params out of a context — ALL of them, or none (ADR-0033 §3).
 *
 * All-or-nothing, unlike {@link contextToFilter} beside it, which skips an unreadable field and
 * applies the rest. The difference is not an inconsistency: a filter clause missing from an overlay
 * narrows less, while a param missing from a composite key composes a scope out of two different
 * contexts — half of what just arrived and half of what was there before. That is a record the user
 * is looking at that never existed.
 */
function contextToParams(
  consume: ConsumeRule,
  context: Context
): Record<string, string> | undefined {
  const values: Record<string, string> = {};
  for (const [param, contextPath] of Object.entries(consume.fields)) {
    const value = getPath(context, contextPath);
    // Numbers are read as well as strings: a pid arrives as a number in any honest payload, and
    // refusing it would make the reaction work only for string-keyed tables.
    if (typeof value === 'string') {
      values[param] = value;
    } else if (typeof value === 'number' && Number.isFinite(value)) {
      values[param] = String(value);
    } else {
      return undefined; // unmappable: leave EVERY param as it was
    }
  }
  return Object.keys(values).length > 0 ? values : undefined;
}

/** Set a dotted path on a plain object, creating intermediate objects (e.g. `id.ticker`). */
function setPath(target: Record<string, unknown>, path: string, value: string): void {
  const parts = path.split('.').filter((part) => part !== '');
  if (parts.length === 0) {
    return;
  }
  let node = target;
  for (let i = 0; i < parts.length - 1; i++) {
    const key = parts[i];
    if (key === undefined) {
      continue;
    }
    const next = node[key];
    if (typeof next === 'object' && next !== null) {
      node = next as Record<string, unknown>;
    } else {
      const created: Record<string, unknown> = {};
      node[key] = created;
      node = created;
    }
  }
  const last = parts[parts.length - 1];
  if (last !== undefined) {
    node[last] = value;
  }
}

/** Read a dotted path from a plain object, or undefined if any segment is missing. */
function getPath(source: Record<string, unknown>, path: string): unknown {
  let node: unknown = source;
  for (const part of path.split('.')) {
    if (typeof node !== 'object' || node === null) {
      return undefined;
    }
    node = (node as Record<string, unknown>)[part];
  }
  return node;
}

/** Where a view's kept values live (ADR-0050 D4): the stored value, and how to write a new one. */
export interface KeptPort {
  /** This view's stored entries, read once at mount. */
  readonly stored: readonly KeptEntry[] | undefined;
  /** Persist the view's kept values (undefined: nothing kept). Called only when they change. */
  write(next: KeptEntry[] | undefined): void;
}

/** The context paths each type's `keep` rules read (ADR-0050 D2). */
function keepPathsOf(consumes: readonly ConsumeRule[]): Map<string, Set<string>> {
  const out = new Map<string, Set<string>>();
  for (const rule of consumes) {
    if (rule.onUnlink !== 'keep') {
      continue;
    }
    const paths = out.get(rule.type) ?? new Set<string>();
    for (const path of Object.values(rule.fields)) {
      paths.add(path);
    }
    out.set(rule.type, paths);
  }
  return out;
}

/** A canonical form of the kept values, to tell a change from a repeat. */
function keptKey(values: ReadonlyMap<string, Readonly<Record<string, string>>>): string {
  return JSON.stringify(
    [...values]
      .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
      .map(([type, v]) => [
        type,
        Object.entries(v).sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0)),
      ])
  );
}

/**
 * A `keep` rule's clauses from its kept values — the same `column = value` clauses
 * {@link contextToFilter} builds from a live context, read by the rule's own paths.
 */
function keptToFilter(
  consume: ConsumeRule,
  values: Readonly<Record<string, string>> | undefined
): GridFilterClause[] {
  if (values === undefined) {
    return [];
  }
  const clauses: GridFilterClause[] = [];
  for (const [column, path] of Object.entries(consume.fields)) {
    if (Object.hasOwn(values, path)) {
      const value = values[path];
      if (typeof value === 'string') {
        clauses.push({ column, op: 'eq', values: [value] });
      }
    }
  }
  return clauses;
}
