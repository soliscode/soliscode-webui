import type { NotificationActionData, NotificationSeverity } from '@soliscode/connection';

import type { Notification, NotificationCenter } from './notification-center.js';
import { createToastPolicy, type ToastPolicy } from './toast-policy.js';

/** A toast the presenter asks the notifier to render. {@code onClose} frees the policy's visible slot. */
export interface ToastView {
  key: string;
  severity: NotificationSeverity;
  title: string;
  body?: string;
  actions: { label: string; onClick: () => void }[];
  onClose: () => void;
}

/**
 * The surface that actually renders toasts (AntD in production, a fake in tests). Kept narrow so the
 * presenter's rate-limit/overflow/focus logic is testable without a DOM.
 */
export interface ToastNotifier {
  show(view: ToastView): void;
  /** Open or live-update the single overflow-group toast ("N more…"); click opens the panel. */
  showOverflow(count: number, onClick: () => void): void;
  dismissOverflow(): void;
}

export interface ToastPresenterOptions {
  center: NotificationCenter;
  notifier: ToastNotifier;
  policy?: ToastPolicy;
  /** Toasts show only in the focused window (notification-center.md). Default always-focused. */
  isFocused?: () => boolean;
  /** Invoked when the overflow group toast is clicked (open the notification panel). */
  openPanel?: () => void;
  /** Dispatch a notification row action (open-view / ack). */
  onAction?: (action: NotificationActionData, notification: Notification) => void;
  now?: () => number;
}

/**
 * Drives toasts from the store (notification-center.md): each newly-arrived notification is admitted by
 * the {@link ToastPolicy}; admitted ones render as toasts, the rest collapse into one live-updating
 * overflow-group toast. Toasts appear only in the focused window. Returns a disposer.
 */
export function createToastPresenter(options: ToastPresenterOptions): () => void {
  const { center, notifier } = options;
  const policy = options.policy ?? createToastPolicy();
  const isFocused = options.isFocused ?? (() => true);
  const now = options.now ?? (() => Date.now());
  // Seed from the current backlog so we don't toast notifications that predate this presenter.
  let seen = new Set<string>(center.list().map((n) => n.id));

  const handleChange = (): void => {
    // onChange carries no delta; toast only notifications not seen before, in arrival (oldest-first) order.
    const current = center.list();
    const fresh: Notification[] = [];
    for (const notification of current) {
      // Backfilled history (#51) is panel-only: mark it seen without ever toasting it — a reconnect
      // heal must not replay a toast storm for notifications that already happened.
      if (!seen.has(notification.id) && !notification.backfill) {
        fresh.push(notification);
      }
    }
    // Rebuild `seen` to exactly the current ids: bounds memory and drops evicted ids (a redelivery of an
    // evicted notification re-toasts, which is correct — it is new to the UI again).
    seen = new Set(current.map((n) => n.id));

    if (fresh.length === 0) {
      return; // an ack/ackAll change — nothing new to toast
    }
    fresh.reverse(); // store is newest-first; admit oldest-first

    // An unfocused window never toasts (avoids N-window storms); the store + panel still hold them.
    if (!isFocused()) {
      return;
    }

    for (const notification of fresh) {
      if (policy.admit(notification.severity, now()) === 'show') {
        notifier.show({
          key: notification.id,
          severity: notification.severity,
          title: notification.title,
          body: notification.body,
          actions: notification.actions.map((action) => ({
            label: action.label,
            onClick: () => {
              options.onAction?.(action, notification);
            },
          })),
          onClose: () => {
            policy.release(notification.severity);
          },
        });
      }
    }

    const overflow = policy.overflowCount();
    if (overflow > 0) {
      notifier.showOverflow(overflow, () => {
        options.openPanel?.();
        policy.reset();
        notifier.dismissOverflow();
      });
    }
  };

  return center.onChange(handleChange);
}
