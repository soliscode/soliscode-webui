# Notification Service

## Module

Hosted in `webui-session` (delivery/fan-out; doc 12 defines no dedicated module), persistence
via `webui-repository-spi`, plugin intake via `PluginContext.raiseNotification`
([plugin-spi](plugin-spi.md)).

## Responsibility

Produces and delivers server-originated `NOTIFICATION` frames ([08-protocol](../../system/08-protocol.md))
to entitled sessions: system events, plugin-raised events, and (Phase 2) metadata-defined
conditions. Keeps a bounded recent-notification history per user so the client's notification
panel can show what happened while disconnected.

## Public interface

```java
public interface NotificationService {
  void raise(NotificationEvent e);                       // any server-side producer
  // Panel backfill + gap healing (#51): the caller's recent history, newest first. Roles are the
  // session's entitlements snapshot — role-audience rows match against them at read time.
  List<NotificationEvent> recent(String userId, Set<String> roles, String appId, int limit);
  // #51: the endpoint served a NOTIFICATIONS_GET for this session — ends its overflow episode
  // (mailbox/episode state is session-keyed), so later drops raise a fresh NOTIFICATION_GAP.
  void healServed(String sessionId);
  void forget(String sessionId);                         // release mailbox on disconnect
}

record NotificationEvent(String id, Severity severity, String title, String body,
                         String eventClass,              // e.g. "client.update", "notification.fill"
                         Audience audience,              // ALL | roles | userIds | session
                         List<NotificationAction> actions, long ts) {}
```

## Internal design

**Sources.**

1. **System events**: rolling-upgrade notices (`client.update`, doc 11), drain warnings, idle
   warnings, plugin/table health summaries where user-facing.
2. **Plugin-raised**: `PluginContext.raiseNotification` on the adapter flows over the bus
   status/notification stream to UI servers; the plugin declares the `eventClass` (which keys
   client sounds/UX, doc 07 `sounds`) and an audience hint.
3. **Metadata-defined conditions (Phase 2)**: CEL predicates over tables evaluated in the View
   Engine raising notifications on transition — the intake path and `eventClass` contract are
   defined now so Phase 2 adds only the evaluator.

**Entitlement-aware fan-out.** `audience` is resolved against connected sessions: role audiences
use each session's entitlements snapshot (non-empty intersection, doc 09); user audiences match
subject id. Fan-out walks the session registry and enqueues per matching session — notifications
are an **ORDERED (non-conflatable) event class** (conflation-scheduler.md): delivered in order,
batched only, never last-value'd away (D2).

**Persistence (#51).** Events with a non-session audience are also written (async, bounded — same
discipline as audit, Q4-style observable loss: an `AsyncAuditSink`-shaped bounded writer that
never backpressures `raise`) to a `notification(id, user_id?, role?, app_id, event_json,
server_ts)` history (`NotificationHistoryRepository` SPI in `webui-repository-spi`; SQL impl +
Flyway migration in `webui-repository-sql`). One row per audience principal: `ALL` → a single
`(null, null)` row; `Roles` → one row per role; `Users` → one row per user; `Session` audiences
are ephemeral and never persisted. `recent(userId, roles, appId, limit)` reads newest-first
matching `ALL` rows ∪ the caller's role rows ∪ the caller's user rows, deduped by `id` (a
multi-role event stores N rows but reads once). Retention is short (default 7 days / 200 per
principal): a count trim rides the append path; a periodic sweep enforces the age bound.
Delivery state (read/dismissed) is client-side panel state stored in settings, not server truth.

**Gap signal (#51).** The per-session mailbox is bounded; overflow drops the newest delivery and
counts it. On the **first** drop of an overflow episode the service sends `NOTIFICATION_GAP`
**out-of-band** — bypassing the droppable mailbox, dispatched as its own one-shot task on the
delivery executor (never inline on the producer's `raise()` thread: `ResumableSession.send` is a
synchronous socket write, and a wedged session must not backpressure fan-out). An episode ends on
full drain **or** on serving a `NOTIFICATIONS_GET` for the session (the heal consumed the
signal), whichever first; later drops start a new episode → a new gap. Under sustained overload
that bounds the signal rate at one gap per heal round-trip — best-effort *visibility* of loss,
not delivery. The push is version-gated: only sessions that negotiated `>= 1.15` in HELLO ever
receive it (doc 08 §Notification recovery). `Session`-audience drops count toward the gap but are
not healable (never persisted) — session-audience is for ephemera whose value does not outlive
the moment.

**Delivery semantics.** At-least-once toward connected, entitled sessions; live delivery has two
bounded loss windows — mailbox overflow (slow client) and the fan-out's **detached-session skip**
(`METADATA_UPDATE`'s skip-and-refetch discipline: a resume window buffers no notification
frames) — both healed by the client's `recent()` backfill on session establishment (fresh AND
resumed) and on `NOTIFICATION_GAP`. No acknowledgement protocol — notifications are informative,
and anything requiring guaranteed action belongs in a table the client subscribes to. Duplicate
suppression at the client by notification `id` makes healing idempotent.

## Interactions

Session Manager (registry, entitlements, ORDERED enqueue), Conflation Scheduler (batched ordered
delivery), Plugin Host / Transport SPI (plugin-raised intake), Repository (history), client
notification center + sounds (doc 07).

## Failure modes

- History write failure: delivery proceeds; loss is counted, not silent. A later heal against a
  history missing that write is best-effort — the write-drop counter is the audit trail.
- Mailbox overflow: newest delivery dropped + counted; `NOTIFICATION_GAP` (once per episode)
  tells the session to heal. The gap frame itself is out-of-band and never dropped by the
  mailbox.
- Burst from a misbehaving plugin: per-source rate cap on `raiseNotification`; excess is
  coalesced into a summary notification ("N further events from src.x") rather than dropped
  silently.

## Performance notes

Volume is low by design; fan-out cost is O(connected sessions) per event and rides the ORDERED
batching path — no SLO of its own, but it must never starve the data lane (it shares CONTROL/
DATA lane policy under D1) nor be starved into silence (ORDERED events are never dropped, D2).

## Testing notes

Audience-resolution matrix (roles × users × sessions), ORDERED-delivery property under load
(no loss, order preserved), reconnect backfill consistency (live + `recent()` dedupe by id),
plugin burst coalescing. Recovery (#51): repository contract tests (H2 + Postgres — audience-row
fan-in, newest-first limit, retention trim), overflow → single `NOTIFICATION_GAP` per episode +
episode end on full drain AND on `healServed` (drops after a served heal raise a fresh gap),
version-gate (no gap push to a `< 1.15` session), end-to-end overflow → gap →
`NOTIFICATIONS_GET` → heal integration.
