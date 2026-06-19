import type { NotificationMessage } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { createNotificationRuntime, type NotificationSource } from './notification-runtime.js';
import type { ToastNotifier, ToastView } from './toast-presenter.js';

function fakeSource(): { source: NotificationSource; emit: (n: NotificationMessage) => void; subscribers: number } {
  const listeners = new Set<(n: NotificationMessage) => void>();
  return {
    source: {
      onNotification: (listener) => {
        listeners.add(listener);
        return () => listeners.delete(listener);
      },
    },
    emit: (n) => {
      for (const listener of listeners) {
        listener(n);
      }
    },
    get subscribers() {
      return listeners.size;
    },
  };
}

function fakeNotifier(): { notifier: ToastNotifier; shown: ToastView[] } {
  const shown: ToastView[] = [];
  return {
    notifier: { show: (v) => shown.push(v), showOverflow: () => undefined, dismissOverflow: () => undefined },
    shown,
  };
}

function message(overrides: Partial<NotificationMessage> = {}): NotificationMessage {
  return {
    kind: 'notification',
    id: 'n-1',
    severity: 'warning',
    title: 'Order filled',
    body: '',
    eventClass: 'notification.fill',
    actions: [],
    ts: 0,
    ...overrides,
  };
}

describe('notification runtime', () => {
  it('ingests a server NOTIFICATION into the store, toasts it, and plays its sound', () => {
    const src = fakeSource();
    const notifier = fakeNotifier();
    const played: string[] = [];
    const runtime = createNotificationRuntime({
      source: src.source,
      notifier: notifier.notifier,
      player: { play: (ref) => played.push(ref) },
      sounds: [{ eventClass: 'notification.fill', asset: 'fill.mp3' }],
    });

    src.emit(message());

    expect(runtime.center.list().map((n) => n.id)).toEqual(['n-1']);
    expect(runtime.center.list()[0]).toMatchObject({ origin: 'server', severity: 'warning', body: undefined });
    expect(notifier.shown.map((v) => v.title)).toEqual(['Order filled']);
    expect(played).toEqual(['fill.mp3']);
  });

  it('dedupes by id across windows (store) and stops on dispose', () => {
    const src = fakeSource();
    const notifier = fakeNotifier();
    const runtime = createNotificationRuntime({
      source: src.source,
      notifier: notifier.notifier,
      player: { play: () => undefined },
    });

    src.emit(message({ id: 'dup' }));
    src.emit(message({ id: 'dup' })); // duplicate id
    expect(runtime.center.list()).toHaveLength(1);
    expect(notifier.shown).toHaveLength(1);

    runtime.dispose();
    expect(src.subscribers).toBe(0);
    src.emit(message({ id: 'after' }));
    expect(runtime.center.list().some((n) => n.id === 'after')).toBe(false);
  });
});
