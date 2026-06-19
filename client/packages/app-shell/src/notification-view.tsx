/**
 * Mounts the builtin notification panel (`view.sc-notifications`) into a Dockview panel: a React root
 * rendering {@link NotificationPanel} over the window's notification store. Like the form panel, this is
 * low-rate React UI (the toasts/sounds are the live surfaces); the grid inside hosts the data plane.
 */
import {
  NotificationPanel,
  type Notification,
  type NotificationActionData,
  type NotificationCenter,
} from '@soliscode/components';
import { createRoot } from 'react-dom/client';

export function mountNotificationPanel(
  container: HTMLElement,
  center: NotificationCenter,
  onAction?: (action: NotificationActionData, notification: Notification) => void
): () => void {
  const root = createRoot(container);
  root.render(<NotificationPanel center={center} onAction={onAction} />);
  return () => {
    // Defer so we never unmount synchronously inside a React render/commit (Dockview disposes panels).
    queueMicrotask(() => {
      root.unmount();
    });
  };
}
