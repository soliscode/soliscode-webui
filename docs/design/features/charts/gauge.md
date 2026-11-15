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
  id→type to check this — the first step of the column-ref hardening; since #272 both checks also
  run on virtual tables, against their compiled output schema); `keyValue` non-empty;
  `xAxis`/`series` NOT required for this type, and from metadata 1.30 refused, with the history keys
  `seriesKey`/`seriesCap`/`historyDepth`/`maxPoints` (doc 16 G2, #348; below 1.30 they stay accepted
  and ignored); and BOTH link overlay reactions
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
- T19. **The dial names itself** (#132). When the gauge's region carries a name — the view's
  declared `title`, the same string the framework caption uses (#131) — the dial DRAWS it rather
  than letting a DOM band above the region carry it, at the shared top-level
  `titlePosition: "top" | "bottom"` (default `bottom` — named for the view TITLE it renders, since
  in this doc "label" already means the value readout), horizontally centered on the dial's
  vertical axis and tucked tight against the arc. A separate full-width band costs 24–30px of a
  region that is mostly whitespace already, and left-aligns a name over a radially symmetric dial;
  drawing it on the canvas costs **no** region height and centers it where the eye already is.
  - The band does not simply disappear: the region keeps its caption element as an
    **accessible-name-only** node (visually hidden, zero height), so the ARIA region naming from
    #131 T18 survives intact — canvas text has no accessible name
    ([layout-and-windowing.md](../layout-and-windowing.md) T20 generalizes this "the view owns its
    visible label" seam).
  - A long name **truncates with an ellipsis** against a width bound (canvas text has no CSS
    ellipsis and ECharts leaves it unbounded — measured, it runs to the region edge); the bound is
    geometry-derived, not a flat fraction of the region (T20). The full string survives as the
    region's accessible name on the hidden caption.
  - The dial **claims** the name while it is actually drawing it, and the caption hides only for
    as long as that claim holds. An errored or placeholder gauge (terminal subscribe reject,
    unsupported type, dropped binding) draws nothing, so the caption becomes visible again — a
    region that cannot draw its own name must never end up anonymous, which is the whole point of
    #131. A live claim beats a view-TYPE predicate: it tracks what is on screen rather than what
    the metadata says should be.
  - The name is the REGION's name, so it follows the same rule as the caption: a dial draws it
    only when its panel shows **more than one view**. A single-view gauge panel is named by its
    tab, exactly as T15 (#131) has it — one panel, one name.
- T20. **The dial fills its region** (#132). Bounds are measured, not guessed (echarts 6.1
  `GaugeSeries` defaults `radius: '75%'`, `center: ['50%','50%']`, arc `225°→-45°`): at the demo's
  ~380×390 dial the default leaves 53px above the arc and 93px below, and the 90° wedge under the
  arc is dead space. The type therefore renders at `radius: '88%'` with the center nudged **away**
  from the labelled side (`['50%','46%']` for a bottom label, `['50%','56%']` for a top one,
  plain `['50%','50%']` when the region has no name at all), and places the label at
  `title.offsetCenter` `[0,'80%']` / `[0,'-108%']`. Measured at three region shapes (380×390,
  620×190, 240×430) neither the arc nor the label clips, and the label stays clear of the value
  readout and the tick numbers.
  - The truncation bound is **derived from the same geometry**, not from region width alone. A
    bottom label sits at `cy + 0.8r`, just past the arc's endpoint tips at `cy + 0.707r` and
    horizontally BETWEEN them, so its free span is about `1.4r` — at 620×190 that is ~118px while
    85% of the region is 527px, i.e. a flat fraction would let a long name overprint the arc ends.
    A bottom label is therefore bounded by `min(0.85·W, 1.4·r)`; a top label sits clear above the
    arc, where the full `0.85·W` really is free. The no-collision claim above is asserted for a
    label AT its bound, not merely for the demo's short strings.
  - Vertical clearance for a bottom label is `0.093r`, so it holds while the region's smaller
    dimension is roughly ≥ 195px. The 620×190 shape sits deliberately just BELOW that line: its
    measured label box (147..163) and arc box (5..148) touch by ~1px — bounding boxes, not ink —
    which is exactly the boundary this rule predicts, and why the guard renders one shape above
    the threshold and one below rather than claiming clearance everywhere. That is
    the same small-region regime as #133 (the fixed-size value readout crowding the tick numbers —
    a PRE-EXISTING defect visible with no label at all, which the placement neither causes nor
    worsens); both want the same fix, deriving text sizes from the rendered radius, and #133 owns
    it.

The demo-system **System Gauges** panel changes appearance with NO metadata edit: its two views
already declare titles, so the band above each dial disappears and the dial draws the name. Opting
either dial into a top label (or pinning `bottom` explicitly) moves `demo-system.json` to
`metadataVersion` 1.5 — the demo module doc records the panel's shape. Its e2e keeps every #131
assertion (the caption's text, id and `aria-labelledby` survive hidden mode, which clips rather
than removing the node) and gains the zero-height contract plus the drawn-label geometry.

## Mechanism and guards

Implementation design: [components/frontend/charts](../../components/frontend/charts.md)
§Internal design — the `registerChartOptionBuilder` non-cartesian seam, the **server-filtered one-row
subscription** (an unfiltered `[0,0]` window is the first row in record-key order — the #123
design-review blocker), `GaugeFeed`'s bound-row matching, and the filter's place in the readopt
identity. Metadata schema: [doc 07](../../system/07-metadata-schema.md) (the binding at metadataVersion
1.3; the `titlePosition` it honors at **1.5**, T19).
Cross-language accept/reject parity: `metadata/vectors/charts`. The binding is a validated
field new in **metadataVersion 1.3** (the ADR-0023 precedent: added validated surface bumps
the minor; the 1.3 validator also relaxes the `xAxis`/`series` requirement for this type
only, and the client honors the binding only from 1.3 — the pins precedent). `titlePosition`
is likewise a validated field new in **metadataVersion 1.5**, honored by the client only from
1.5; below that the dial falls back to the default `bottom` placement, exactly as it does for a
value the validator would reject (ADR-0015 leniency).

## Consumers

demo-system's **System Gauges** panel ([modules/demo-system-app](../../modules/demo-system-app.md)
§Slice 2b) — the demo's first multi-view panel: CPU total % and memory used % dials.
