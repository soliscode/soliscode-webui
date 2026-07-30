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
  /**
   * Ask the shell to reload (remount → re-subscribe) this whole panel through its existing reload
   * machinery — the same path as the reload badge (O8) and a METADATA_UPDATE-driven reload, so a
   * self-requested reload dedupes with those to one remount. A mounted view calls this when its live
   * stream is torn down under it and only a fresh subscription recovers it — e.g. a terminal STALE
   * SUBSCRIBE_REJECT, the table's output schema changed (#45).
   */
  requestReload(): void;
}

/**
 * Build a {@link PanelHost} backed by the shell's view-state map: `initialViewState` reads the panel's
 * entry, `setViewState` writes it and notifies (the shell debounces the save), and a fresh
 * {@link PanelSelection} is created per panel. `reload` routes {@link PanelHost.requestReload} to the
 * shell's panel-reload machinery (the caller closes over the owning panel id).
 */
export function createPanelHost(
  viewKey: string,
  viewState: Map<string, unknown>,
  onChange: () => void,
  reload: () => void
): PanelHost {
  return {
    initialViewState: viewState.get(viewKey),
    setViewState(state: unknown): void {
      viewState.set(viewKey, state);
      onChange();
    },
    selection: createPanelSelection(),
    link: createPanelLinkOverlay(),
    requestReload: reload,
  };
}
