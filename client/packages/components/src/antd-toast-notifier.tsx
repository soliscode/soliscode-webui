import type { NotificationSeverity } from '@soliscode/connection';
import { Button, notification } from 'antd';

import type { ToastNotifier, ToastView } from './toast-presenter.js';

/**
 * The production {@link ToastNotifier}: renders toasts via AntD's `notification` API, styled by severity
 * (the `sc-toast-<severity>` class carries the `--sc-sev-*` tokens). `critical` maps to AntD's `error`
 * type but keeps its own class. The overflow group is one keyed, sticky toast whose body click opens the
 * panel. `onClose` (fired when a toast dismisses) frees the policy's visible slot via the presenter.
 */
const OVERFLOW_KEY = 'sc-notification-overflow';

const TYPE_BY_SEVERITY: Record<NotificationSeverity, 'info' | 'success' | 'warning' | 'error'> = {
  info: 'info',
  success: 'success',
  warning: 'warning',
  error: 'error',
  critical: 'error',
};

export interface AntdToastNotifierOptions {
  /** AntD toast duration in seconds; 0 keeps it until dismissed. Default 4.5. */
  durationSec?: number;
}

export function createAntdToastNotifier(options: AntdToastNotifierOptions = {}): ToastNotifier {
  const duration = options.durationSec ?? 4.5;
  return {
    show(view: ToastView) {
      // AntD fires onClose on duration-expiry and manual close, but NOT on programmatic destroy() — so
      // an action-button dismissal must release the policy's visible slot itself. Guard exactly-once so
      // the two paths can't double-release.
      let released = false;
      const release = (): void => {
        if (!released) {
          released = true;
          view.onClose();
        }
      };
      notification.open({
        key: view.key,
        type: TYPE_BY_SEVERITY[view.severity],
        message: view.title,
        description: view.body,
        duration,
        className: `sc-toast sc-toast-${view.severity}`,
        onClose: release,
        btn:
          view.actions.length > 0 ? (
            <>
              {view.actions.map((action) => (
                <Button
                  key={action.label}
                  size="small"
                  onClick={() => {
                    action.onClick();
                    release();
                    notification.destroy(view.key);
                  }}
                >
                  {action.label}
                </Button>
              ))}
            </>
          ) : undefined,
      });
    },

    showOverflow(count, onClick) {
      notification.open({
        key: OVERFLOW_KEY,
        type: 'info',
        message: `${String(count)} more notification${count === 1 ? '' : 's'}`,
        description: 'Open the notification panel to review.',
        duration: 0, // sticky until clicked or dismissed
        className: 'sc-toast sc-toast-overflow',
        onClick,
      });
    },

    dismissOverflow() {
      notification.destroy(OVERFLOW_KEY);
    },
  };
}
