# Chart type: Gauge

**Phase:** Phase 2 (#123). **Binding:** single-value.
Part of the charts feature area ([../charts.md](../charts.md) — shared streaming, status,
theming, and metadata behavior apply); T-numbers are globally scoped to the charts area.

## Functional behavior

- T16. **Gauge** (#123, the first non-cartesian type — it defines the single-value binding):
  a `gauge` view renders ONE bound value as a dial. Binding
  `gauge: { keyValue, column, min?, max?, unit? }` — `keyValue` is the **key column's typed
  value as a string** (deliberately NOT named rowKey: a RecordKey string and a key column's
  value are distinct concepts in this framework), selecting the row whose single declared key
  column equals it. Publish validation: the bound table must declare **exactly one** `key`
  entry (keyless and composite-key tables rejected — the key→column derivation must be
  unambiguous) and, for source tables, that entry and `column` must be declared columns with
  `column` of a **numeric type** (the validator's column index widens from an id-set to
  id→type to check this — the first step of the deferred column-ref hardening; both checks are
  skipped for virtual tables, which have no static schema); `keyValue` non-empty;
  `xAxis`/`series` NOT required for this type; and BOTH link overlay reactions
  (`consumes[].reaction: "resubscribe" | "filter"`) are rejected on gauge views (the
  subscription filter IS the row binding — a single-value dial has no scope for a link to
  re-point). `min < max` is validated (defaults 0/100); `unit` is a short
  display suffix on the dial label (a static axis annotation — deliberately not a doc-07
  `format` id, which format VALUES; one dial shows both). Current-value semantics: each delta
  replaces the dial value — no history, no append; values outside `[min,max]` pin the needle
  at the bound while the value label shows the actual reading. Before the first value arrives
  (or if the bound row never materializes — a data-plane fact no publish check can see) the
  dial renders an explicit **awaiting-value** state (no needle, em-dash label) — never a fake 0.
  A gauge has **no cartesian chrome** — no axes, zoom slider, or legend bands (the #112/#117
  strip layout does not apply); the dial + value label fill the panel.

## Mechanism and guards

Implementation design: [components/frontend/charts](../../components/frontend/charts.md)
§Internal design — the `registerChartOptionBuilder` non-cartesian seam, the **server-filtered one-row
subscription** (an unfiltered `[0,0]` window is the first row in record-key order — the #123
design-review blocker), `GaugeFeed`'s bound-row matching, and the filter's place in the readopt
identity. Metadata schema: [doc 07](../../system/07-metadata-schema.md) (metadataVersion 1.3).
Cross-language accept/reject parity: `metadata/vectors/charts`. The binding is a validated
field new in **metadataVersion 1.3** (the ADR-0023 precedent: added validated surface bumps
the minor; the 1.3 validator also relaxes the `xAxis`/`series` requirement for this type
only, and the client honors the binding only from 1.3 — the pins precedent).

## Consumers

demo-system's **System Gauges** panel ([modules/demo-system-app](../../modules/demo-system-app.md)
§Slice 2b) — the demo's first multi-view panel: CPU total % and memory used % dials.
