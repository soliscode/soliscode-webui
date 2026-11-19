/**
 * What a panel can SEND and RECEIVE over a link (ADR-0031, ADR-0032): the context types it emits and
 * consumes. Its own module because two callers must reach the same verdict: the link picker (with
 * `inertReasonFor`) and, since ADR-0049, the shared first-run vectors that pin the server's
 * "a default link must carry something" rule against the client's.
 */
import { EVENT_LOG_VIEW_TYPE } from './event-log-view.js';
import { viewEmitsPanelEvents, type LayoutNode, type PanelModel } from './interpreter.js';
import { PANEL_SELECTION_EVENT } from './link-coordinator.js';

/**
 * View types the shell never wires for linking (`mountViewContent`: tables, charts, records and pack
 * views are). A form has no selection and no overlay, so its declared rules carry nothing; counting them
 * would offer a dead source in the picker, and accept a dead first-run link at publish (FirstRun.java
 * UNWIRED_VIEW_TYPES, Codex review of !491).
 */
const UNWIRED_VIEW_TYPES: ReadonlySet<string> = new Set(['form']);

/**
 * The context types a panel EMITS — declared `emits` across its views, plus the framework panel
 * event for any view that emits one (ADR-0032).
 *
 * This replaced a `panelEmitsContext: boolean`, which could not survive framework events: read as
 * "declared emits" it disables every plain table, so the event log could follow nothing it exists
 * to observe; read as "emits anything" it is true of every table and stops discriminating at all.
 */
export function panelEmitTypes(panel: PanelModel): ReadonlySet<string> {
  const types = new Set<string>();
  const walk = (node: LayoutNode): void => {
    if (node.kind === 'view') {
      if (UNWIRED_VIEW_TYPES.has(node.view.type)) {
        return;
      }
      for (const rule of node.view.linking?.emits ?? []) {
        types.add(rule.type);
      }
      if (viewEmitsPanelEvents(node.view)) {
        types.add(PANEL_SELECTION_EVENT);
      }
      return;
    }
    for (const child of node.children) {
      walk(child.node);
    }
  };
  walk(panel.layout);
  return types;
}

/**
 * The context types a panel CONSUMES — declared `consumes` across its views, plus what a BUILTIN
 * view consumes by construction (ADR-0032 §4/§5).
 *
 * The event log has no `linking` block and cannot have one: `ConsumeRule.reaction` is required and
 * enumerated (`filter | resubscribe | highlight | parameter`), overlays and re-scopes the log does not perform,
 * so "consumes-only, reacts by listing" is not expressible in metadata. It does not need to be —
 * capability is a function the SHELL supplies, and for a framework panel the shell answers from the
 * panel's own definition. This is that answer, and the reason it is one line here rather than a
 * synthetic declaration the interpreter would have to invent and the validator to tolerate.
 */
export function panelConsumeTypes(panel: PanelModel): ReadonlySet<string> {
  const types = new Set<string>();
  const walk = (node: LayoutNode): void => {
    if (node.kind === 'view') {
      // A form is never wired for linking, except one that edits a row: its `parameter` reaction writes
      // the scope it loads (ADR-0055 D7), so it consumes like a record view (and emits nothing).
      const editsRow =
        node.view.form?.load !== undefined && node.view.form.invalidRowBinding === undefined;
      if (UNWIRED_VIEW_TYPES.has(node.view.type) && !editsRow) {
        return;
      }
      for (const rule of node.view.linking?.consumes ?? []) {
        types.add(rule.type);
      }
      if (node.view.type === EVENT_LOG_VIEW_TYPE) {
        types.add(PANEL_SELECTION_EVENT);
      }
      return;
    }
    for (const child of node.children) {
      walk(child.node);
    }
  };
  walk(panel.layout);
  return types;
}
