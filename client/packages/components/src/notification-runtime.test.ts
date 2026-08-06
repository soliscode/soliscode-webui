import type { NotificationMessage } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { createNotificationRuntime, type NotificationSource } from './notification-runtime.js';
import type { ToastNotifier, ToastView } from './toast-presenter.js';

function fakeSource(): {
  source: NotificationSource;
  emit: (n: NotificationMessage) => void;
  subscribers: number;
} {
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
    notifier: {
      show: (v) => shown.push(v),
      showOverflow: () => undefined,
      dismissOverflow: () => undefined,
    },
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

function fakePlayer(): {
  player: { play: (r: string) => void; dispose: () => void };
  played: string[];
  disposed: () => number;
} {
  const played: string[] = [];
  let disposeCount = 0;
  return {
    player: {
      play: (ref) => played.push(ref),
      dispose: () => {
        disposeCount += 1;
      },
    },
    played,
    disposed: () => disposeCount,
  };
}

const SOUNDS = [{ eventClass: 'notification.fill', asset: 'fill.mp3' }];

describe('notification runtime', () => {
  it('ingests a server NOTIFICATION into the store, toasts it, and plays its sound', () => {
    const src = fakeSource();
    const notifier = fakeNotifier();
    const player = fakePlayer();
    const runtime = createNotificationRuntime({
      source: src.source,
      notifier: notifier.notifier,
      player: player.player,
      sounds: SOUNDS,
    });

    src.emit(message());

    expect(runtime.center.list().map((n) => n.id)).toEqual(['n-1']);
    expect(runtime.center.list()[0]).toMatchObject({
      origin: 'server',
      severity: 'warning',
      body: undefined,
    });
    expect(notifier.shown.map((v) => v.title)).toEqual(['Order filled']);
    expect(player.played).toEqual(['fill.mp3']);
  });

  it('a backfill message is panel-only: stored ts-ordered, no toast, no sound (#51)', () => {
    const src = fakeSource();
    const notifier = fakeNotifier();
    const player = fakePlayer();
    const runtime = createNotificationRuntime({
      source: src.source,
      notifier: notifier.notifier,
      player: player.player,
      sounds: SOUNDS,
    });

    src.emit(message({ id: 'live', ts: 300 }));
    src.emit(message({ id: 'healed', ts: 100, backfill: true }));

    expect(runtime.center.list().map((n) => n.id)).toEqual(['live', 'healed']); // ts-ordered merge
    expect(runtime.center.list()[1]?.backfill).toBe(true);
    expect(notifier.shown.map((t) => t.key)).toEqual(['live']); // backfill never toasts
    expect(player.played).toHaveLength(1); // and never sounds (the live one already played)
  });

  it('stores but neither toasts nor plays in an unfocused window', () => {
    const src = fakeSource();
    const notifier = fakeNotifier();
    const player = fakePlayer();
    const runtime = createNotificationRuntime({
      source: src.source,
      notifier: notifier.notifier,
      player: player.player,
      sounds: SOUNDS,
      isFocused: () => false,
    });

    src.emit(message());

    expect(runtime.center.list()).toHaveLength(1); // still stored (panel/backfill)
    expect(notifier.shown).toHaveLength(0);
    expect(player.played).toEqual([]);
  });

  it('does not replay sound for a duplicate id, and tears down the player on dispose', () => {
    const src = fakeSource();
    const notifier = fakeNotifier();
    const player = fakePlayer();
    const runtime = createNotificationRuntime({
      source: src.source,
      notifier: notifier.notifier,
      player: player.player,
      sounds: SOUNDS,
    });

    src.emit(message({ id: 'dup' }));
    src.emit(message({ id: 'dup' })); // duplicate id
    expect(runtime.center.list()).toHaveLength(1);
    expect(notifier.shown).toHaveLength(1);
    expect(player.played).toEqual(['fill.mp3']); // one sound, not two

    runtime.dispose();
    expect(src.subscribers).toBe(0);
    expect(player.disposed()).toBe(1);
    src.emit(message({ id: 'after' }));
    expect(runtime.center.list().some((n) => n.id === 'after')).toBe(false);
  });
});
