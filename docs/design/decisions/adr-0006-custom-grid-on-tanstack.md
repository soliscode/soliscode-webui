# ADR-0006 — Custom Grid on TanStack Table + TanStack Virtual

**Status**: Accepted
**Date**: 2026-06-12

## Context

The grid is the framework's most demanding component: viewport-windowed views over 25k–100k
subscribed rows (C3), delta-driven cell updates at panel cadences of 10–30/sec (L6) without
blocking input (L3) or breaking the client CPU/memory budgets (R2, client R1 budget), with
hierarchical rows, editing, changed-cell flash, and theming via the two-axis CSS-variable system.
The defining rendering rule applies in full: **the data plane bypasses React** — cell DOM is
updated imperatively from PanelStore deltas
([05-frontend-architecture](../system/05-frontend-architecture.md)). Server-side windowing means
the grid never sorts or filters; it renders server-ordered viewport rows and applies indexed
`DELTA`s. All dependencies must be OSI-approved (A2, Q1).

## Decision

Build a **custom grid** in `@soliscode/components` on two headless OSI-licensed libraries:

- **TanStack Table** (MIT) provides the headless column/sort/filter/group *model* — column
  definitions, visibility, ordering, header state — with no rendering opinion.
- **TanStack Virtual** (MIT) provides row virtualization for the viewport + overscan window.
- Rendering is ours: cell renderers register imperative update functions keyed by
  `(rowKey, columnId)`; changed-cell flash via CSS class toggling batched per frame; pooled row
  elements for add/remove/reorder; hierarchical rows render the server-flattened tree
  (depth + expand state), with expand/collapse sent as `SUBSCRIBE_UPDATE`.
- Scope is split to manage risk R1: **M1 ships the read-only fast path** (the milestone gate
  measures it against L1/L3/R2); **M6 ships the full grid** (editing, trees, accessibility per Q5).

## Alternatives considered

- **AG Grid Community.** Rejected: the features this framework needs most — tree data, row
  grouping, and the server-side row model (the natural fit for server-side windowing) — are
  AG Grid **Enterprise** features under a commercial, non-OSI license, excluded by A2/Q1.
  Community edition would leave us re-implementing exactly the hard parts on top of a large
  dependency whose internal rendering loop we don't control.
- **Glide Data Grid (MIT).** Rejected: canvas-based rendering delivers excellent raw throughput,
  but conflicts with the chosen theming model (two-axis CSS custom properties — canvas must
  re-implement token consumption), complicates rich cell editing and per-cell flash styling, and
  weakens DOM-based accessibility paths (Q5). A strong choice for a different architecture; a
  poor fit for this one.
- **Fully bespoke grid (no TanStack).** Rejected: the headless table model (column state, sort
  descriptors, grouping model) is commodity logic TanStack maintains well; rewriting it adds
  effort to an already R1-risky component without performance benefit, since TanStack stays off
  the per-delta hot path.

**Documented fallback (risk R1, [15-open-questions-and-risks](../system/15-open-questions-and-risks.md)):**
if the M1 milestone gate slips badly on grid effort, **re-evaluate AG Grid Community plus a
custom tree/grouping layer** — accepting Community's rendering loop and writing windowing/tree
logic around it — rather than continuing to sink time into the bespoke fast path. This fallback
is part of the decision, not an afterthought.

## Consequences

**Positive**: full control of the per-delta render path (the only way the L3/R2 numbers were
shown to be reachable); zero license exposure; theming and density tokens apply natively; the
table model (columns/sort/filter state) is maintained upstream.

**Negative**: the grid is the project's largest single component-engineering effort (R1 scored
M×H); editing, trees, and accessibility on a bespoke grid are a deep well — hence the two-version
scoping and the explicit fallback; we own keyboard navigation and ARIA semantics ourselves (Q5).

**Follow-up obligations**: M1 gate measures grid render cost under the standard load model;
client memory (R1 budget) verified via Playwright/CDP in CI (risk R10); grid component design
maintained at `components/frontend/grid.md`; revisit this ADR at the M1 gate per the fallback.
