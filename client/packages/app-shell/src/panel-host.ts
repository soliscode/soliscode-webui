/**
 * The per-panel host a view-mounter receives at mount time (doc 05). It carries the panel's persisted
 * view state synchronously — so a panel restores sort/filter/expansion BEFORE it opens its
 * subscription, not via a corrective update after — and a `setViewState` to persist changes, which the
 * shell debounces into a workspace autosave. It also carries the panel's {@link PanelSelection} — the
 * panel-linking contract (ADR-0016) a view uses to report user selection and receive link-origin
 * selection.
 */
import { createPanelLinkOverlay, type PanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection, type PanelSelection } from './panel-selection.js';

/** A view-mounter's handle to its panel's persisted state + selection + link overlay. */
export interface PanelHost {
  /** This panel's persisted view state, available synchronously at mount (undefined when none). */
  readonly initialViewState: unknown;
  /** Persist this panel's view state; the shell schedules a debounced workspace autosave. */
  setViewState(state: unknown): void;
  /** The panel's selection hub (panel linking, ADR-0016): report user selection / receive link selection. */
  readonly selection: PanelSelection;
  /** The panel's link-overlay sink (ADR-0016): receive non-persistent link filter overlays. */
  readonly link: PanelLinkOverlay;
}

/**
 * Build a {@link PanelHost} backed by the shell's view-state map: `initialViewState` reads the panel's
 * entry, `setViewState` writes it and notifies (the shell debounces the save), and a fresh
 * {@link PanelSelection} is created per panel.
 */
export function createPanelHost(
  panelId: string,
  viewState: Map<string, unknown>,
  onChange: () => void
): PanelHost {
  return {
    initialViewState: viewState.get(panelId),
    setViewState(state: unknown): void {
      viewState.set(panelId, state);
      onChange();
    },
    selection: createPanelSelection(),
    link: createPanelLinkOverlay(),
  };
}
