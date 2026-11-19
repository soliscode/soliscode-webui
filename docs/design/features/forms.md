# Fields and Forms

**Phase:** MVP

## Summary

The forms engine generates fields and forms from metadata: a `type: "form"` view references
a command and lays out its parameters; field types, bounds, and required-ness come from the
command's param schema, so the client validation mirrors exactly what the server enforces.
Submission runs the SWP command lifecycle with inline status. Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (state model);
commands: [../system/08-protocol.md](../system/08-protocol.md).

## User stories

- As a trader, I submit an order and see sent → acked → filled-or-rejected inline, with a
  rejected field highlighted.
- As an app author, I add a command in metadata and get a working, validated form with no client
  code.
- As a user, mistakes are caught as I type, before anything goes to the server.

## Functional behavior

### Field catalog

- T1. Field types map 1:1 to command param types
  ([../system/07-metadata-schema.md](../system/07-metadata-schema.md)): `string` (text input,
  optional pattern/length), `enum` (select or segmented control for ≤ 4 values), `int64`/`int32`
  (numeric input with `minimum`/`maximum` stepper), `decimal` (decimal-safe input — value handled
  as string/scaled int per OQ6, never IEEE float — with precision/scale and tick-size support),
  `boolean` (switch/checkbox), `timestamp` (date-time picker, displayed in the user's zone,
  transmitted as epoch).
- T2. Param declarations drive field config: `required`, default value, `minimum`/`maximum`,
  enum `values`, title/placeholder/help text, and `sensitive` (masked input; excluded from audit
  params per doc 09).
- T3. Fields render with AntD Form components themed by the active tokens; the same field catalog
  is reused by grid inline editors ([tables.md](tables.md) T14) and by the settings framework.

### Validation

- T4. Client-side validation mirrors the server's rules — type coherence, required, bounds, enum
  membership — generated from the same param schema, evaluated on change/blur with inline
  messages. Submit is disabled while invalid.
- T5. Client validation is advisory; the server re-validates before routing (authoritative).
  Any server-side validation failure arrives as `COMMAND_REJECT` with `field_errors[]` and is
  rendered exactly like a local error on the named fields (covers rules the client cannot know).
- T6. Cross-field rules beyond the param schema (e.g. limit price required when type=LIMIT) are
  declared on the **command param** (metadataVersion 1.34, ADR-0055 D1) as action expressions over
  `params.<id>`: `visibleWhen` (hidden: not shown, validated, sent or required; the server strips a
  value sent for it), `requiredWhen` (required, enforced by the **server** too) and `enabledWhen` (read-only, still sent). Every surface
  that renders the command applies them; a rule that reads or builds a value longer than 4096 rejects
  the submission (an evaluation budget, ADR-0055 D3); publish checks that each reads only params of its command and
  that `visibleWhen` has no cycle (ADR-0055 D2–D4).

### Command lifecycle UX

- T7. Submit sends `COMMAND {command_ref, correlation, params}` via the CommandTracker; the form
  enters **sent** state: submit disabled, inline spinner, fields read-only.
- T8. `COMMAND_ACK` → **acked** ("accepted, working…") shown within L5 budget.
  `COMMAND_RESULT` → **success** state with result summary; the form resets or closes per view
  config (`onSuccess: reset | close | keep`, 1.34; `close` closes the panel, ADR-0055 D6).
- T9. `COMMAND_REJECT` → **rejected**: `field_errors[]` map to inline field messages; the
  top-level reject message shows in the form's status area; fields re-enable for correction.
  Rejects also log to the notification panel (never toast-only), as do timeouts, including for a
  command still in flight when its form unmounts (ADR-0055 D8).
- T10. `COMMAND_TIMEOUT` (per the command's `timeoutMs`) → **unknown outcome**: explicit warning
  with the command's metadata-supplied guidance string (`unknownOutcomeGuidance`,
  [../system/07-metadata-schema.md](../system/07-metadata-schema.md); risk R12 — no silent retry;
  resubmission is a deliberate user act with a duplicate warning).
- T11. The full lifecycle state per correlation is observable by the embedding view (grids show
  pending cells; order entry shows the status strip) — one CommandTracker serves all surfaces.

### Form surfaces

- T12. **Standalone form views**: `type: "form"` opens as a Panel (e.g. order entry docked
  in the layout), with layout config from the view config: `config.layout.sections[]`, each with a
  `title`, `columns` (1..4) and the `fields` it places, every param exactly once (1.34, ADR-0055 D5).
- T13. **Embedded forms**: views may embed a form bound to a command (e.g. order-entry strip in a
  watchlist; a dialog raised from a context-menu command). Embedded instances may be pre-filled
  from row context via param mappings (`{"symbol": "row.symbol"}`).
- T14. Draft values persist in panel view state only where the view declares
  `persistDraft: true` (default off; sensitive fields never persist).
- T15. Keyboard: full tab order, Enter submits when valid (configurable off for trading safety),
  Escape clears focus/cancels dialogs (Q5).
- T16. **Editing a row**: a form view may declare a `table`, view `params` under the record view's
  one-row rules, and `config.load` (param ← column). It loads the row once per scope; a later change
  to a mapped value the user has not matched shows a "changed since it was loaded" notice with Reload,
  a deleted row disables submit, and a re-scope remounts the form (1.34, ADR-0055 D7).

## Non-functional notes

- L5 (ack/reject visible p95 < 150 ms excl. downstream — sent→acked transition is the measured
  hop), L3 (typing latency while streaming), L4 (server routing overhead), D1 (commands ride the
  highest-priority lane), Q4 (submissions audited with `sensitive` params redacted), Q5
  (labels/ARIA on all generated fields; error messages programmatically associated).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): `commands[]` (params with
types/bounds/required, `timeoutMs`, `requiredRoles`, guidance strings) and form view config
(layout, param mappings, `onSuccess`, `persistDraft`, the row-edit `table`/`params`/`load`); the
conditional rules (T6) are on the command's params. The same command
declaration drives server validation, the standalone form, embedded forms, and grid editors.

## Out of scope

- Multi-step wizards and form-to-form navigation flows (composable later from view config).
- File-upload field type.
- Client-side custom validation code (declarative CEL only; anything more is a plugin/server rule).
