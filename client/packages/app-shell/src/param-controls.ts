/**
 * A view's param controls (ADR-0033 §2, metadataVersion 1.12): the dropdown strip in the view
 * toolbar, and the bounded choice subscription behind each dropdown.
 *
 * Shared by the `record` view and the scoped `table` view (#323). Each view owns its param values
 * and its one whole-answer writer; this strip only READS those values and calls that writer, so a
 * pick and a `parameter` reaction land in the same slot and an incoming link moves the dropdown.
 */
import { resolveFormatter, type ColumnFormatter } from '@soliscode/components';
import {
  PanelStore,
  type ConnectionClient,
  type FrameScheduler,
  type PanelRow,
} from '@soliscode/connection';
import { createElement } from 'react';

import type { ParamChoiceSource, ViewParam } from './interpreter.js';
import type { PanelHost } from './panel-host.js';
import { ParamControl, type ParamChoice } from './param-control.js';
import type { MountPortal } from './portal-mount.js';

/** Where a view's param controls render: its toolbar host, through the shell's portal seam. */
export interface ParamControlsHost {
  toolbarHost: HTMLElement;
  mountPortal: MountPortal;
  /**
   * The view INSTANCE's key (`panelId/viewId`), which the strip's portal is registered under. Not the
   * bare view id: that is unique only within a panel (it defaults to `view0`), and two strips sharing
   * a registry key displace each other, so one panel's control would render empty (#288).
   */
  viewKey: string;
}

export interface ParamControlsOptions {
  declared: Readonly<Record<string, ViewParam>>;
  connection: ConnectionClient;
  frames: FrameScheduler;
  host: PanelHost | undefined;
  /** Absent ⇒ no strip: every param is link-driven only. */
  controls: ParamControlsHost | undefined;
  /** The view's CURRENT values, read at render and at pick — never copied into the strip. */
  values: () => Readonly<Record<string, string | undefined>>;
  /** The view's one whole-answer writer, the same one a `parameter` reaction calls. */
  setParams: (next: Readonly<Record<string, string>>) => void;
}

export interface ParamControls {
  /** Re-render after the view's values change, so a link moves the dropdown. */
  refresh: () => void;
  dispose: () => void;
}

/**
 * One param control's option feed.
 *
 * Named once rather than spelled inline at each use: the two spellings had already drifted apart
 * within the record view, which is how a field added to one of them fails to exist on the other.
 */
interface ChoiceFeed {
  rows: PanelRow[];
  busy: boolean;
  truncated: boolean;
  refused?: string;
  /** The OPTION table's formatters — a different table from the view's, with its own schema. */
  formatters?: Map<string, ColumnFormatter>;
}

const INERT: ParamControls = {
  refresh: () => undefined,
  dispose: () => undefined,
};

/**
 * The answer a pick makes: every declared param, each from its draft or else the view's value, with
 * the picked one replaced. Undefined while some param has neither — that pick is not a whole answer
 * yet (ADR-0033 §1), and the caller holds it as a draft rather than writing half a key.
 */
function answerFor(
  declared: Readonly<Record<string, ViewParam>>,
  current: Readonly<Record<string, string | undefined>>,
  drafts: ReadonlyMap<string, string>,
  name: string,
  picked: string
): Record<string, string> | undefined {
  const next: Record<string, string> = {};
  for (const param of Object.keys(declared)) {
    const value = param === name ? picked : (drafts.get(param) ?? current[param]);
    if (value === undefined) {
      return undefined;
    }
    next[param] = value;
  }
  return next;
}

/**
 * The choice feed behind a param's control: a SECOND subscription, over the option table.
 *
 * Bounded by the declared `limit` and ordered by the declared `orderBy`, both required by the
 * schema — an unbounded list over a 10 000-row table is a data-plane cost hidden inside a UI
 * control, and the data layer has no column projection, so these rows arrive whole.
 */
export function mountParamControls(opts: ParamControlsOptions): ParamControls {
  const { declared, controls, values, setParams } = opts;
  if (controls === undefined) {
    return INERT;
  }
  const withControl = Object.entries(declared).filter(([, param]) => param.control !== undefined);
  if (withControl.length === 0) {
    return INERT;
  }
  const strip = document.createElement('div');
  strip.className = 'sc-param-controls';
  strip.style.cssText = 'display:flex;align-items:center;gap:12px;padding:2px 8px';
  // FIRST child of the toolbar host, so the control sits before the actions (ADR-0033 §2). The
  // action toolbar renders through a React portal into the same host and leaves siblings it did not
  // create alone, so position is decided here rather than by which of us renders first.
  controls.toolbarHost.insertBefore(strip, controls.toolbarHost.firstChild);
  const portal = controls.mountPortal(`${controls.viewKey}:params`, strip);

  /** Per-param option state, fed by that param's own subscription. */
  const feeds = new Map<string, ChoiceFeed>();
  const offs: Array<() => void> = [];
  /**
   * Picks held while the view is UNSET (ADR-0033 §1, amended by #323). With two controlled params
   * and no link, no single pick is a whole answer, so without these the view could never leave
   * UNSET. They cannot contradict a scope in use, because an UNSET view has none.
   *
   * A draft WINS over the view's value for its param. A view that is UNSET with some values has
   * those from a partial restore, and a pick is newer than a restore: the value winning would snap
   * the dropdown back and then write the restored value in place of the user's pick (#323 review).
   * Once the view holds a whole answer, from a link or from the strip, every draft is discarded —
   * the view is scoped, and from then on it is the one state. Never persisted.
   */
  const drafts = new Map<string, string>();

  const renderControls = (): void => {
    const now = values();
    if (Object.keys(declared).every((param) => now[param] !== undefined)) {
      drafts.clear();
    }
    portal.render(
      withControl.map(([name, param]) => {
        const source = param.control?.from;
        const feed = feeds.get(name);
        // What the dropdown SHOWS: this control's draft, or else the view's value. The injected
        // "(not in the list)" entry below keys on this, so a drafted row the feed has since dropped
        // still shows as picked.
        const current = drafts.get(name) ?? now[name];
        const choices: ParamChoice[] = [];
        const seen = new Set<string>();
        const optionFormatter = (columnId: string): ColumnFormatter =>
          feed?.formatters?.get(columnId) ?? resolveFormatter(undefined);
        for (const row of feed?.rows ?? []) {
          // The VALUE is the raw carrier: it is written into the param and scopes a subscription,
          // so a formatted one would filter on text the server has never stored. The LABEL is the
          // formatted text, because it is the only part a person reads.
          const value = optionFormatter(source?.value ?? '').raw(row.fields[source?.value ?? '']);
          // First wins, in `orderBy` order, so the list is a function of the data rather than of
          // arrival timing.
          if (value === '' || seen.has(value)) {
            continue;
          }
          seen.add(value);
          choices.push({
            value,
            label:
              optionFormatter(source?.label ?? '').text(row.fields[source?.label ?? '']) || value,
          });
        }
        if (current !== undefined && !seen.has(current)) {
          // The case that would otherwise break the one-state claim: a list capped at the top N,
          // and a link delivering a value outside it. Without this the view renders the process
          // while the control renders nothing — two states for one fact, in the one place this ADR
          // promised that could not happen. Labelled BY THE VALUE, because `from.label` is a column
          // on the OPTION table, which need not exist on the view's own.
          choices.unshift({ value: current, label: current, injected: true });
        }
        // `createElement`, not a direct call: calling a component returns its OUTPUT, so the
        // element React (and a test) sees carries the rendered span's props rather than the ones
        // passed in — and `key` would mean nothing. This file is `.ts`, so this is the JSX.
        return createElement(ParamControl, {
          key: name,
          label: param.control?.label ?? name,
          choices,
          value: current,
          busy: feed?.busy ?? true,
          ...(feed?.refused === undefined ? {} : { refused: feed.refused }),
          ...(feed?.truncated === true && source !== undefined
            ? { truncatedAt: source.limit }
            : {}),
          onPick: (picked: string) => {
            // The WHOLE set with this one change: a write is an answer, not a patch (§1), and for a
            // composite key "the user changed this field" means the others still stand.
            const answer = answerFor(declared, values(), drafts, name, picked);
            if (answer === undefined) {
              drafts.set(name, picked);
              renderControls();
              return;
            }
            // The drafts are consumed by the re-render the view runs on this change (above): a
            // draft exists only while the view is UNSET, so this answer is never a repeat it ignores.
            setParams(answer);
          },
        });
      })
    );
  };

  for (const [name, param] of withControl) {
    const source = param.control?.from;
    if (source === undefined) {
      continue;
    }
    feeds.set(name, { rows: [], busy: true, truncated: false });
    offs.push(openChoiceFeed(opts, name, source, feeds, renderControls));
  }
  renderControls();
  return {
    refresh: renderControls,
    dispose: () => {
      for (const off of offs) {
        off();
      }
      portal.dispose();
      strip.remove();
    },
  };
}

/** One param's option subscription. Returns its disposer. */
function openChoiceFeed(
  { connection, frames, host }: ParamControlsOptions,
  name: string,
  source: ParamChoiceSource,
  feeds: Map<string, ChoiceFeed>,
  onChange: () => void
): () => void {
  const feedFrame = frames.member();
  const feedStore = new PanelStore(feedFrame.raf);
  let feedFormatters = new Map<string, ColumnFormatter>();
  const channelOfFeed = connection.subscribe({
    tableRef: source.table,
    sort: [{ column: source.orderBy.column, dir: source.orderBy.direction }],
    first: 0,
    last: source.limit - 1,
    cadenceMs: 250, // a choice list is read at open, not watched — a slower cadence is honest
  });
  const apply = (): void => {
    feeds.set(name, {
      rows: feedStore.rows(),
      formatters: feedFormatters,
      busy: false,
      // A later answer clears a refusal: a re-subscribe after a transient rejection should leave
      // the control usable rather than latched on the failure.
      // `total` is the SERVER's count for the whole table, so this says "there is more than you can
      // see" rather than "the array is full", which would also be true of a table with exactly N rows.
      truncated: feedStore.total() > source.limit,
    });
    onChange();
  };
  // Gap recovery, as for the view's own store (#262): without it an option that left the
  // table or the top-N window during a resume gap gets no delete and stays in the dropdown — and
  // picking it re-scopes the record to something that is gone.
  const offResnapshot = channelOfFeed.onResnapshot(() => {
    feedStore.beginResnapshot();
  });
  const offSubscribed = channelOfFeed.onSubscribed((info) => {
    feedStore.commitResnapshot();
    feedFormatters = new Map(
      info.schema.map((column) => [column.id, resolveFormatter(column.type)])
    );
    apply();
  });
  // The SAME gap the record view itself had one level up, and it took a review to see that fixing it
  // there had not fixed it here: a refused option subscription leaves the dropdown `busy` forever,
  // which reads as "still loading" for as long as the panel is open. A control that cannot offer
  // choices has to say so — an empty list that never resolves is the shape of a working control
  // with nothing in it.
  const offReject = channelOfFeed.onReject((rejection) => {
    if (rejection.stale) {
      // Same reasoning as the view's own subscription, one level down: a dropdown left
      // showing "The server refused this list" forever is worse than a reload. Heavier than
      // strictly needed for an options feed, and deliberately the same path as every other view
      // kind — the alternative is a third way of recovering a dead stream.
      queueMicrotask(() => {
        host?.requestReload();
      });
      return;
    }
    feeds.set(name, {
      rows: [],
      busy: false,
      truncated: false,
      refused: rejection.message || 'The server refused this list.',
    });
    onChange();
  });
  const offDelta = channelOfFeed.onDelta((delta) => {
    feedStore.applyDelta(delta);
  });
  const offChange = feedStore.onChange(apply);
  return () => {
    offResnapshot();
    offSubscribed();
    offReject();
    offDelta();
    offChange();
    channelOfFeed.unsubscribe();
    feedFrame.dispose();
  };
}
