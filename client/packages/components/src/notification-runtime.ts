import type { NotificationActionData, NotificationMessage } from '@soliscode/connection';

import {
  createNotificationCenter,
  type Notification,
  type NotificationCenter,
} from './notification-center.js';
import { createSoundEngine, type SoundEngine, type SoundPlayer } from './sound-engine.js';
import type { SoundDeclaration } from './sound-map.js';
import { createToastPresenter, type ToastNotifier } from './toast-presenter.js';

/** The minimal connection surface the runtime needs (a window's NOTIFICATION feed). */
export interface NotificationSource {
  onNotification(listener: (notification: NotificationMessage) => void): () => void;
}

export interface NotificationRuntimeOptions {
  source: NotificationSource;
  notifier: ToastNotifier;
  player: SoundPlayer;
  sounds?: SoundDeclaration[];
  isFocused?: () => boolean;
  openPanel?: () => void;
  onAction?: (action: NotificationActionData, notification: Notification) => void;
}

/** The per-window notification subsystem: the store, the sound engine, and the toast presenter. */
export interface NotificationRuntime {
  center: NotificationCenter;
  sound: SoundEngine;
  dispose(): void;
}

/**
 * Composes the per-window notification pipeline (notification-center.md): server NOTIFICATION frames are
 * ingested into the store (which the toast presenter and panel observe) and routed to the sound engine
 * by event class. One per window; {@link NotificationRuntime.dispose} unsubscribes everything.
 */
export function createNotificationRuntime(
  options: NotificationRuntimeOptions
): NotificationRuntime {
  const center = createNotificationCenter();
  const sound = createSoundEngine({
    player: options.player,
    mapOptions: { declarations: options.sounds ?? [] },
  });
  // Presenter subscribes to the store before any ingest, so the first arrival is toasted.
  const disposeToasts = createToastPresenter({
    center,
    notifier: options.notifier,
    isFocused: options.isFocused,
    openPanel: options.openPanel,
    onAction: options.onAction,
  });
  const isFocused = options.isFocused ?? (() => true);
  const unsubscribe = options.source.onNotification((message) => {
    const notification = {
      id: message.id,
      severity: message.severity,
      title: message.title,
      body: message.body || undefined,
      eventClass: message.eventClass,
      ts: message.ts,
      actions: message.actions,
      origin: 'server' as const,
    };
    // Backfilled history (#51) is panel-only: ts-ordered merge, no toast (the presenter skips the
    // flag), no sound — a reconnect heal must not machine-gun sounds for what already happened.
    if (message.backfill) {
      center.ingestBackfill(notification);
      return;
    }
    const accepted = center.ingest(notification);
    // Sound only for a genuinely-new notification (a duplicate id was already heard) and only in the
    // focused window (one event → one sound; exact-once cross-window election is deferred).
    if (accepted && isFocused()) {
      sound.play(message.eventClass);
    }
  });

  return {
    center,
    sound,
    dispose() {
      unsubscribe();
      disposeToasts();
      options.player.dispose?.();
    },
  };
}
