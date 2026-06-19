import type { NotificationSeverity } from '@soliscode/connection';

/**
 * Toast admission policy (notification-center.md; features/notifications-and-sounds.md T5). A pure,
 * clock-injectable token bucket with a concurrency cap and overflow grouping — the React-free core the
 * AntD presenter drives. Decisions:
 *
 * - Non-critical: consume a token (bucket: {@code capacity} tokens, refilled at capacity/{@code windowMs})
 *   AND a visible slot ({@code maxVisible}); if either is exhausted the toast is collapsed into the
 *   overflow group (the count the presenter renders as "N more…").
 * - {@code critical}: bypasses the token bucket and the non-critical visible cap so an alert is never
 *   rate-limited away, but still caps at {@code maxCriticalVisible} simultaneous; beyond that it overflows.
 * - {@code release} frees a slot when a toast closes; {@code reset} clears the overflow count (the user
 *   opened the panel, acknowledging the group).
 */
export type ToastOutcome = 'show' | 'overflow';

export interface ToastPolicy {
  admit(severity: NotificationSeverity, atMs: number): ToastOutcome;
  release(severity: NotificationSeverity): void;
  overflowCount(): number;
  reset(): void;
}

export interface ToastPolicyOptions {
  /** Token bucket size; also the burst ceiling. Default 5. */
  capacity?: number;
  /** Window over which {@code capacity} tokens refill. Default 10_000ms (→ 5 toasts / 10s). */
  windowMs?: number;
  /** Max non-critical toasts visible at once. Default 4. */
  maxVisible?: number;
  /** Max critical toasts visible at once (criticals bypass the bucket). Default 3. */
  maxCriticalVisible?: number;
}

function posInt(value: number | undefined, fallback: number): number {
  return value !== undefined && Number.isFinite(value) && value >= 1 ? Math.floor(value) : fallback;
}

export function createToastPolicy(options: ToastPolicyOptions = {}): ToastPolicy {
  const capacity = posInt(options.capacity, 5);
  const windowMs = posInt(options.windowMs, 10_000);
  const maxVisible = posInt(options.maxVisible, 4);
  const maxCriticalVisible = posInt(options.maxCriticalVisible, 3);
  const refillPerMs = capacity / windowMs;

  let tokens = capacity;
  let lastMs = Number.NEGATIVE_INFINITY; // first admit just anchors the clock (bucket starts full)
  let visible = 0;
  let criticalVisible = 0;
  let overflow = 0;

  const refill = (atMs: number): void => {
    if (lastMs === Number.NEGATIVE_INFINITY) {
      lastMs = atMs;
      return;
    }
    if (atMs > lastMs) {
      tokens = Math.min(capacity, tokens + (atMs - lastMs) * refillPerMs);
      lastMs = atMs;
    }
  };

  return {
    admit(severity, atMs) {
      refill(atMs);
      if (severity === 'critical') {
        if (criticalVisible < maxCriticalVisible) {
          criticalVisible += 1;
          return 'show';
        }
        overflow += 1;
        return 'overflow';
      }
      if (tokens >= 1 && visible < maxVisible) {
        tokens -= 1;
        visible += 1;
        return 'show';
      }
      overflow += 1;
      return 'overflow';
    },

    release(severity) {
      if (severity === 'critical') {
        if (criticalVisible > 0) {
          criticalVisible -= 1;
        }
      } else if (visible > 0) {
        visible -= 1;
      }
    },

    overflowCount() {
      return overflow;
    },

    reset() {
      overflow = 0;
    },
  };
}
