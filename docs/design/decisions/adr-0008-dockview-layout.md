# ADR-0008 — Dockview for Docking Layout

**Status**: Accepted
**Date**: 2026-06-12

## Context

Every top-level window hosts one dock tree: tabbed Panels, splits, drag between groups, floating
groups — plus the Workspace model that serializes the whole layout (windows, dock trees, panel
state) for save/restore within L7/L8 budgets
([05-frontend-architecture](../system/05-frontend-architecture.md)). Selection criteria, in
order:

1. **Maintenance** — an actively maintained library; a solo-developer project (A10) cannot adopt
   an abandoned layout engine and inherit its bug backlog.
2. **Popout/floating groups** — first-class floating groups, complementing the framework's
   multi-top-level-window model (panels also move across real windows via the window registry).
3. **React fit** — clean React integration without owning panel content rendering (panels host
   grids/charts whose data plane bypasses React).
4. **Serialization** — a complete, stable layout (de)serialization API to back the Workspace
   model.
5. OSI-approved license (A2, Q1).

## Decision

Use **Dockview** (MIT) as the docking layout engine, integrated in `@soliscode/layout`:

- One Dockview instance per top-level window; panels are view-host components instantiated by
  the app shell from Application Definition metadata.
- Dockview's serialized layout becomes the `dockLayout` portion of the Workspace
  (`{windows: [{bounds, dockLayout}], panels: {...}}`); restore mounts panels without awaiting
  data (L7), then hydrates subscriptions asynchronously (L8).
- Floating groups are used within a window; cross-window moves serialize panel state, close, and
  reopen in the target window's dock tree.

## Alternatives considered

- **Golden Layout (MIT).** Rejected: the historical default for this UI genre, but maintenance
  has been stale for years (v2 activity sparse, long-open issues). Criterion 1 is disqualifying
  — adopting it means forking it eventually.
- **FlexLayout (rc-dock's sibling, MIT).** Rejected: actively maintained and React-native, but
  floating/popout group support and the serialization model are weaker fits than Dockview's, and
  its tab/border model maps less directly onto the panel chrome (status strips, header menus) the
  framework requires.
- **rc-dock (MIT).** Rejected: closest API analog to Dockview, but lower maintenance cadence and
  community activity, and floating-group behavior is less mature. No advantage over Dockview on
  any criterion.
- **Bespoke dock engine.** Rejected: docking is deep commodity UI (drag ghosting, drop targets,
  tab overflow, resize handles); building it would compound the custom-grid effort risk (R1
  pattern) for no differentiating value.

## Consequences

**Positive**: all four criteria met by one MIT dependency; serialization API maps directly onto
the Workspace model; floating groups + real multi-window support compose into the windowing UX
the requirements describe; React integration leaves panel internals alone.

**Negative**: Dockview is younger than Golden Layout — API evolution may require integration
updates; its theming is bridged into the two-axis CSS-variable token system at the
`@soliscode/layout` seam, which must track upstream style changes; dock-tree memory across 4–8
windows contributes to the client R1 budget (risk R10).

**Follow-up obligations**: pin and track Dockview versions deliberately; cover layout
serialize/restore round-trips and cross-window panel moves in the Playwright suite
([13-testing-strategy](../system/13-testing-strategy.md)); resolve the multi-window restore UX
question (OQ5, popup blockers) in the M3 usability pass.
