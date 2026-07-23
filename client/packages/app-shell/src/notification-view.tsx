/**
 * Mounts the builtin notification panel (`view.sc-notifications`) into a Dockview panel: registers
 * {@link NotificationPanel} to render through the app-shell's ONE React tree via the {@link MountPortal}
 * seam (issue #49) — no per-panel React root, inheriting the shell's `ConfigProvider`. Like the form
 * panel, this is low-rate React UI (the toasts/sounds are the live surfaces); the grid inside hosts the
 * data plane.
 */
import {
  NotificationPanel,
  type Notification,
  type NotificationActionData,
  type NotificationCenter,
  type NotificationThemeSource,
} from '@soliscode/components';

import type { MountPortal } from './portal-mount.js';

export function mountNotificationPanel(
  container: HTMLElement,
  center: NotificationCenter,
  viewKey: string,
  mountPortal: MountPortal,
  onAction?: (action: NotificationActionData, notification: Notification) => void,
  theme?: NotificationThemeSource
): () => void {
  const host = document.createElement('div');
  host.className = 'sc-notification-portal-host';
  host.style.cssText = 'height:100%;min-height:0;overflow:auto';
  container.replaceChildren(host);
  const portal = mountPortal(viewKey, host);
  portal.render(<NotificationPanel center={center} onAction={onAction} theme={theme} />);
  // Unregister ONLY on dispose (never empty the host — see form-view).
  return () => {
    portal.dispose();
  };
}
