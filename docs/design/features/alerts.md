# Alerts

**Phase:** Thin MVP (display only); alert *definition* is Phase 2

## Summary

Alerting — "tell me when the price crosses X" — is deliberately thin in MVP. Alerts are simply
server-raised notifications: a plugin (or, in Phase 2, a metadata-defined condition) detects the
condition server-side and emits a `NOTIFICATION` with an alert event class. The MVP client
contributes no alert engine; it provides display, sounds, and acknowledgment via the existing
notification pipeline ([notifications-and-sounds.md](notifications-and-sounds.md)). There is no
MVP UI for users to define alert conditions.

## User stories

- As a trader, when the server-side alert my admin configured fires, I get a toast, a sound, and
  a row in the notification panel — even if I'm looking at another window. (MVP)
- As a user, I define "alert me when AAPL last > 190" myself. (Phase 2)

## Functional behavior

### MVP

- T1. Alerts arrive as `NOTIFICATION` frames with `event_class` values under the `alert.*`
  namespace and appropriate severity; they flow through the standard pipeline: toast, sound map,
  notification panel, optional Web Notification.
- T2. The notification panel filters by `alert.*` event classes, so an "Alerts" filtered view is
  available without new components.
- T3. Alert sounds and toast behavior are user-customizable per event class like any other class
  ([notifications-and-sounds.md](notifications-and-sounds.md) T12).
- T4. How alerts are raised in MVP is a server/plugin concern: a data-source plugin or downstream
  system evaluates conditions and emits notifications. The framework ships no condition engine.

### Phase 2

- T5. Metadata-defined alert conditions: declarations binding a CEL condition over a table's
  records to a notification template (event class, severity, message with field interpolation),
  evaluated server-side in the view engine; fires respect per-key rearm/hysteresis settings to
  avoid storms.
- T6. User-defined alerts: a framework form for creating personal alert conditions on entitled
  tables, persisted server-side per user, manageable (list/enable/disable/delete) from a
  framework view.

## Non-functional notes

- D2 (alert notifications are non-conflatable events — delivered, possibly batched, never
  dropped), Q4 (alert acknowledgment audited). Phase 2 evaluation cost rides the view-engine
  budget (R3) and the CEL performance question (OQ4,
  [../system/15-open-questions-and-risks.md](../system/15-open-questions-and-risks.md)).

## Metadata/config surface

MVP: only `sounds[]` entries and notification actions for `alert.*` event classes
([../system/07-metadata-schema.md](../system/07-metadata-schema.md)). Phase 2 adds an `alerts`
metadata block (condition, table ref, template, rearm policy, `requiredRoles`) — shape to be
specified with the Phase 2 design.

## Out of scope

- Any MVP client-side condition evaluation or alert-authoring UI.
- Alert escalation policies, schedules, or delivery channels beyond the notification pipeline.
