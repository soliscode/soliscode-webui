/**
 * The per-panel host a view-mounter receives at mount time (doc 05). It carries the panel's persisted
 * view state synchronously — so a panel restores sort/filter/expansion BEFORE it opens its
 * subscription, not via a corrective update after — and a `setViewState` to persist changes, which the
 * shell debounces into a workspace autosave.
 */

/** A view-mounter's handle to its panel's persisted state. */
export interface PanelHost {
  /** This panel's persisted view state, available synchronously at mount (undefined when none). */
  readonly initialViewState: unknown;
  /** Persist this panel's view state; the shell schedules a debounced workspace autosave. */
  setViewState(state: unknown): void;
}

/**
 * Build a {@link PanelHost} backed by the shell's view-state map: `initialViewState` reads the panel's
 * entry, and `setViewState` writes it and notifies (the shell debounces the save).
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
  };
}
