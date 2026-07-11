/**
 * The per-panel host a view-mounter receives at mount time (doc 05). It carries the panel's persisted
 * view state synchronously — so a panel restores sort/filter/expansion BEFORE it opens its
 * subscription, not via a corrective update after — and a `setViewState` to persist changes, which the
 * shell debounces into a workspace autosave. It also carries the panel's {@link PanelSelection} — the
 * panel-linking contract (ADR-0016) a view uses to report user selection and receive link-origin
 * selection.
 */
import type { ViewModel } from './interpreter.js';
import { createPanelLinkOverlay, type PanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection, type PanelSelection } from './panel-selection.js';

/** The result of asking a mounted view to re-adopt a changed definition in place (O8, ADR-0021). */
export type ViewAdoptResult = 'adopted' | 'needs-reload';

/**
 * What a view mounter returns: its disposer, plus an optional {@link MountedView.readopt} the shell
 * calls on an **additive** metadata update to adopt the new {@link ViewModel} into the already-mounted
 * view in place (O8) — a new column, chart series, or command parameter — without a remount. A view
 * that can't adopt a given change in place returns `'needs-reload'`, and the shell badges its panel.
 */
export interface MountedView {
  dispose: () => void;
  readopt?: (view: ViewModel) => ViewAdoptResult;
}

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
