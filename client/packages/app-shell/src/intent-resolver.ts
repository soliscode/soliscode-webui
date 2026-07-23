/**
 * The in-app INTENT resolver (ADR-0016 Phase 2, #69): the FDC3 `raiseIntent` lookup over the panels that
 * declare they handle an intent (`PanelModel.intents`, i.e. FDC3 `listensFor`). Pure + host-agnostic — it
 * only maps an intent name to the candidate handler panels, in panel-declaration order; the app-shell
 * dispatcher decides how to open a single handler, disambiguate several, or warn on none.
 *
 * Matching is by intent NAME only in the MVP (a documented Phase-2 simplification; FDC3 also filters by the
 * context's `type`). `PanelModel.intents` is a plain name list precisely so a later version can widen an
 * entry to `{ name, contexts }` and add context-type filtering here without a breaking change.
 */
import type { PanelModel } from './interpreter.js';

/** A panel that can service a raised intent (its id + display title for the disambiguation picker). */
export interface IntentHandler {
  panelId: string;
  title: string;
}

export interface IntentResolver {
  /** The candidate handler panels for an intent name, in panel-declaration order (empty when none). */
  resolve(intent: string): IntentHandler[];
}

export function createIntentResolver(panels: Iterable<PanelModel>): IntentResolver {
  const byIntent = new Map<string, IntentHandler[]>();
  for (const panel of panels) {
    for (const intent of panel.intents) {
      let handlers = byIntent.get(intent);
      if (handlers === undefined) {
        handlers = [];
        byIntent.set(intent, handlers);
      }
      // A panel listing the same intent twice is still one handler.
      if (!handlers.some((h) => h.panelId === panel.id)) {
        handlers.push({ panelId: panel.id, title: panel.title });
      }
    }
  }
  return {
    resolve: (intent) => byIntent.get(intent) ?? [],
  };
}
