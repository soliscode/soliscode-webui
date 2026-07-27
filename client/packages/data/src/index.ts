/**
 * @soliscode/data — the client data layer (data-layer.md; doc 05). Plain-TS participants that live
 * OUTSIDE React and drive the data plane. Today it owns the {@link CommandTracker} command lifecycle,
 * layered over the {@link @soliscode/connection} transport; forms depend on this package, not on
 * connection directly (Codex M5.19 design review, #19). PanelStores + the rAF flush scheduler land here
 * next (their React hooks in a dedicated `react/` subtree, per the arch layering).
 */
export {
  CommandTracker,
  type CommandHandle,
  type CommandState,
  type CommandSubmitOptions,
} from './command-tracker.js';
