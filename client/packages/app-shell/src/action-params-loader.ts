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
          return result;
        });
    },

    cancel(surfaceKey) {
      current.delete(surfaceKey);
    },

    inFlight(surfaceKey) {
      return current.get(surfaceKey)?.signature;
    },
  };
}
