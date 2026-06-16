/**
 * PanelRegistry: the framework-agnostic bookkeeping for the panels open in a layout — which panels
 * exist (in insertion order), which one is active, and change notification. It holds no React and no
 * Dockview; the {@link LayoutHost} controller drives Dockview from it, and workspace save/restore
 * reads/writes it. Panel content (the view it hosts, its params) is opaque here — the registry only
 * tracks identity and order so opening the same id twice focuses the existing panel, never duplicates.
 */

export interface PanelSpec {
  /** Stable panel id, unique within the layout. Re-opening the same id focuses the existing panel. */
  id: string;
  /** Tab title shown by the dock. */
  title: string;
  /** Identifies the content the panel hosts (e.g. a view id). Opaque to the registry. */
  contentId: string;
  /** Content parameters (e.g. the resolved view config). Opaque to the registry. */
  params?: Record<string, unknown>;
}

export class PanelRegistry {
  private readonly panels = new Map<string, PanelSpec>();
  private readonly listeners = new Set<() => void>();
  private activeId: string | undefined;

  /**
   * Opens a panel, or focuses it if its id is already open. Returns true when a new panel was added,
   * false when an existing one was focused (the caller skips creating a duplicate dock panel).
   */
  open(spec: PanelSpec): boolean {
    const isNew = !this.panels.has(spec.id);
    if (isNew) {
      this.panels.set(spec.id, spec);
    }
    this.activeId = spec.id;
    this.notify();
    return isNew;
  }

  /** Closes a panel. Returns true if it was open. Clears/advances the active id if it was active. */
  close(id: string): boolean {
    if (!this.panels.has(id)) {
      return false;
    }
    this.panels.delete(id);
    if (this.activeId === id) {
      // Fall back to the most recently inserted remaining panel, matching dock tab behavior.
      const remaining = [...this.panels.keys()];
      this.activeId = remaining.at(-1);
    }
    this.notify();
    return true;
  }

  has(id: string): boolean {
    return this.panels.has(id);
  }

  get(id: string): PanelSpec | undefined {
    return this.panels.get(id);
  }

  /** All open panels in insertion order. */
  list(): PanelSpec[] {
    return [...this.panels.values()];
  }

  size(): number {
    return this.panels.size;
  }

  active(): string | undefined {
    return this.activeId;
  }

  /** Marks a panel active (no-op for an unknown id). */
  setActive(id: string): void {
    if (this.panels.has(id) && this.activeId !== id) {
      this.activeId = id;
      this.notify();
    }
  }

  /** Removes every panel (e.g. before restoring a saved workspace). */
  clear(): void {
    if (this.panels.size === 0 && this.activeId === undefined) {
      return;
    }
    this.panels.clear();
    this.activeId = undefined;
    this.notify();
  }

  /** Subscribe to any change (open/close/active). Returns an unsubscribe function. */
  onChange(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  private notify(): void {
    for (const listener of this.listeners) {
      listener();
    }
  }
}
