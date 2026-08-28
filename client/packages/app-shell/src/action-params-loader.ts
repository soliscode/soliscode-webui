/**
 * The one place a surface asks the server what an action's parameters should be (ADR-0029 §7,
 * #148 slice 6).
 *
 * §7 says a newer request for the same surface supersedes an older one and a stale reply is dropped.
 * The transport cannot own that: it knows correlations and deadlines, and "current" depends on the
 * surface, the table and the selection. But the guard does not belong in the dropdown either — the
 * parameter form needs the same rule, and every future invocation surface after it. So it lives here,
 * once.
 *
 * **A request is identified by its SUBJECT, not by its call.** Two openings of the same control over
 * the same selection are the same question; the second supersedes the first, and the first's reply is
 * discarded even if it arrives. That is also what makes cancelling free: the surface stops caring, and
 * a reply nobody is waiting for is dropped rather than raced against.
 */
import type { ActionParamsResult, ConnectionClient } from '@soliscode/connection';

/**
 * The reply code meaning "metadata moved under your request".
 *
 * Exported and shared because it was hard-coded in two places and I got it wrong in the second: the
 * dropdown resolver compared against `STALE_METADATA`, the wire says `ACTION_PARAMS_STALE_METADATA`,
 * and the test agreed with the code rather than with the system — so §7's "inert" fallback was dead
 * and everything was green. A literal that has to match something else is a constant.
 */
export const ACTION_PARAMS_STALE_METADATA = 'ACTION_PARAMS_STALE_METADATA';

/**
 * How many surfaces' answers are retained at once. Generous against any screen — a grid shows tens of
 * rows, not hundreds of open dropdowns — and finite, which is the point: the row-inline surface key
 * carries a row id, so an unbounded map grows with every row the user scrolls past.
 */
const MAX_RETAINED_ANSWERS = 256;

/** What a caller must supply. Everything here is part of the request's identity except `timeoutMs`. */
export interface ActionParamsQuery {
  /** The scope-qualified action id — built with `formatActionId` from `@soliscode/protocol`. */
  action: string;
  tableRef: string;
  selectionKeys: string[];
  metadataVersion: string;
  metadataEtag: string;
  /** The target command's `timeoutMs`, which §7 says bounds the request. */
  timeoutMs?: number;
}

export interface ActionParamsLoader {
  /**
   * Ask, superseding any in-flight request for the same surface.
   *
   * Resolves `undefined` when this request was superseded before its answer arrived — distinct from
   * every {@link ActionParamsResult}, because "you are no longer the current question" is not an
   * outcome the surface should render. A superseded caller does nothing at all.
   */
  request(surfaceKey: string, query: ActionParamsQuery): Promise<ActionParamsResult | undefined>;
  /** Forget an in-flight request for a surface; its reply, if any, is dropped. */
  cancel(surfaceKey: string): void;
  /**
   * The answer this surface already has for THIS question, if any (ADR-0029 §7 as gated, #152).
   *
   * §7 disables a dropdown after an error "until the selection, the action or the metadata changes",
   * and says an empty option list disables it on the same terms. Both are latches, and the thing they
   * are latched to is precisely the request SIGNATURE — so they are retained here, where the signature
   * already lives, rather than recomputed in a second module.
   *
   * Queried against the CURRENT query, not stored as "the last answer for this surface": a disabled
   * control cannot be opened, so it cannot issue the request that would clear a last-answer-wins
   * latch, and it would stay disabled until something unrelated moved.
   */
  retained(surfaceKey: string, query: ActionParamsQuery): ActionParamsResult | undefined;
  /** The signature currently in flight for a surface, or `undefined`. For tests and diagnostics. */
  inFlight(surfaceKey: string): string | undefined;
}

/**
 * Everything about a request that decides whether a later one is the SAME question.
 *
 * The selection is sorted, because a re-ordered selection asks the same thing — the same reasoning
 * the bound-toggle observer canonicalises its subject set for, and for the same reason: without it a
 * user dragging a selection re-asks a question already in flight.
 */
function signatureOf(query: ActionParamsQuery): string {
  return JSON.stringify([
    query.action,
    query.tableRef,
    [...new Set(query.selectionKeys)].sort(),
    query.metadataVersion,
    query.metadataEtag,
  ]);
}

export function createActionParamsLoader(
  connection: Pick<ConnectionClient, 'actionParams'>
): ActionParamsLoader {
  /** surface key → the signature and token of the request currently current for it. */
  const current = new Map<string, { signature: string; token: number }>();
  /**
   * surface key → the signature that was answered, and what the answer was.
   *
   * BOUNDED. A row-inline dropdown's surface key carries its row, so scrolling a large grid would
   * otherwise retain one entry per row per action, forever — a latch that is also a leak. Oldest-first
   * eviction is right because the latch's whole purpose is "this control, this question, right now":
   * an evicted entry simply re-asks, which is the same thing that happens when the question changes.
   */
  const answered = new Map<string, { signature: string; result: ActionParamsResult }>();
  let tokens = 0;

  return {
    request(surfaceKey, query) {
      const signature = signatureOf(query);
      tokens += 1;
      const token = tokens;
      current.set(surfaceKey, { signature, token });
      return connection
        .actionParams({
          action: query.action,
          tableRef: query.tableRef,
          selectionKeys: query.selectionKeys,
          metadataVersion: query.metadataVersion,
          metadataEtag: query.metadataEtag,
          ...(query.timeoutMs === undefined ? {} : { timeoutMs: query.timeoutMs }),
        })
        .then((result) => {
          // TOKEN, not signature. Two identical questions in flight would share a signature, and
          // matching on it would let the first reply satisfy the second — usually harmlessly, and
          // wrongly the once it matters.
          const held = current.get(surfaceKey);
          if (held?.token !== token) {
            return undefined; // superseded or cancelled while in flight
          }
          current.delete(surfaceKey);
          answered.delete(surfaceKey); // re-insert, so Map order is least-recently-answered first
          answered.set(surfaceKey, { signature, result });
          while (answered.size > MAX_RETAINED_ANSWERS) {
            const oldest = answered.keys().next();
            if (oldest.done === true) {
              break;
            }
            answered.delete(oldest.value);
          }
          return result;
        });
    },

    cancel(surfaceKey) {
      current.delete(surfaceKey);
    },

    retained(surfaceKey, query) {
      const held = answered.get(surfaceKey);
      return held?.signature === signatureOf(query) ? held.result : undefined;
    },

    inFlight(surfaceKey) {
      return current.get(surfaceKey)?.signature;
    },
  };
}
