# ADR-0016 — Panel Linking via FDC3-Aligned Context Channels

**Status**: Accepted (user-facing model amended by
[ADR-0031](adr-0031-direct-panel-links.md); retention/de-dupe scoped to context-as-state by
[ADR-0032](adr-0032-panel-events.md) — colored channels are gone; a panel links DIRECTLY to the
panel it follows. This ADR's context model, bus placement, per-type retention, emit/consume metadata
and FDC3 alignment all stand. The overlay "cleared on unlink" and "never persists" is the default, not
the only behaviour: a `resubscribe` rule may declare `onUnlink: "keep"`, and the context values its
kept overlay is built from are persisted as framework state, [ADR-0050](adr-0050-kept-link-context.md).)
**Date**: 2026-06-14

## Context

Users need panels to share interaction context — primarily **selection** (select an instrument in
a watchlist; the chart and blotter follow), but extensibly other classes (time-range, filter
scope, and later action triggers). This is the classic "linked views" capability of financial
desktops (Bloomberg Group A/B/C, Eikon, FactSet): a small set of colored "link groups" a panel
joins so co-linked panels track each other.

Constraints from the existing design:

- A heavy user runs 4–8 top-level windows sharing one connection through the SharedWorker
  (ADR-0005, C2); linking must work **across windows**, not just within one dock tree.
- The data plane bypasses React; selection and reactions must not push high-rate work through
  React (L3) or the wire.
- The framework is **metadata-driven**: which views speak which context, and how a linked panel
  reacts, should be configuration, not code.
- The design already commits to **FDC3** (the FINOS Financial Desktop Connectivity and
  Interoperability standard) for **Phase-3** OpenFin/Interop "intents, channel linking between
  panels" ([02-scope-and-phases](../system/02-scope-and-phases.md), layout-and-windowing.md). An
  in-app linking model invented independently would have to be reconciled with FDC3 later.

## Decision

~~Panel linking is **user-joined, color-coded context channels whose model mirrors FDC3 User
Channels**~~, with payloads modeled as **FDC3 Context Data**:

> The struck clause is **amended by [ADR-0031](adr-0031-direct-panel-links.md)**: linking is still
> context channels, but a channel is named after a panel instance rather than picked from a palette,
> and a panel joins one per source it follows — App Channels, not User Channels. The channel
> primitive, the context model and everything below it stand; only who names a channel and how many
> a panel joins changed. The reversed bullets are struck individually where they appear.

- ~~**Channels = colored link groups.** A small fixed set of named, colored channels (default 6).
  A panel joins **one channel at a time** (default: unlinked) via a link control in its header
  ([layout-manager](../components/frontend/layout-manager.md), panel-linking.md). All panels on a
  channel share that channel's context. This is exactly the FDC3 User-Channel UX.~~
  **SUPERSEDED by [ADR-0031](adr-0031-direct-panel-links.md).** There is no palette and no group.
  Every panel implicitly owns one channel named after its instance id, "linking" is joining the
  channel of the panel you want to follow, and membership is a **set** — a panel may follow several
  sources at once. In FDC3 terms the model moves from User Channels to **App Channels**; the
  channel primitive below is unchanged, only who names it and how many a panel joins.
- **Context Data is the payload.** Typed JSON objects with a `type` discriminator, using FDC3
  standard types where they fit (`fdc3.instrument`, `fdc3.position`, `fdc3.portfolio`,
  `fdc3.order`, `fdc3.timeRange`, …, canonical FDC3 casing) and app-defined custom types declared
  in `contextTypes[]` (`org.soliscode.*`). The open type system is how "other events" extend
  without protocol changes.
- **Channels retain context per type.** A channel holds the latest context of each type
  independently (FDC3 current-context is type-aware — an `fdc3.instrument` and an `fdc3.timeRange`
  coexist). Joining a channel immediately delivers each retained type, so the panel syncs at once.
  > **Amended by [ADR-0032](adr-0032-panel-events.md).** Retention, replay-on-join and de-dupe are
  > correct for context as STATE, and remain the behaviour for every context type here. They are not
  > universal: a **panel event** is delivered on a non-retained, non-de-duped class of the same bus,
  > because every property that makes them right for "the current instrument" makes them wrong for
  > "a click happened" — repeats and order are the point, and a late joiner must not see a stale one.
- **Emit/consume is metadata-declared per view.** A view declares what context it **emits** (e.g.
  "on **user** row selection broadcast `fdc3.instrument` from column `symbol`") and how it
  **consumes** each context type (re-filter / re-subscribe / scroll-to-highlight). Emit fires only
  on **user-initiated** selection — a reaction-induced selection change never re-broadcasts (loop
  safety); consume applies a **non-persistent overlay** over the user's own view state, cleared on
  unlink (unless a `resubscribe` rule keeps it, ADR-0050). Membership is **framework-owned panel state** in the Workspace, not the view's
  `viewState` — under ADR-0031 that state is the panel's `instanceId` plus its `linkSources`, and
  the overlay is keyed per source so cutting one edge falls back to the others rather than
  clearing. Linking is configured, not coded.
- **The context signal is client-only.** Context broadcasts ride the **SharedWorker** bus (the same
  cross-window fan-out path as the settings event bus and window registry, ADR-0005): **no new SWP
  message and no server-routed context broadcast**. A linked panel's *reaction* applies a
  non-persistent overlay on its subscription and therefore may produce ordinary
  `SUBSCRIBE`/`SUBSCRIBE_UPDATE` wire traffic like any other view change — the linking layer only
  decides the new subscription parameters; it never persists them into the user's view state.
- **Actions (FDC3 Intents) are deferred and separate.** Selection/context-sharing is MVP. Intents
  are a **distinct Desktop-Agent operation** (`raiseIntent`, e.g. ViewChart/open-view), not a field
  on a context — Phase 2 adds an intent resolver/action API; the external FDC3/OpenFin bridge is
  Phase 3, a thin adapter because the internal model already mirrors FDC3.
  > **Phase-2 landed (#69, Codex design gate — approve).** The in-app intent resolver is realized as
  > an ADR-0019 `intent` action target `{ intent, context? }` dispatched by the app-shell. A panel
  > declares the intents it services via `PanelModel.intents` (FDC3 `listensFor`); `raiseIntent(name)`
  > resolves the handler panels and **opens the sole handler, disambiguates several via a themed picker
  > modal, or warns on none** (never silent) — audited as a safe `intent.raise` summary. The server
  > validates an intent target against the union of `panels[].intents` (a typo now fails publish, not
  > accept-then-silently-drop), pinned by the shared `actions-framework` drift fixtures. Deliberate
  > Phase-2 simplifications, kept forward-compatible: matching is by intent **name only** (context-type
  > filtering deferred), and **delivering the context INTO the resolved view** is a tracked follow-up —
  > the context is parsed + validated (FDC3 requires a non-empty string `type`) + audited, never dropped
  > silently. Intents stay **separate from the context channels** (no `linkBus` coupling), so the Phase-3
  > external bridge remains a thin adapter.

## Alternatives considered

- ~~**Explicit pairwise links (panel A → panel B).** Rejected as the primary model: fiddlier UX,
  harder to reason about at 20–40 panels (C2), and not the terminal idiom. The channel model
  expresses the common cases; pairwise offers no advantage users actually ask for.~~
  **REVERSED by [ADR-0031](adr-0031-direct-panel-links.md).** In use the UX judgement did not hold:
  a colour is an indirection the user has to encode and decode on every glance, and at the panel
  count this bullet cites, six colours cannot keep unrelated relations apart — reusing one silently
  merges two groups that have nothing to do with each other. The architectural objection is answered
  rather than overridden: an FDC3 **App Channel** is exactly "a programmatic channel named after a
  thing", so the Phase-3 bridge stays a thin adapter.
- **Broadcast-to-all (single implicit bus).** Rejected: no isolation — every selection would
  disturb every panel; users need independent link groups.
- **A bespoke in-app context schema (not FDC3).** Rejected: it would duplicate FDC3's
  already-considered context taxonomy and force a reconciliation/rewrite when the Phase-3 FDC3
  bridge lands. Aligning now makes Phase 3 an adapter, not a re-architecture.
- **Routing linking context through the server (SWP).** Rejected: selection is pure client-side
  coordination between co-located panels; a server round-trip adds latency and wire traffic for
  no benefit and would need protocol surface. The server is involved only through the panels'
  normal subscriptions.
- ~~**Multiple simultaneous channels per panel (user-facing).** Rejected for the user-facing model
  (one color per panel is predictable); programmatic multi-subscription (FDC3 App Channels) is
  left as a future extension for metadata-driven wiring, not the link button.~~
  **REVERSED by [ADR-0031](adr-0031-direct-panel-links.md)**, which is the extension this bullet
  anticipated: a panel follows several sources at once, each an App Channel named after a panel
  instance, and it is reached from the link control rather than only from metadata.

## Consequences

**Positive**: the canonical "watchlist → chart → blotter follow" works across windows with no
wire traffic and no React on the hot path; the model is the terminal idiom users know; metadata
drives emit/consume so app authors wire linking without client code; the Phase-3 FDC3/OpenFin
bridge becomes a thin adapter over the same channel/context bus.

**Negative**: introduces a cross-window client bus that must guard against echo/feedback loops
(bidirectional links) and de-duplicate retained context; app authors must declare emit/consume
mappings for views to participate (an unmapped view simply doesn't link); a second "context"
vocabulary (FDC3 types) now lives alongside the table/record model and must be kept coherent.

**Follow-up obligations**: host the bus core in `@soliscode/connection` (the only package that may
touch the SharedWorker, modules/README.md), with `@soliscode/data` consuming it — specify the bus,
per-type retention, causation-based echo/loop suppression, and the consume overlay in
[panel-linking.md](../components/frontend/panel-linking.md); add a `SelectionApi` to the panel host
contract (layout-manager.md) so panels report user vs link-origin selection; add the `linking`
emit/consume block and a top-level `contextTypes[]` to the metadata schema
([07-metadata-schema](../system/07-metadata-schema.md)) with publish-time validation (context-type/
field coherence); persist channel membership as **framework-owned panel state** in the Workspace
(`panels[p].framework.linkSources` since ADR-0031, `linkChannel` as first specified here —
workspaces.md), not view `viewState`; register link metrics and
link/theme audit actions in doc 10; cover cross-window linking, loop suppression, and overlay
clear-on-unlink in the Playwright multi-tab suite
([13-testing-strategy](../system/13-testing-strategy.md)); keep the internal context types a
documented subset of FDC3 (canonical type names) so the Phase-3 bridge maps 1:1.
