# ADR-0013 — React 19 + TypeScript Client Stack

**Status**: Accepted
**Date**: 2026-06-12

## Context

The client is a metadata-driven application shell with extreme update rates in its panels: up to
25k/sec logical row updates peak per heavy user (C5), 10–30 visual updates/sec per panel (L6),
input response p95 < 50 ms while streaming (L3), ≤ 25% of one core (R2) and ≤ 500 MB per heavy
profile (client R1 budget). The component framework must serve two very different layers: chrome
(menus, dialogs, forms, settings — low-rate, structure-heavy) and the data plane (grid cells,
chart series — high-rate, structure-stable). The codebase is a pnpm monorepo of eight packages
plus apps ([12-monorepo-layout](../system/12-monorepo-layout.md)), maintained by a solo developer
with AI agents (A10). All dependencies must be OSI-approved (A2, Q1).

## Decision

- **React 19 + TypeScript (strict)**, built with **Vite**, organized as **pnpm workspaces with
  Turborepo** task caching. Vitest per package; Playwright for browser suites.
- **The defining rendering rule: the data plane lives outside React.** React renders chrome and
  panel structure; high-rate updates flow through plain-TypeScript `PanelStore`s into imperative
  cell/series updaters, batched on `requestAnimationFrame`
  ([05-frontend-architecture](../system/05-frontend-architecture.md)). This rule — not the
  framework choice — is how L3 and R2 are met, and every component decision (ADR-0006, ADR-0007)
  is downstream of it.
- **Ant Design for chrome only**: menus, dialogs, forms, toasts — never data components. AntD is
  bridged to the two-axis CSS-variable token system at exactly one seam (`@soliscode/theme`),
  containing risk R8.
- **Zustand for application/UI state**: workspace/layout tree, open panels, theme, settings,
  notifications, connection status — low-rate state that fits React. Streaming data state stays
  in PanelStores; server-owned durable state is fetched/persisted via SWP. Three state domains,
  deliberately not unified.

## Alternatives considered

- **Angular / Vue / Svelte / SolidJS.** Rejected: SolidJS's fine-grained reactivity is genuinely
  attractive for this workload, but the data plane bypasses the framework regardless — so
  framework reactivity buys little here, while React's ecosystem (Dockview, TanStack, AntD,
  testing tooling) and AI-assisted-development familiarity (A10) buy a lot. Angular and Vue
  offer no offsetting advantage for a chrome-only role.
- **Streaming data through React state (any framework).** Rejected: reconciliation per delta at
  C5 rates violates L3/R2 by orders of magnitude; this is the defining rule's whole point.
- **Redux (Toolkit) for app state.** Rejected: with the data plane outside the store, app/UI
  state is small and simple; Zustand provides it without action/reducer ceremony or context
  providers per window.
- **MUI / Chakra / Mantine for chrome.** Rejected: AntD's enterprise-density components (complex
  forms, tables-of-settings, cascading menus) best match the genre; the CSS-variable bridge
  isolates the choice so it is replaceable at one seam if R8 materializes.
- **Nx instead of Turborepo; npm/yarn instead of pnpm.** Rejected: pnpm's strict node_modules
  suits a multi-package workspace; Turborepo's task graph + caching is sufficient and lighter
  than Nx for eight packages.

## Consequences

**Positive**: mainstream stack with the deepest component/tooling ecosystem; strict TypeScript +
generated protocol types (ADR-0004) give end-to-end type safety; the three-domain state model
keeps each kind of state in a tool shaped for it; chrome-only AntD keeps the data plane fully
owned.

**Negative**: the data-plane rule is a discipline, not a compiler guarantee — nothing stops a
contributor from putting row data in React state except review and the perf gates; imperative
cell/series updaters forgo React DevTools introspection for the hottest UI; AntD bundle weight
is carried for chrome alone.

**Follow-up obligations**: lint rules/ArchUnit-style import checks where expressible (e.g.
`@soliscode/components` data renderers must not import Zustand stores); Long Animation Frames +
synthetic input probes enforce L3 in CI; client R1/R2 budgets measured via Playwright/CDP (risk
R10). (Expression-language concerns — CEL — are server-side and out of scope here.)
