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
  List<NotificationRecord> recent(String userId, String appId, int limit);  // panel backfill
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

**Persistence.** Events with a non-session audience are also written (async, bounded — same
discipline as audit, Q4-style observable loss) to a `notification(user_id?, role?, app_id,
event_json, server_ts)` history. `recent()` backs the panel on reconnect/login; retention is
short (default 7 days / 200 per user) and trimmed by the repository retention job. Delivery
state (read/dismissed) is client-side panel state stored in settings, not server truth.

**Delivery semantics.** At-least-once toward connected, entitled sessions (a notification raised
during a resume window rides the resume buffer or is healed by `recent()` backfill); no
acknowledgement protocol — notifications are informative, and anything requiring guaranteed
action belongs in a table the client subscribes to. Duplicate suppression at the client by
notification `id`.

## Interactions

Session Manager (registry, entitlements, ORDERED enqueue), Conflation Scheduler (batched ordered
delivery), Plugin Host / Transport SPI (plugin-raised intake), Repository (history), client
notification center + sounds (doc 07).

## Failure modes

- History write failure: delivery proceeds; loss is counted, not silent.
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
plugin burst coalescing.
