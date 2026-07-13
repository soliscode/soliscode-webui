/**
 * The seam that lets a low-rate React panel (form, notification) render through the app-shell's ONE React
 * tree instead of owning a per-panel `createRoot` (issue #49). A panel's imperative `mount` creates a host
 * element inside its Dockview container and calls {@link MountPortal} to register it; the app-shell then
 * `createPortal`s the panel's node into that host — inside its `ConfigProvider`, so AntD is themed for
 * free, with no per-panel root lifecycle and no microtask unmount.
 */
import type { ReactNode } from 'react';

/**
 * Registers a portal host (a div inside a Dockview panel container), keyed by viewKey, and returns a
 * handle: `render` (re-)paints the node in place — O8 re-adoption reuses the same host, preserving form
 * state — and `dispose` drops the slot. `dispose` MUST NOT empty the host: React 19 throws unmounting a
 * portal after an external `replaceChildren` of its target (Dockview detaching the leaf later is fine).
 * Stable across renders.
 */
export type MountPortal = (
  viewKey: string,
  host: HTMLElement
) => {
  render: (node: ReactNode) => void;
  dispose: () => void;
};
