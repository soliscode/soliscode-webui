# Notifications and Sounds

**Phase:** MVP

## Summary

A single notification pipeline receives server `NOTIFICATION` frames (raised by plugins or the
server) and client-raised notifications, classifies them by severity and event class, and fans
out to toasts, the notification panel, sounds, and (optionally) OS-level Web Notifications.
Architecture: [../system/05-frontend-architecture.md](../system/05-frontend-architecture.md)
(notifications and sounds); protocol:
[../system/08-protocol.md](../system/08-protocol.md).

## User stories

- As a trader, a fill plays a sound and shows a toast even while I look at another window.
- As a user, a burst of 50 notifications doesn't bury my screen in toasts.
- As a user, I review, filter, and acknowledge recent notifications in a panel.
- As a user, I assign my own sound to rejects and mute fills.

## Functional behavior

### Sources and model

- T1. Notification sources: (a) server-raised `NOTIFICATION {id, severity, title, body,
  event_class, ts, actions[]}` originating from plugins or framework events; (b) client-raised
  notifications (command failures, connection events, framework errors) entering the same store
  with the same shape.
- T2. Severity model: `info | success | warning | error | critical`. Severity controls toast
  styling (theme severity tokens), default toast duration, default sound class, and panel
  filtering. `critical` toasts are sticky until dismissed or acked.
- T3. Notifications are kept in a bounded in-memory store (default 500, FIFO eviction)
  replicated per window and kept consistent through the SharedWorker bridge (dedup by `id`,
  ack-state sync — [../components/frontend/notification-center.md](../components/frontend/notification-center.md));
  each has ack state (unacked/acked).

### Toasts

- T4. Toasts render via AntD notification primitives styled by severity, in the focused window
  (or the window the triggering panel lives in, for panel-scoped events).
- T5. Rate limiting: a per-window token bucket (default 5 new toasts per 10 s) with at most N
  toasts visible at once (default 4). When the bucket is exhausted, new toasts collapse into a
  single grouped toast — "12 more notifications…" (live-updating count) — that opens the
  notification panel on click. `critical` severity bypasses the bucket but still groups beyond 3
  simultaneous ([../components/frontend/notification-center.md](../components/frontend/notification-center.md)).
  Suppressed toasts still enter the store and play at most one grouped sound.
- T6. `actions[]` render as toast buttons (e.g. "Open blotter" → open-panel, command actions gated
  by role); the same actions appear in the panel row.

### Notification panel

- T7. The notification panel is a framework-provided table view (a standard grid over the
  notification store): columns time, severity, title, body, source/event class, ack state.
- T8. Panel features: filter by severity and event class, text search, ack one / ack all
  (acked rows de-emphasize; ack state is per-session in MVP), unacked-count badge on the panel
  tab and on the shell's notification bell.
- T9. Command failures always appear in the panel in addition to their inline surface — never
  only as a toast.

### Sounds

- T10. Sound map: `event_class → sound asset`. The Application Definition's `sounds[]` block
  declares event classes, shipped default assets, and whether each is `userCustomizable`.
- T11. The framework ships default assets for built-in classes (e.g. `notification.info`,
  `notification.error`); apps add classes like `notification.fill` with their own defaults.
- T12. User customization in settings ([settings.md](settings.md)): per event class choose
  default / none (mute) / an alternative from the published asset list; plus a master
  sounds-enabled toggle and volume. Stored as user settings, applied live.
- T13. Playback uses a single shared `AudioContext` (owned by one window, coordinated via the
  worker so multi-window sessions play each sound once). Per-class throttle: at most one play per
  class per throttle window (default 1 s); bursts beyond it are coalesced. The context unlocks on
  first user gesture per browser autoplay policy; sounds before unlock are dropped silently with
  a one-time hint.
- T14. **Web Notifications API** (optional, permission-gated setting, default off): when no app
  window has focus, `warning+` notifications also raise an OS notification; clicking focuses the
  app and opens the notification panel.

## Non-functional notes

- L3 (toast/sound dispatch is low-rate chrome work; bursts are rate-limited before touching the
  DOM). D2 (notifications are non-conflatable events — never dropped, only batched/grouped).
  Q4 (notification ack and action clicks are audited user actions). R1 (bounded store).
  Q5 (toasts are screen-reader announced via live regions; severity is never conveyed by color
  alone — icons accompany).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): `sounds[]`
(`event`, `default` asset, `userCustomizable`); notification-bearing `actions[]` reference views
and commands by id (role-gated). Toast rate-limit defaults are framework settings overridable at
app scope. The notification panel is opened like any view via `menus[]`.

## Out of scope

- Persistent notification inbox UX and cross-session ack history (MVP ack is per-session). The
  server keeps only a short bounded notification history for reconnect/login backfill
  ([../components/backend/notification-service.md](../components/backend/notification-service.md))
  — delivery healing, not an inbox; read/ack state is never server truth in MVP.
- User-defined alert conditions — see [alerts.md](alerts.md) (Phase 2).
- Email/mobile push channels.
