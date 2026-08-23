# Settings Framework

**Package**: `@soliscode/settings`.

## Responsibility

A registry of typed, schema-described settings contributed by views (metadata) and framework code,
resolved through a scope cascade (view → panel → app → global → default), rendered
generically in the global settings dialog and panel header menus, persisted server-side, and
propagated live to consumers via an event bus.

## Public interface

```ts
type Scope = 'global' | 'app' | 'panel' | 'view'; // most specific (view) wins (ADR-0018)

interface SettingsRegistry {
  register(decl: SettingDeclaration): void;     // code registration
  registerFromMetadata(view: ViewModel): void;  // per-view "settings" blocks (doc 07)
  declarations(scope?: Scope): SettingDeclaration[];
}
interface SettingDeclaration {                  // subset of JSON Schema + UI hints
  id: string; title: string;
  type: 'string'|'integer'|'number'|'decimal'|'boolean'|'enum'   // forms field catalog (forms.md T1)
      | 'color'|'duration'|'soundRef';                           // framework extras
  default: unknown; values?: unknown[]; minimum?: number; maximum?: number;
  scopes: Scope[];                              // which scopes may override
  sensitive?: boolean;                          // masked input; value redacted in ACTION_LOG
                                                // audit events (features/settings.md T12)
  ui?: { group?: string; widget?: string; help?: string; order?: number };
}

interface SettingsAccessor {                    // what panels receive (layout-manager.md)
  get<T>(id: string): T;                        // cascade-resolved for this panel's context
  set(id: string, value: unknown, scope: Scope): Promise<void>;
  reset(id: string, scope: Scope): Promise<void>;
  watch<T>(id: string, cb: (v: T) => void): Unsubscribe;  // fires on effective-value change
}
function useSetting<T>(id: string, ctx?: SettingsContext): T;  // React hook over watch()
```

## Internal design

**Registry.** Declarations come from two sources merged at boot: framework/code registrations
(e.g. theme selection, notification sounds) and per-view `settings` arrays in the Application
Definition (registered when the panel catalog is built; `METADATA_UPDATE` re-registers
additively). Declarations are validated against the declaration schema; duplicate ids must be
identical declarations (idempotent re-registration) or are rejected with a logged error.

**Scope cascade resolution.** Stored values live in per-scope maps:

```
view[panelId/viewId][id] → panel[panelId][id] → app[appId][id] → global[id] → declaration.default
```

The `panel` scope spans the whole panel (all its views); the narrower `view` scope is keyed by the
per-view path `panelId/viewId` (the same key as that view's `viewState`), so two views in one panel
hold independent `view`-scope values. `get` walks the cascade for the caller's context (a
`SettingsAccessor` is bound to `{panelId, viewId, appId}` by the panel host; the global dialog uses
partial contexts). A scope
only participates if the declaration lists it in `scopes`. Effective values are cached per
context and invalidated by the event bus, so hot-path `get` is a map hit.

**Persistence.** Values persist through the Workspace/Settings service via `WS_GET`/`WS_PUT`
request/response frames (correlation-based, see doc 08), keyed by user + scope path —
**except** `panel`- and `view`-scope values, which travel inside the Workspace document (so they
clone with cross-window moves and named workspaces, layout-manager.md): a `view`-scope value lives
in that view's `viewState` (keyed `panelId/viewId`), and a `panel`-scope value in the panel's
framework state alongside it (`panels[panelId].framework`). Writes are optimistic: apply locally,
persist async, roll back + notify on rejection.

**Schema-driven rendering.** A widget resolver maps declaration `type` (+ optional
`ui.widget` override) to AntD controls: `boolean→Switch`, `enum→Select/Segmented`,
`integer/number→InputNumber+Slider` (when min/max present), `string→Input`, `color→ColorPicker`,
`duration→InputNumber(ms)`, `soundRef→sound picker with preview`. `ui.group`/`ui.order`
structure sections. The same renderer serves both surfaces; custom widgets register via
`registerSettingWidget(name, component)`.

**Surfaces.** (1) **Global settings dialog** (top-level window menu, `builtin: settings` menu
action): tabs per scope — Global, per-App — each rendering its registered
declarations; shows the effective value, the scope it came from, and "reset to inherited".
(2) **Panel header menu**: declarations whose `scopes` include `panel`, rendered inline in a
popover, bound to that panel's context — and filtered to the ones that panel can actually
**consume** (ADR-0028 §5): a panel-scoped declaration is app-wide, so without the filter every panel
offers every panel-scoped setting, including the ones none of its views read. A view type declares
the ids it reads; the shell intersects that with the view types the panel was *mounted from*.
Framework panel-chrome settings (`chrome.panel-header.*`) always apply. The gear is hidden when
nothing applies, and the same filtered set drives both the gear and the popover — a trigger that
opens an empty popover is the same defect as a popover with no trigger.

**Live propagation.** A settings event bus (per window, bridged across windows through the
worker like the window registry) publishes `{id, scope, contextKey}` on every committed change;
`watch`/`useSetting` subscribers re-resolve and fire only if their *effective* value changed
(a `global` write doesn't disturb a panel that overrides at `panel` scope). The theme engine,
sound engine, and grid (e.g. `flashDurationMs`) are the principal subscribers.

## Topbar pinning (ADR-0023)

Any pinnable settings item can be promoted to the app topbar as a quick control. The mechanism:

- **One ordered framework setting, `chrome.topbar.pins`** — a hidden `string` holding a JSON
  array of setting ids; scopes `global` + `app` (an app list SHADOWS the global list wholesale —
  standard cascade, no merge). All structural rules live in the shell's single reader/writer
  (`pin-policy.ts`): invalid stored values fall back to the emitted default; reads normalize
  (first-wins dedupe, 32-entry cap); writes persist the normalized, scope-aware-pruned form
  (an app-scope write prunes ids that don't resolve here; a global write preserves app-declared
  ids unknown here and prunes only stale framework ids). Render never writes.
- **Widget descriptors** — `registerSettingWidget(name, { compact, widget })`; `pinnable` =
  the resolved descriptor declares `compact: true` (built-in `enum`/`boolean` do), the item is
  not hidden, and its scopes include `global` — the strip reads AND writes the GLOBAL value
  explicitly (what it shows is what it controls). `SettingType 'action'` is framework-only
  (no value, never persisted; handler via the shell's `actions` map; metadata may not declare
  it).
- **Surfaces** — `TopbarPins` (app-shell) renders the effective list through the registry's
  compact variant, skipping unknown/unpinnable ids with one console warning; the
  `SettingsDialog` grows per-row pin toggles behind the optional `pinning` prop and action rows
  behind `actions`. Metadata declares the app default via `chrome.topbar.pins` (validated
  1.2+; ignored in older documents), pinned by `metadata/vectors/pins/`.
- The theme axes (`theme.color`/`theme.density`, engine-driven custom widgets in the Appearance
  group) and the `chrome.themes` action are the framework defaults — the pre-ADR topbar shape.

## Interactions

- [layout-manager](layout-manager.md): constructs panel-bound `SettingsAccessor`s; panel-scope
  values ride `viewState` in the Workspace.
- [connection](connection.md): `WS_GET/WS_PUT` persistence; cross-window bus bridging.
- [theme-engine](theme-engine.md), [notification-center](notification-center.md),
  [grid](grid.md), [charts](charts.md): consumers via `watch`/`useSetting`.
- [app-shell](app-shell.md): registers metadata declarations; opens the dialog; ACTION_LOG
  "settings changed" events (doc 10).
- Metadata (doc 07): view `settings` arrays and app-level `settings` entries.

## Failure modes

- Persistence rejected (auth, validation): local value rolled back, inline error in the dialog +
  notification entry.
- Stored value violates its declaration (declaration tightened across versions): value discarded
  to next cascade level at load, logged once.
- Orphaned values (view removed): retained in storage but not rendered; garbage-collected by a
  server-side retention policy, not the client.
- Event-bus gap between windows: stores reconcile on next `WS_GET` sync; resolution is pure, so
  convergence is guaranteed.

## Performance notes

`get` is cached map access — safe to call in render paths but *not* on the data plane's per-frame
path (consumers snapshot via `watch`). Persistence is debounced per (id, scope) at 500 ms.
No SLO is owned here directly; it must not violate L3 (no synchronous persistence on input
handlers) and supports Q4 via settings-change audit events.

## Testing notes

Unit: cascade resolution table-driven across all scope combinations and `scopes` restrictions;
idempotent re-registration; effective-value-change filtering. Component tests: widget resolver
per type, dialog grouping, reset-to-inherited. Integration: optimistic write + rejection
rollback against a stubbed `WS_PUT`; two-window propagation in Playwright.
