# ADR-0019 — Actions as a scoped affordance layer over commands

**Status**: Accepted (amended below for uniform presentation + phased delivery; Phase-A menu
migration further amended by ADR-0022 — `open-panel` menu items and their `legacy-menu:*`
lowering are removed at metadataVersion 1.1; `builtin`/`separator` lowering is unchanged)
**Date**: 2026-06-21

> **Amendment (2026-07-16) — presentation extensions + phased delivery.** Accepted with these
> additions to the decision, and delivered in two phases because `enabledWhen`/`visibleWhen` need a
> **new client-side action-expression evaluator that does not exist yet** (a bespoke subset, not
> spec-CEL — see the Phase B design note below):
>
> - **Uniform presentation.** Every action carries `{ label, icon?, description? }`; `description` is
>   a hover tooltip (NET-NEW field). A shared **`LabeledAction`** primitive (`@soliscode/components`)
>   renders any affordance from a presentational shape `{ label, icon, description, disabled,
>   onInvoke }` per its container's label-style — decoupled from the registry, so it lands first.
> - **Icons.** A small **built-in inline-SVG icon registry** (named token → SVG) plus *safe* `{asset}`
>   refs — **no `@ant-design/icons` dependency** (superseding the "AntD icon name" note in
>   actions-framework.md); metadata SVG is never rendered as raw HTML. A **named-but-unregistered**
>   token resolves to a fallback glyph (a metadata-typo signal); an **absent** icon resolves to nothing,
>   so `LabeledAction` shows the label text instead of a placeholder (`labelStyle` is a *preference* —
>   icon iff requested and available, text if requested or no icon — so an affordance is never blank).
> - **Per-container label-style.** A `LabelStyle ∈ {icon, text, both}` per **container** (the framework
>   owns the canonical set: Phase A `topbar`, `menubar`; Phase B `panel-header`, `view-toolbar`,
>   `row`). A `chrome` metadata block declares each container's default; the interpreter **emits a
>   `chrome.<container>.labelStyle` setting declaration** (enum, `[global, app]` scope, default =
>   `chrome.<container>.labelStyle ?? frameworkDefault`) via the settings framework's
>   `setMetadataDeclarations` (so defaults track `METADATA_UPDATE` and the user override rides the
>   settings cascade, read through an accessor bound to `{ appId }`). `chrome.*` setting ids are
>   **reserved** — app `settings[]` may not declare them.
> - **Menu migration (Phase A).** `menus[]` stays working (amended by ADR-0022: `open-panel` items
>   are removed at metadataVersion 1.1 and dropped at runtime; `builtin`/`separator` remain): its
>   actionable items are *lowered*
>   into generated global actions (under a reserved `legacy-menu:<menuId>:<index>` id namespace that
>   can't collide with a metadata action `name`) and rendered through one action-derived menu tree;
>   separators/order remain menu-layout data. `menus[]` is not demoted to hint-only until the action
>   schema grows explicit ordering/grouping.
> - **Phasing.** **Phase A** (no expressions): top-level `actions[]` (**global** scope) + `chrome` +
>   presentation + label-style + `ActionRegistry` (global) + target dispatch for **`builtin` / `openPanel`**
>   + the menus migration. **`command` and `intent` targets are deferred to Phase B** — there is no chrome
>   command-form host yet, and deferring keeps Phase A *lossless* against today's capabilities (`menus[]`
>   is exactly `open-panel` + resolved `builtin`). Phase A **fails closed** on Phase-B fields — an action
>   with a `command`/`intent` target, an `enabledWhen`/`visibleWhen`/`selection` guard, a panel/view/row
>   scope, or a `row.*`/`selection.*` bind is dropped (never rendered as if complete); a duplicate action
>   `name` is dropped first-wins (the server validator rejects it). **Phase B**: panel/view/row scopes +
>   surfaces + `command`/`intent` targets (a `CommandForm`+`CommandTracker` modal host) + the client
>   action-expression evaluator + selection-aware enablement + `bind`/`bulk`.
> - **`requiredRoles` hiding — landed via server-side entitlement filtering (#68).** Rather than wire
>   client role state (contradicted by the token-custody model — only the coarse `AuthState` crosses to
>   windows), the server `filteredFor`-prunes the DELIVERED metadata to what the session's roles entitle
>   (panels, actions at every scope, command-target actions gated by the target command's roles, menu
>   refs), so a non-permitted affordance is simply ABSENT and the client renders what it receives (no
>   client role state, no security theatre). `ActionModel.requiredRoles` is now parsed/carried as a hint
>   only. See metadata-service.md (`MetadataFilter`); tables/commands existence-stripping + open-panel
>   downgrade reauth remain deferred follow-ups.
> - **Cross-language fixtures** live at the repo-root `metadata/vectors/actions-framework/`, read by
>   both the Java `MetadataValidator` tests and the TS interpreter tests (pinning the drift rule).
>
> **Phase A is delivered** (MRs !206–!210: `LabeledAction` + icon registry, chrome label-style + topbar,
> `ActionRegistry` + `menus[]` lowering + menu bar, server validation, drift fixtures).
>
> **Phase B design (2026-07-16 gate).** The refinements below supersede the looser "CEL" phrasing above:
> - **Expression layer is a bespoke, documented subset — NOT spec-CEL.** Rename every "CEL" reference to
>   the **action expression subset** (a safe, hand-written tree-walking evaluator in a new
>   `@soliscode/expr` package — no `eval`). Grammar: literals (num/string/bool/null), identifier + member
>   access, index, unary `!`/`-`, binary `== != < <= > >= && || + - * / % in`, list literals, and functions
>   `size(x)` + `has(...)`. `compile(src)` once, cache per action. **Fail-closed**: a parse error at
>   interpret time drops the action; a runtime error makes the guard `false` (`enabledWhen`→disabled,
>   `visibleWhen`→hidden). Client-only evaluation, but the server should **parse-check** `enabledWhen`/
>   `visibleWhen` at publish (a follow-up) so server-valid metadata can't silently drop client-side. Pin
>   the grammar with a TS-run fixture.
> - **`has()` is AST-aware** — `has(row.qty)` tests member/index *presence* (a resolved value can't tell
>   missing from present-null), distinct from a truthiness check.
> - **Context uses `selection.count`** (not `size`); `size(selection.keys)` is available as expression
>   syntax. **`row.<col>` resolves columns via a defined backing shape** (a real `key` column must not
>   collide with the row key — `row.key`/`key(row)` are resolver-defined, not a raw spread of columns).
> - **Selection snapshot is a prerequisite** (its own slice, before the view/row surfaces): today
>   `SolisGrid` emits only the acted row and `PanelSelection` is panel-level/latest-row — Phase B needs a
>   per-view `{ count, keys, rows }` selection-snapshot contract.
> - **Scope merge is an inherited UNION with nearest-scope-wins on duplicate `name`** (row ▷ view ▷ panel
>   ▷ global) — NOT the settings single-value cascade. The `legacy-menu:` generated actions stay
>   **menu-only** (tagged/scoped so they never leak into panel/view/row surfaces).
> - **Slicing** (each its own MR + Codex review): **B1** expression evaluator (`@soliscode/expr` + grammar
>   fixture); **B2** registry scope extension + `ScopeContext`; **B0/selection-snapshot** before **B3**
>   view+panel surfaces; **B4b** row surface + `bind`; **B5a** `command`-target modal host
>   (`CommandForm`+`CommandTracker`); **B5b** validator (scoped-unique names, `bind` typed vs the target
>   command's params) + fixtures. `intent` targets are realized by the ADR-0016 Phase-2 in-app resolver
   (**#69**; see that ADR's Phase-2-landed amendment) — a panel declares `intents` (FDC3 `listensFor`),
   the app-shell opens/disambiguates the handler, and the server rejects an intent no panel handles.
> - **Amendment (2026-07-17) — B4a re-cut + array-param deferred (Codex design review, proceed-with-changes).**
>   The wire value model (`command.proto` `map<string, FieldValue> params`; `FieldValue` is a **scalar-only**
>   oneof — no list) can't carry a true array param, so declaring an `array`/`list` command param would be
>   metadata the normal form + `CommandTracker` path cannot submit. Therefore **B4a delivers the bulk
>   *per-row* foundation** (`bulk: "per-row"`: fan out one `COMMAND` per selected row — snapshot the
>   selection at invoke, **preflight every row's binds before sending any** (a shortfall between the
>   selection count and the readable rows aborts the whole group), one independent correlation + server
>   audit entry per row, explicit partial-failure summary, no rollback/auto-retry, concurrency cap) with
>   **command params staying scalar-only**. A **server-side batch/group correlation** (a `group_id` on the
>   `COMMAND` frame so the N submissions are audited as one user action) is **deferred** — it needs a wire
>   field, so it rides the protocol slice below; the client aggregates the summary in-memory for now. The
>   true **list/array param type** (metadata + a repeatable form control + server validation) is deferred to
>   that **explicit protocol slice** adding a `ListValue { repeated FieldValue values }` carrier + a
>   `list_value` arm (additive minor bump, shared codec vectors) — "same `COMMAND` flow, richer value
>   model." `bulk: "array"` is rejected/deferred until then. The guard/`bind` **expression** parse-check
>   moves to **B5b-2** (needs a Java `@soliscode/expr` port).
> - **Amendment (2026-07-20) — B3c panel-header placement + overflow deferred (Codex design review,
>   proceed-with-changes).** The `panel-header` container renders as a **panel-level content toolbar** —
>   a `.sc-panel-header` strip at the top of the panel body, above its view layout — **not** as chrome
>   inside the Dockview tab and **not** via a group `rightHeaderActionsComponent`. Rationale: a tab is
>   cramped and drag-sensitive (the ADR-0016 link control already fights pointer propagation there), and
>   a Dockview **group hosts N tabbed panels**, so a group-level surface would show the wrong panel's
>   actions; mounting in app-shell also keeps `@soliscode/layout` free of the action registry. True
>   Dockview-header integration is **deferred**, not rejected — it needs a per-panel header seam the
>   layout package does not expose today. The **overflow menu is likewise deferred**: this slice renders
>   every visible panel action inline and *filters out* `placement: "overflow"` rather than silently
>   rendering it inline, so overflow-placed actions stay unrendered until the menu lands.
> - **Amendment (2026-07-20) — B5b-2 landed: the server parse-check (Codex design review,
>   proceed-with-changes).** `server/webui-expr` is a Java port of the `@soliscode/expr` tokenizer +
>   parser, and `MetadataValidator` now parse-checks `enabledWhen`/`visibleWhen` at **every** scope plus
>   **every `bind` source**. Decisions: **parse-only** — no evaluator is ported, because the server's
>   obligation is publish-time accept/reject parity, not runtime truth (evaluation stays client-side), so
>   there is no context, no AST exposed, and the fixture's `value`/`bool` expectations remain
>   client-only (amended by ADR-0055 D3: a Java evaluator twin now evaluates command-param rules, and
>   the fixture's expectations run on both sides). A **parse failure rejects the whole document**, matching the existing publish contract
>   (any `MetadataError` aborts publish) — the client's per-action drop is defensive runtime behaviour,
>   not a server partial-publish model. Error **wording and positions are NOT pinned** across languages
>   (accept/reject parity is the contract, so diagnostics can improve independently); positions are
>   UTF-16 offsets to match JS string indexing. The grammar fixture MOVED from the client package to
>   `metadata/vectors/expr/` and is now run by both sides. **Non-string guards are rejected too**, not
>   just unparseable ones — the client drops those actions, so two existing drift vectors flipped from
>   `server: valid` to invalid. The server mirrors the client's guard/`bind` **asymmetry** exactly: a
>   guard is trimmed and blank means *absent*, while a blank `bind` source is a parse error on both
>   sides. `webui-expr` is scoped as the *action-expression* parser — explicitly **not** infrastructure
>   for the server virtual-table CEL language, which is a different, unrelated grammar.
> - **Panel scope stays selection-less.** A panel action's context is `{ app, panel }` — per the scope
>   table, panel actions receive "the panel". It deliberately does **not** borrow the "active view's"
>   selection: a split panel hosts several views and the selection registry is keyed per **view**, so
>   there is no single selection to read. A panel-scope guard referencing `selection.*` therefore fails
>   closed (hidden/disabled), as does a `selection` requirement declared at panel scope.
> - **Amendment (#70) — the toolbar overflow menu landed (Codex design review, proceed-with-changes).**
>   The overflow menu deferred by the 2026-07-20 amendment is now implemented for **both** toolbar
>   surfaces (panel header + view toolbar), sharing one predicate so they can't drift. A single
>   `toolbarSlot(action, ownScope) → 'inline' | 'overflow' | 'hidden'` replaces the old `showsInToolbar`
>   boolean: `primary` (or explicit `placement: "toolbar"`) renders inline; everything else that belongs
>   to the surface falls to a kebab **overflow menu** (`placement: "overflow"` forces it, even for a
>   `primary` action). An **inherited** action may now opt into the overflow slot too (`placement:
>   "overflow"`), not just the inline slot. Unknown placements **fail closed** (hidden), and an
>   own-scope action with **no** `primary` now lands in the overflow rather than inline — realizing the
>   component spec's "primary as buttons, the rest in the overflow menu". The overflow popover is a plain
>   `LabeledAction` button list (not `role="menu"`, matching the row menu), body-portaled + `position:
>   fixed` so a panel's `overflow: hidden` content box can't clip it, and dismisses on outside-click /
>   Escape / after-invoke. **True Dockview tab-header integration remains deferred** (issue #70 part 2) —
>   it still needs a per-panel header seam `@soliscode/layout` does not expose.
> - **Amendment (#67 slice 3) — `bulk: "array"` landed (Codex design review, approve-with-changes).**
>   The array-param path deferred by the 2026-07-17 amendment now works, **client-only** — an array bulk is
>   just ONE normal `COMMAND` carrying a `list_value` param (slices 1–2 added the wire carrier + `list`
>   param + validation), so nothing changes on the wire or server runtime, and there is no `group_id` (that
>   is per-row's concern, slice 4). Invocation is `mode: "form"`: the action **collects the selection into
>   the command's `list` param(s) and opens that command's form prefilled** for review (reusing the slice-2
>   repeatable control), rather than submitting headlessly. **Bind semantics per bound param, keyed by the
>   command's declared param type:** a `list` param whose bind is **row-dependent** (references `row`,
>   classified by AST root analysis via `@soliscode/expr`, not a string heuristic) is evaluated once **per
>   selected row** and collected into the array; a `list` param whose bind is **not** row-dependent
>   (`selection.keys`) is evaluated **once** and must resolve to an array; a **scalar** param is evaluated
>   once against the selection/view context. Both spellings the ADR documents (`row.<col>` and
>   `selection.*`) are therefore supported without ambiguity. It **reuses the per-row guardrails** where it
>   collects per row: the readable-row shortfall check and an all-or-nothing abort (an unresolved bind, or a
>   whole-array bind that doesn't yield an array, opens nothing). **Publish validation:** `bulk: "array"` is
>   rejected unless the action binds ≥1 of the target command's `list` params **and** runs in form mode (a
>   `submit`-mode array would publish yet be dropped client-side; `submit` mode itself stays deferred).
> - **Amendment (#67 slice 4) — the `group_id` bulk audit correlation landed.** The server-side batch
>   correlation deferred by the 2026-07-17 amendment now works. The client generates ONE `group_id` per
>   `bulk: "per-row"` fan-out (a `crypto.randomUUID()`) and carries it on each of the N `COMMAND` frames
>   (`CommandSubmitOptions.groupId` → the worker's `Command.group_id`, the 1.11 field added inert in slice
>   1). The server threads it from `Command.group_id` → `CommandFrame` → the security-critical
>   `CommandAudit.Submission` → the durable audit detail (`AuditGateway` writes a `groupId` key when
>   non-blank), so the N rows of one user action are queryable as one action. It is an **audit-correlation
>   hint only** — never routing, auth, or idempotency; the router still treats each command independently
>   (its own correlation, ACK, terminal, in-flight cap). An ordinary single command is ungrouped (blank).
>   No protocol bump (the field already shipped in 1.11); `bulk: "array"` is one command, so it carries no
>   group. This completes #67 (slices 1–4).

## Context

Users invoke operations from many places: the app menu bar, a panel's header, a view's toolbar,
and per-row in a grid. Today these affordances are specified by **five unrelated mechanisms**:
`menus[]` items (`open-panel` / `builtin` / `separator`), the panel-header built-ins, `editable[]`
cell→command bindings, `NotificationAction.actions[]`, and the **deferred** FDC3 "intents"
([ADR-0016](adr-0016-panel-linking-fdc3-channels.md), which explicitly reserved "an intent
resolver / action API" for Phase 2). Each has its own shape, so a new surface means a new schema,
and there is no single way to place a command on a toolbar, a row context menu, or a menu path.

Separately, **commands** (doc 07) are well-defined *server operations*: `source`, typed `params`,
`timeoutMs`, `unknownOutcomeGuidance`, `requiredRoles`, with a result lifecycle (`COMMAND` frame,
`CommandTracker`). What is missing is the *presentation/binding layer* that decides **where** an
operation appears, **what it's called**, **when it's enabled**, and **what context it carries**.

Forces:

- A panel may host multiple views (ADR-0018); a view may have a selection; a grid has rows. Actions
  must attach at the right granularity and carry the right context (selected keys, the row's
  fields).
- The framework is metadata-driven: which actions exist, and where, must come from the Application
  Definition, not code (custom views aside).
- Actions are user-initiated and low-rate; they must not be pushed onto the data-plane hot path
  (L3).
- We should not duplicate command metadata, and we should not invent a new protocol surface for
  what `COMMAND` already does.

## Decision

Introduce an **action**: a metadata-declared, scoped UI affordance that *invokes* a target. An
action is distinct from a command and references one by id; it is **not** a replacement for the
command schema.

1. **Two layers.** *Command* = server operation (unchanged). *Action* = affordance + binding that
   triggers a target. The target is a discriminated union: **`command`** (the common case),
   **`builtin`** (a framework function), **`openPanel`** (navigation), or **`intent`** (FDC3
   `raiseIntent`, Phase 2).
2. **Positional scope** at four levels — **global** (top-level `actions[]`), **panel** (a panel's
   `actions[]`), **view** (a view's `actions[]`, carrying the current selection), and **row** (a
   table view's `config.rowActions[]`, carrying the one row). Scope is set by *where* the action is
   declared, not by a field. An `ActionRegistry` merges scoped declarations, paralleling the
   settings scope cascade.
3. **Declaration fields**: `name`, `label`, `icon` (named token or asset ref), `menuLocation`
   (hierarchical), optional `placement`/`primary` (toolbar vs menu vs row-inline), optional
   `requiredRoles` (a client-side hide hint; server authz stays authoritative), optional
   `enabledWhen`/`visibleWhen` (a **new** client-side action-expression context — the bespoke
   `@soliscode/expr` subset, not spec-CEL and not doc 07's server-side virtual-table expressions; see the
   Phase B design note), optional `selection` (single/multi + bounds, view scope), and
   `target` with a `bind` mapping the runtime context (`row.<col>`/`row.key`, `selection.*`,
   literals — the existing forms-prefill spelling, not a new one) to command params.
4. **Invocation modes** for command targets: **`form`** (open the command's form prefilled) or
   **`submit`** (optional confirm, then submit). Multi-select prefers one command call with an
   array param, falling back to per-row.
5. **Unify existing surfaces.** `menus[]` becomes sugar for / derived from global actions;
   `NotificationAction` keeps its `NOTIFICATION` wire shape (doc 08) and is only *rendered*
   client-side through the shared action dispatcher (no payload change); `editable[]` stays for
   inline cell editing while row *operations* move to `rowActions[]`. The Phase-2 intent resolver
   becomes the `intent` target.
6. **No new protocol.** Command actions reuse `COMMAND` and `CommandTracker`; built-in/navigation
   actions and the `NotificationAction` rendering are client-only; invocations are `ACTION_LOG`
   capture points (doc 10).

Design detail: [actions-framework.md](../components/frontend/actions-framework.md). On acceptance,
the schema folds into [07 — Metadata Schema](../system/07-metadata-schema.md).

## Alternatives considered

- **Extend commands to carry presentation (label/icon/menu/scope) directly.** Rejected: a command
  is a single server operation but may be surfaced in several places with different labels/contexts
  (a row "Cancel" and a toolbar "Cancel selected"); presentation is many-to-one over commands, and
  baking it in conflates wire concern with UI placement.
- **Keep the five mechanisms; just add a sixth for the new surfaces.** Rejected: more parallel
  schemas, more drift, no uniform placement/binding/enablement story.
- **Code-only action registration (like custom panels/fields).** Rejected as the default: actions
  must be metadata-driven for the no-code app model. A code path remains for custom views' bespoke
  actions, as an extension.
- **User-rearrangeable action placement.** Rejected, consistent with ADR-0018: the application
  curates placement (`menuLocation`/`placement`); the user does not re-author it.

## Consequences

- **Positive:** one declaration model for every invocable affordance; uniform authz, enablement,
  icon/label, and context binding; the long-deferred action/intent API (ADR-0016) gets a home and
  generalizes beyond intents; no new protocol or command duplication; `ACTION_LOG` capture becomes
  uniform.
- **Negative / cost:** a new framework subsystem (`ActionRegistry` + rendering surfaces + the
  action-expression evaluator) and migration of `menus[]`/`NotificationAction` onto it; expression
  evaluation in `enabledWhen` adds a (lazy, off-hot-path) client cost; multi-select bulk semantics need a
  clear convention per command (array param vs per-row).
- **Relationship to other ADRs:** realizes the Phase-2 action API reserved by **ADR-0016**; binds
  the row/selection context defined by **ADR-0016** (selection) and **ADR-0018** (panels/views);
  reuses the command lifecycle of **ADR-0015**/doc 08. Action `requiredRoles` is a client-side hide
  hint only — server per-table/command authorization stays authoritative (doc 09), consistent with
  **ADR-0018**'s panel-level role-gating. Supersedes nothing.
- **Follow-ups on acceptance:** fold the schema into doc 07 — including the new `enabledWhen`/
  `visibleWhen`/`bind` action-expression context grammar and a **list/array param type** for `bulk: "array"`
  (doc 07 params are scalar today) — with `MetadataValidator` checks (unique `name` per scope, known
  target ids, valid `menuLocation`, `bind` typed against the target command's params); add the
  decision to the
  executive-summary table; sequence implementation as command/builtin/openPanel targets first,
  `intent` target with the Phase-2 resolver.
