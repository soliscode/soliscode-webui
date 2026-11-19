# Forms Engine

**Package**: `@soliscode/components` (export `SolisForm`, `CommandForm`).

## Responsibility

Generates AntD forms from command parameter declarations in the Application Definition, runs
client-side validation that mirrors the server's rules, submits through the `CommandTracker`,
and renders the full command lifecycle inline — including `field_errors` mapped back onto
fields. Implements the `form` view type and the grid's cell-editor validation reuse.

## Public interface

```ts
interface CommandFormProps extends PanelHostProps {
  command: CommandDefinition;            // doc 07 "commands" entry (params, timeoutMs, roles)
  layout?: FormLayoutConfig;             // from form-view config: sections, columns (ADR-0055 D5)
  initialValues?: Record<string, unknown>;   // e.g. from selected grid row (multi-view panels)
  onResult?: (payload: unknown) => void;
}
// Field type mapping is extensible:
registerFieldType(type: string, f: FieldFactory): void;
registerCompositeField(name: string, c: CompositeFieldComponent): void; // ui.widget override
interface FieldFactory {
  component: React.ComponentType<FieldProps>;
  rules(param: ParamDeclaration): AntdRule[];      // client-side mirror of server validation
  toWire(value: unknown, param: ParamDeclaration): unknown;  // e.g. decimal → string
}
```

## Internal design

**Metadata → form generation.** A `CommandDefinition.params[]` array (doc 07) drives generation:
each param resolves a `FieldFactory` from the registry by `type` (or `ui.widget` hint), producing
an `AntD Form.Item` with label (`title` or id), rules, and the mapped control. Form-view config
supplies layout (`sections` with `columns` 1..4, every param placed once, ADR-0055 D5); absent config
falls back to declaration order, single column. A param's `visibleWhen`/`requiredWhen`/`enabledWhen`
(on the command, ADR-0055 D1) are evaluated on every change; a form view may also edit one row
(ADR-0055 D7). The form is plain React/AntD — forms are low-rate UI, squarely in the
React-owned layer (doc 05).

**Field type mapping (defaults).**

| Param type | Control | Wire format |
|------------|---------|-------------|
| `string` | `Input` / `TextArea` (ui hint) | string |
| `enum` | `Select` (`Segmented` ≤ 4 values) | string |
| `int64` | `InputNumber` (integer, string-safe beyond 2^53) | string or number |
| `decimal` | `InputNumber` with precision | **string** (never float — doc 08 examples) |
| `boolean` | `Switch` / `Checkbox` | boolean |
| `timestamp` | `DatePicker showTime` | epoch millis |
| `tableRef` (ui hint) | typeahead `Select` backed by a `QUERY` | key value |

**Client-side validation mirroring server rules.** Rules derive *only* from the same declaration
the server validates against (`required`, `minimum`/`maximum`, enum membership, type coercion) —
nothing hand-written, so client and server can't drift within a metadata version. Validation
runs on blur + submit (AntD rules); passing client validation is advisory — the server remains
authoritative (doc 09), and a server reject is rendered identically to a client failure.

**Submission lifecycle.** Submit → AntD `validateFields` → `toWire` conversion →
`CommandTracker.submit(command.id, params, {timeoutMs})`. The submit button and form reflect the
handle's state machine inline (L5 visibility):

- `sent` — button enters loading, fields disabled (no double-submit).
- `acked` — subtle "processing" hint with server timestamp.
- `result` — success state; per config: reset, close panel, or show result payload summary.
- `reject` — `field_errors[]` map to `form.setFields([{name: fe.field, errors:[fe.message]}])`;
  unmatched entries and the top-level `message` render in a form-level `Alert`. Fields re-enable.
- `timeout` — form-level alert "no response — outcome unknown" with explicit *no auto-retry*
  wording (idempotency is the application's concern); re-enable.

Rejects/timeouts also `raise()` into the [notification-center](notification-center.md) — never
toast-only, always inline (doc 05 error handling).

**Composite/custom fields.** `registerCompositeField` adds named widgets (e.g. a
symbol-side-qty order strip) that own several params: they receive the relevant
`ParamDeclaration[]` and the AntD form instance, and must route `field_errors` to their internal
controls via the same param ids. `registerFieldType` adds whole new param types for app-specific
metadata (validated server-side by the publishing schema).

**Grid editor reuse.** The grid's cell editing ([grid](grid.md)) reuses `FieldFactory.rules` and
`toWire` for single-param inline edits, so a value rejected in a form is rejected identically in
a cell.

## Interactions

- [data-layer](data-layer.md): `CommandTracker` submission and lifecycle states.
- Protocol (doc 08): `COMMAND` → `COMMAND_ACK`/`COMMAND_RESULT`/`COMMAND_REJECT{field_errors}`/
  `COMMAND_TIMEOUT`; `QUERY` for typeahead fields.
- Metadata (doc 07): `commands[].params`, form-view config; roles hide unauthorized commands
  (server authoritative).
- [layout-manager](layout-manager.md): mounted via panel host contract for `form` views;
  draft values may persist in `viewState` (config opt-in).
- [notification-center](notification-center.md), [settings-framework](settings-framework.md),
  [theme-engine](theme-engine.md) (AntD ConfigProvider supplies styling).

## Failure modes

- Unknown param type (newer metadata than client): field renders as read-only JSON input with a
  warning — form remains submittable only if the param is optional; otherwise disabled with a
  "reload panel" hint (matches METADATA_UPDATE breaking-change posture).
- `field_errors` naming mismatch: unmatched errors are never dropped — they aggregate in the
  form-level alert.
- Disconnect mid-flight: tracker yields `timeout{disconnected}`; form shows outcome-unknown.
- Role revoked between render and submit: server `COMMAND_REJECT{UNAUTHORIZED}` renders like any
  reject; catalog refresh then hides the command.

## Performance notes

Forms are off the data plane; no per-frame work. Generation is memoized per
(command id, metadata version). L5: ack/reject rendering is a direct tracker callback → setState,
well within p95 150 ms after frame receipt. L3: validation runs on blur/submit, never per
keystroke on heavy rules.

## Testing notes

Unit: declaration→field mapping table, rule derivation vs a shared fixture also run against the
server validator (same JSON cases both sides — drift test, Q3 spirit), `toWire` precision cases
(int64/decimal as strings). Component: lifecycle rendering per tracker state, `field_errors`
mapping incl. unmatched, composite field routing. Playwright: submit→reject→fix→result flow
against the simulator's order command.
