# ADR-0007 — Apache ECharts Behind a Thin Streaming Wrapper

**Status**: Accepted
**Date**: 2026-06-12

## Context

Charts must render high-rate streaming series (market-style data at panel cadences per L6) inside
the client CPU/memory budgets (R2, R1 budget), across a broad catalog — time series, candlestick,
bar, pie, heatmap and more — because the framework serves metadata-defined applications whose
chart needs are not known in advance ([07-metadata-schema](../system/07-metadata-schema.md)). The
defining rendering rule applies: chart data updates must not flow through React reconciliation
([05-frontend-architecture](../system/05-frontend-architecture.md)). A heavy user may run many
chart panels across 4–8 windows (C2, risk R10), so per-instance overhead matters. Licensing must
be OSI-approved (A2, Q1).

## Decision

Use **Apache ECharts** (Apache-2.0) wrapped in a **thin streaming wrapper** in
`@soliscode/components`:

- The wrapper owns the ECharts instance imperatively; React mounts/unmounts it but never renders
  chart data. Series buffers live in the panel store; the per-window rAF scheduler flushes them.
- Streaming updates use **incremental `setOption` and `appendData`** per frame — never full
  option rebuilds; `lazyUpdate` is on; **animations are disabled on streaming series**.
- Downsampling (LTTB) is applied in the panel store when buffer length exceeds the panel width
  budget, bounding both render cost and memory (R10).
- Theming maps the two-axis CSS-variable tokens into ECharts theme objects at one seam.

## Alternatives considered

- **uPlot (MIT).** Rejected: outstanding raw performance for time-series lines — genuinely faster
  than ECharts on that case — but the chart catalog is deliberately narrow (line/area-centric).
  A metadata-driven framework can't tell application authors "only line charts"; shipping uPlot
  *plus* a second library for everything else doubles the wrapper surface and the theming seams.
  Remains a candidate as a specialized fast-path renderer if a specific SLO demands it.
- **Recharts / visx (MIT).** Rejected: both render through React (Recharts as components, visx as
  primitives), so every data tick becomes React reconciliation work — directly violating the
  data-plane rule and the L3/R2 budgets at streaming rates. Built for dashboards redrawn on
  state change, not for 10–30 updates/sec sustained per panel.
- **Highcharts.** Rejected on license alone: proprietary/commercial, non-OSI — excluded by A2/Q1
  regardless of technical merit.

## Consequences

**Positive**: one library covers the whole catalog with a single theming and wrapper seam;
incremental update APIs fit the delta-driven panel-store model; Apache-2.0 aligns with the
project license; canvas rendering keeps per-frame cost off the DOM.

**Negative**: ECharts is a large dependency (bundle weight — mitigated by modular imports of used
chart types); its full option model is far wider than the wrapper exposes, so the wrapper must
deliberately constrain usage to streaming-safe patterns; per-instance memory across many panels
needs watching (R10).

**Catalog governance (2026-08-12, #122/#123)**: the "full option model" exposure is governed
per-type — each new chart type is a tracked feature with a typed binding (features/charts.md
T2 catalog); cartesian types extend the per-series `registerChartType` seam, non-cartesian
types the whole-option `registerChartOptionBuilder` seam; the raw `echartsOptions`
pass-through stays subordinate to typed bindings (a later Phase-2 idea, not the default path).

**Follow-up obligations**: wrapper component design at `components/frontend/charts.md`; chart
panel memory measured in the Playwright/CDP budget suite (R1 budget, R10); benchmark the
streaming path at L6 max cadence in the M-milestone perf runs; keep uPlot noted as a contingency
fast path.
