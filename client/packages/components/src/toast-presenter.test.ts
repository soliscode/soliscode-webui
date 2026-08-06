import type { NotificationSeverity } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { createNotificationCenter, type Notification } from './notification-center.js';
import { createToastPolicy } from './toast-policy.js';
import { createToastPresenter, type ToastNotifier, type ToastView } from './toast-presenter.js';

function server(id: string, severity: NotificationSeverity = 'info'): Notification {
  return { id, severity, title: id, eventClass: 'e', ts: 0, actions: [], origin: 'server' };
}

function fakeNotifier(): {
  notifier: ToastNotifier;
  shown: ToastView[];
  overflowCount: () => number;
  clickOverflow: () => void;
} {
  const shown: ToastView[] = [];
  let overflow = -1;
  let onOverflowClick: (() => void) | undefined;
  return {
    notifier: {
      show: (view) => shown.push(view),
      showOverflow: (count, onClick) => {
        overflow = count;
        onOverflowClick = onClick;
      },
      dismissOverflow: () => {
        overflow = -1;
      },
    },
    shown,
    overflowCount: () => overflow,
    clickOverflow: () => onOverflowClick?.(),
  };
}

describe('toast presenter', () => {
  it('marks a backfilled notification seen without toasting it (#51)', () => {
    const center = createNotificationCenter();
    const fake = fakeNotifier();
    createToastPresenter({ center, notifier: fake.notifier, now: () => 0 });

    center.ingestBackfill({ ...server('healed'), ts: 100 });
    expect(fake.shown).toHaveLength(0); // healed history never replays as a toast storm

    center.ingest({ ...server('live'), ts: 200 });
    expect(fake.shown.map((t) => t.key)).toEqual(['live']); // live items still toast normally
  });

  it('toasts new notifications and collapses the rest into the overflow group', () => {
    const center = createNotificationCenter();
    const fake = fakeNotifier();
    createToastPresenter({
      center,
      notifier: fake.notifier,
      policy: createToastPolicy({ capacity: 5, maxVisible: 4 }),
      now: () => 0,
    });
    for (let i = 0; i < 10; i += 1) {
      center.ingest(server(`n-${String(i)}`));
    }
    expect(fake.shown).toHaveLength(4);
    expect(fake.overflowCount()).toBe(6);
  });

  it('does not toast the backlog that predates the presenter', () => {
    const center = createNotificationCenter();
    center.ingest(server('old-1'));
    center.ingest(server('old-2'));
    const fake = fakeNotifier();
    createToastPresenter({ center, notifier: fake.notifier });
    center.ingest(server('new-1'));
    expect(fake.shown.map((v) => v.key)).toEqual(['new-1']); // only the post-creation arrival
  });

  it('does not toast in an unfocused window', () => {
    const center = createNotificationCenter();
    const fake = fakeNotifier();
    createToastPresenter({ center, notifier: fake.notifier, isFocused: () => false });
    center.ingest(server('a'));
    expect(fake.shown).toHaveLength(0);
  });

  it('toasts each notification once (ack changes do not re-toast)', () => {
    const center = createNotificationCenter();
    const fake = fakeNotifier();
    createToastPresenter({ center, notifier: fake.notifier });
    center.ingest(server('a'));
    center.ack('a'); // a store change, but no new notification
    expect(fake.shown).toHaveLength(1);
  });

  it('overflow click opens the panel and resets the group', () => {
    const center = createNotificationCenter();
    const fake = fakeNotifier();
    let opened = 0;
    const policy = createToastPolicy({ capacity: 1, maxVisible: 1 });
    createToastPresenter({
      center,
      notifier: fake.notifier,
      policy,
      openPanel: () => {
        opened += 1;
      },
      now: () => 0,
    });
    center.ingest(server('a')); // shown
    center.ingest(server('b')); // overflow
    expect(fake.overflowCount()).toBe(1);
    fake.clickOverflow();
    expect(opened).toBe(1);
    expect(policy.overflowCount()).toBe(0);
  });

  it('forwards a row action to onAction', () => {
    const center = createNotificationCenter();
    const fake = fakeNotifier();
    const types: string[] = [];
    createToastPresenter({
      center,
      notifier: fake.notifier,
      onAction: (action) => types.push(action.type),
    });
    center.ingest({
      ...server('a'),
      actions: [{ type: 'open-view', label: 'Go', target: 'view.x' }],
    });
    fake.shown[0]?.actions[0]?.onClick();
    expect(types).toEqual(['open-view']);
  });
});
