# Notification Center

**Package**: `@soliscode/components` (store and sound engine are React-free submodules).

## Responsibility

Receives server `NOTIFICATION` frames and client-raised notifications into one store, presents
them as severity-styled toasts (rate-limited, with overflow grouping), as the framework-provided
notification panel view, and as sounds via a single AudioContext with per-class throttles.
Optionally bridges to the Web Notifications API for background windows.

## Public interface

```ts
interface Notification {                     // mirrors the NOTIFICATION payload (doc 08)
  id: string; severity: 'info'|'success'|'warning'|'error'|'critical';
  title: string; body?: string; eventClass: string; ts: number;
  actions?: NotificationAction[];            // e.g. open-panel, ack
  origin: 'server'|'client'; ack?: { by: 'user'; ts: number };
}
interface NotificationCenter {
  raise(n: ClientNotification): string;       // client-originated (command rejects, errors)
  ack(id: string): void;  ackAll(filter?: SeverityFilter): void;
  list(): Readonly<Notification[]>;           // bounded ring, newest first
  onChange(cb: () => void): Unsubscribe;
}
interface SoundEngine {
  configure(map: SoundMapEntry[]): void;      // metadata "sounds" + user overrides
  play(eventClass: string): void;             // throttled; no-op if unmapped/muted
  setMuted(muted: boolean): void;
}
```

## Internal design

**Notification store.** A Zustand store (application-state domain, doc 05) holding a bounded
ring (default 500; oldest evicted) plus unack counters by severity. Inputs: `NOTIFICATION`
frames routed from the connection layer (session-scoped, fanned to all windows — the store
dedupes by `id` so multi-window shows each once per window without double-counting acks, which
sync via the worker bridge) and `raise()` from client code (command reject/timeout surfaces,
error boundaries, connection banners). Ack state is client-session-local in MVP.

**Backfill heal (#51).** The **worker** owns the heal loop (once per session, not once per
window): when `WELCOME`/`RESUMED` arrives with the `"notification-recovery"` capability, and
again on each `NOTIFICATION_GAP`, it issues a correlated `NOTIFICATIONS_GET` and fans the
returned history to every window as notification messages flagged `backfill: true` (doc 08
§Notification recovery — resumed sessions heal too, because fan-out skips detached sessions).
Backfilled items take a **ts-ordered merge** path into the store: inserted by `ts` into the
newest-first ring (never blindly unshifted at the head), deduped by `id` against live items —
healing is idempotent and never reorders the panel. Backfill is **panel-only**: no toast, no
sound, no unack-counter storm distinct from a live item's (a backfilled item still counts as
unacked — it was never seen — but presents silently).

Two delivery races are closed structurally, with no delivery-ready handshake:

- **Boot race** — the heal fires on `WELCOME`, but a window's notification runtime subscribes in
  a React effect after mount, and `onNotification` had no replay — and a StrictMode remount
  DISPOSES the first runtime (store and all) and mounts a fresh one, so a flush-once buffer would
  hand the history to a store that is then thrown away. The connection client keeps a **bounded
  window-side replay ring** (store-capacity-sized, permanent): every notification message rides
  it, and each newly-attached listener gets it replayed `backfill`-flagged (history to the new
  subscriber, panel-only, id-deduped by its store) — the same replay contract the worker gives a
  late-attaching port. Fixes live-before-mount, heal-before-mount, and remount-after-flush alike.
- **Late window** — a window opened mid-session attaches a fresh port after the heal already ran
  and after live notifications flowed. The worker keeps a **bounded session notification backlog**
  (id-deduped, ts-ordered, store-capacity-sized): live `NOTIFICATION`s append to it as they fan
  out, and heal results merge into it — so it is the session's convergent history, not just the
  last heal. Each newly attached port gets the backlog replayed `backfill`-flagged (panel-only,
  no toast/sound replay); the id-dedupe makes the replay idempotent for windows that already have
  the items.

**Toast presentation.** AntD `notification` API styled by severity tokens (`--sc-sev-*`).
Discipline (doc 05): toasts are *additional* — command failures always appear inline at the
submission site and in the panel; never toast-only. Rate limiting: a token bucket per window
(default 5 toasts / 10 s, at most 4 visible at once — framework settings, overridable at app
scope per features/notifications-and-sounds.md T5); when exhausted, new toasts collapse into a
single **overflow group** toast ("12 more notifications…", live-updating count, click opens the
notification panel).
`critical` severity bypasses the bucket but still groups beyond 3 simultaneous. Toasts show only
in the focused window (worker tells who's focused) to avoid 8-window toast storms.

**Notification panel.** A framework-registered panel (`panel.sc-notifications`, a `table` view),
mounted by INTERCEPTION: `openWith`/`resolveMount` recognise the id and mount the view directly,
returning before `mountPanel` — so it has no panel header, no link controls and no instance id, and
cannot be linked. That is fine for this panel and **not** the only shape a framework panel can take:
ADR-0032's panel-event log is an ordinary model panel with a builtin view type, precisely because it
must be linkable. See [app-shell](app-shell.md) §Framework panels. The panel itself is the standard
[grid](grid.md) bound to a **local table adapter**: an in-window
implementation of the `SubscriptionChannel`/PanelStore feed over the store contents (no server
subscription; sort/filter run locally since the table is small and bounded). Columns: ts,
severity (icon cell renderer), title, eventClass, ack state; severity filter and ack/ack-all in
the panel toolbar; row action invokes `actions[]` (e.g. open-panel).

**Sound engine.** One lazily-created `AudioContext` per window, but only the *focused* window
(or leader if none focused) plays — coordinated via the worker — so one event yields one sound.
The event-class map comes from metadata `sounds` entries (`event → default asset`,
`userCustomizable`), overlaid by user overrides stored as `soundRef` settings
([settings-framework](settings-framework.md)); assets are fetched once and decoded to
`AudioBuffer`s. Per-class throttle (default min 2 s between plays per `event_class`,
declaration-overridable) prevents fill-storm machine-gunning; a global mute setting and
per-class enable settings complete user control. Autoplay policy: the context unlocks on first
user gesture; sounds before unlock are dropped (counted, not queued).

**Web Notifications integration.** Permission-gated, opt-in via a global setting. When **all**
windows are hidden (visibility tracked through the worker), notifications at/above a configurable
severity also post a system `Notification`; click focuses the most recent window and opens the
notification panel. Falls back silently when permission is denied; never re-prompts outside the
settings surface.

## Interactions

- [connection](connection.md): `NOTIFICATION` frames in; worker-owned backfill heal
  (`NOTIFICATIONS_GET` on session establishment + `NOTIFICATION_GAP`, capability-gated, #51);
  focus/visibility coordination; ack sync.
- [data-layer](data-layer.md) / [forms-engine](forms-engine.md): CommandTracker reject/timeout →
  `raise()`.
- [grid](grid.md): renders the notification panel via the local table adapter.
- [settings-framework](settings-framework.md): mute, per-class sounds, Web Notification opt-in,
  toast rate parameters.
- [app-shell](app-shell.md): registers the built-in view; error boundaries `raise()`;
  notification interactions logged via `ACTION_LOG` (doc 10).
- Metadata (doc 07): `sounds` array.

## Failure modes

- Toast flood (alert storm): token bucket + overflow grouping bound DOM work; the store ring
  bounds memory; counts are never lost even when toasts are suppressed.
- Audio asset missing/decode failure: log once per asset, event-class falls back to silent —
  never throws into the data path.
- AudioContext locked (no gesture yet): drop + count; status hint in the settings dialog.
- Multi-window double-play/double-toast: focused-window election via worker; on election gap
  (worker restart) at-most-once is preferred — dropping a sound beats duplicating it.

## Performance notes

Notification volume is low-rate by design (server-side rate limits, doc 09); everything here is
application-state domain, off the data plane — no L3 exposure. Bounded ring and decoded-buffer
cache keep R1 impact negligible. Sound playback latency is sub-frame (pre-decoded buffers).
Supports L5 indirectly: command rejects reach the panel even when toasts are rate-limited.

## Testing notes

Unit: ring eviction, dedupe, ack sync reducer, token bucket + overflow-group counting, per-class
throttle with fake clock; backfill merge (#51): ts-ordered insert into a part-filled ring, dedupe
against live ids, no toast/sound on backfilled items, capability-gated fetch triggers
(fresh WELCOME, resumed, gap). Component: toast severity styling snapshots; notification panel via
grid with the local adapter (sort/filter/ack). Playwright: multi-window single-toast/single-sound
election, Web Notification flow with stubbed permission, autoplay-unlock behavior.
