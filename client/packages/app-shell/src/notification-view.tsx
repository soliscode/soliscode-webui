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
import type { ThemeEngine } from '@soliscode/theme';
import { createRoot } from 'react-dom/client';

import { ThemedAntdRoot } from './themed-root.js';

export function mountNotificationPanel(
  container: HTMLElement,
  center: NotificationCenter,
  theme: ThemeEngine,
  onAction?: (action: NotificationActionData, notification: Notification) => void
): () => void {
  const root = createRoot(container);
  // Wrap in the app's live AntD theme — this root is outside the shell's ConfigProvider (issue #64).
  root.render(
    <ThemedAntdRoot engine={theme}>
      <NotificationPanel center={center} onAction={onAction} />
    </ThemedAntdRoot>
  );
  return () => {
    // Defer so we never unmount synchronously inside a React render/commit (Dockview disposes panels).
    queueMicrotask(() => {
      root.unmount();
    });
  };
}
