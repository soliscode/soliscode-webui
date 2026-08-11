# ADR-0023: Settings-item topbar pinning

- **Status**: Accepted (Codex design gate 2026-08-10: revise ×2 → approve-with-changes; the
  final round's scope-aware prune + action scope/display rules folded in)
- **Issue**: #109 (R5 of the chrome-rework tranche; companion to ADR-0022)
- **Amends**: ADR-0019 (chrome containers/label-style), extends settings-framework.md, doc 07
- **Date**: 2026-08-10

## Context

The app topbar's right cluster hardcodes three theme controls: the color switcher, the density
switcher (both engine-driven `Segmented`s in `ThemeSwitcher`), and the Themes-editor launcher.
None of them appear in the Settings dialog — `theme.color`/`theme.density` are emitted `hidden`
with the comment "the switcher is their UI". R5 asks for the general mechanism instead: those
controls become ordinary **settings items**, and ANY settings item can be **pinned** to the
topbar as a quick control — metadata sets each app's default pin set, the user re-places items,
and the pin configuration persists as a setting itself. After this and ADR-0022's Add Panel, the
only hardcoded right-cluster controls are **Add Panel** and **Settings**.

## Decision

### 1. The pin set is one framework setting: `chrome.topbar.pins`

An ORDERED list of setting ids, emitted by the interpreter in the reserved `chrome.*` namespace
(persists + cascades like any setting; scopes `global` + `app`). Type `string`, holding a JSON
array (the settings framework has no list type and does not need one for a hidden value);
`ui.hidden` — its UI is the per-row pin affordance (§4), never a raw text row. Ordering is
meaningful: the strip renders pins left-to-right in list order.

**Framework default** (no metadata): `["theme.color", "theme.density", "chrome.themes"]` — the
topbar looks exactly as it does today.

**Stored-value contract** (the string is structural data, so its parse rules are canonical):
structural validation lives in the shell's SINGLE reader (`readPins(accessor)` — the strip and
the pin toggles share it; the generic settings resolver is untouched and still sees an opaque
string). The reader takes the cascade-EFFECTIVE string; if it fails `JSON.parse`, is not an
array, or is not all-strings, the reader returns the emitted DEFAULT list (framework/metadata).
A structurally invalid scoped value therefore masks lower scopes — accepted (the standard
resolver stops at the first scoped value; inventing per-scope structural fall-through would
need a resolver codec seam this one hidden setting doesn't justify) — and it self-heals on the
next pin write. On READ, the list normalizes: duplicates collapse first-wins, entries beyond a
cap of 32 drop. Every WRITE persists the normalized form and **prunes stale ids,
scope-aware**: an APP-list write prunes any id that doesn't resolve to a pinnable item in this
app (the app list only means anything here); a GLOBAL-list write prunes only stale FRAMEWORK
ids (framework ids are app-invariant) and PRESERVES app-declared ids unknown in this app —
they may be a valid pin in another app, and an unrelated Global-tab edit must not silently
delete them. Render never writes (no churn), so a stale entry is simply skipped (§6) until a
prune-eligible write evaporates it. That write-time prune IS the removal path for orphans left
by a `METADATA_UPDATE` that deleted a pinned app setting.

**Cascade semantics — a replacement list, deliberately.** The standard cascade applies: an
app-scope list SHADOWS the global list wholesale (settings-framework.md resolution; no novel
merge semantics for one setting). Pinning from the Settings dialog's **App tab** when only a
global list exists starts the app list as a **copy of the current effective list** plus the
change (copy-on-write), so "my global pins plus one app-specific control" works naturally at
the moment of divergence; after divergence, global changes no longer flow into that app — the
normal shadow trade-off, stated. A global pin referencing an app-specific setting simply
doesn't resolve in other apps and is skipped there (§6) — accepted, documented.

### 2. Metadata declares the default pin set in the `chrome` block

```jsonc
"chrome": { "topbar": { "pins": ["theme.color", "my.refresh-rate"] } }
```

Consistent with `chrome.<container>.labelStyle` defaulting (ADR-0019): the block sets the
DEFAULT of `chrome.topbar.pins`; users override via the pin affordances. Metadata 1.1 shipped
with #108, so this new validated field bumps **metadataVersion to 1.2** (KNOWN_METADATA_VERSIONS
gains it; the pins validation is `schema12`-gated; stored 1.0/1.1 docs are untouched — the
ADR-0015 version discipline). Server-side validation (MetadataValidator, mirrored in the
interpreter, pinned by a `metadata/vectors/` fixture): entries must be strings; each id must be
an app-declared `settings[]` id whose scopes include `global` (§3's compact surface reads and
writes global — an app-only setting could never honor a pinned write), or a framework-pinnable
id (`theme.color`, `theme.density`, `chrome.themes`); unknown ids are REJECTED at publish (a
typo'd pin is dead chrome). **Version gating**: `chrome.topbar.pins` is validated (and its
default honored) only at metadataVersion **1.2+**. In a 1.0/1.1 document the field is IGNORED
at publish (unknown chrome subfields remain tolerated, the existing rule) AND ignored by the
interpreter — no default contribution; pin defaults require declaring 1.2. All three arms are
vector-pinned: 1.1-with-pins publishes but the client arm shows the framework default;
1.2-with-invalid-pins rejects; 1.2-with-valid-pins honors the default. **What publish validation guarantees is reference existence only**
— compact renderability is a CLIENT capability (custom widgets register client-side), so the
runtime skip-with-warning (§6) is the documented contract for a valid-but-unpinnable id, not an
error state. The interpreter drops invalid entries defensively (stored-doc tolerance
discipline).

There is deliberately NO per-item `ui.pin` field — one mechanism, one ordered list.

### 3. Item kinds and renditions: a widget registry with a `compact` variant

A pinned control renders under `chrome.topbar.labelStyle` (icon-only in the demo), so pinnable
items need a compact rendition alongside their settings-row form. The settings package gains a
**widget registry** seam:

```ts
registerSettingWidget(name, {
  compact: boolean; // introspectable capability — pinnable(id) reads this, never probe-renders
  render(decl, value, commit, variant: 'row' | 'compact'): ReactNode;
})
```

- `SettingsDialog` rows resolve `ui.widget` through the registry first, falling back to the
  built-in type-driven widgets (`variant: 'row'`).
- The topbar strip renders the same registry with `variant: 'compact'`.
- **Pinnable** = the resolved widget descriptor declares `compact: true`: built-in `enum`
  (Segmented from declared `values`, compact labels) and `boolean` (a toggle) do; built-in
  `string`/`number` do not (no honest compact form) unless a registered widget provides one.
- **The compact surface reads AND writes the `global` value, explicitly** — exactly what
  today's hardcoded ThemeSwitcher does (#89). The strip is global chrome; a quick control
  adjusts your global setting, not a scoped override — and it DISPLAYS the global value (not
  the cascade-effective one), so what it shows is always what it controls. A shadowing app
  override is the Settings dialog's territory (its rows + source badges explain it). To make
  this coherent, **a value item is pinnable only if its scopes include `global`** — enforced in
  the §2 publish validation, the pin-toggle predicate, and the strip's skip rule. One rule, no
  per-pin provenance to track. (Action items have no value and are exempt.)

**Action items are framework-only.** `SettingType` gains `'action'`: a declaration with NO
value — never persisted, no scope/source/reset UI, `sensitive` meaningless; its row renders a
button, its compact rendition a `LabeledAction` (icon from the new optional `ui.icon`).
**Metadata `settings[]` may NOT declare `type: "action"`** — rejected at publish (1.2) and
dropped by the interpreter: a metadata-declared action would be a second user-action mechanism
outside the Actions Framework (ADR-0019 owns validation/auth/enablement/audit for those), and
publish-time validation could never know whether a handler exists. Framework-EMITTED action
items (only `chrome.themes` this phase) are code-defined with their handler supplied by the
same code: the shell passes an `actions: Record<settingId, () => void>` map to both surfaces
(the settings framework stays mechanism, the shell stays policy). An action id with no handler
renders disabled with a console warning. Action declarations carry `scopes` for ROW PLACEMENT
only (which dialog tabs list them — no bypass of the scope-based tab filter; `chrome.themes`
declares `['global']`, so it rows on the Global tab); scope means nothing else for an action
(no value, no override), and the §3 include-`global` pinnability rule doesn't apply to actions
(it exists for writes). Apps that want a topbar action have `actions[]` (ADR-0019) — this ADR
adds nothing to that surface.

### 4. The user re-places items from the Settings dialog

Every pinnable row gets a **pin toggle** (push-pin icon button, `aria-pressed`, `data-pin`
hook). Pinning appends the id to `chrome.topbar.pins`; unpinning removes it. The write lands at
the ACTIVE TAB's scope with the §1 copy-on-write rule (an App-tab toggle with no app list yet
starts from the effective list), and every write persists the normalized, stale-pruned form
(§1). The dialog receives an optional `pinning` prop (`{ pinnable(id), isPinned(id),
toggle(id, scope) }`) from the shell — absent, no toggles render (the settings package stays
host-agnostic).

### 5. The theme controls become settings items

- `theme.color` / `theme.density` lose `ui.hidden` and gain `ui.widget: "theme-color"` /
  `"theme-density"`. The shell registers those widgets ONCE, rendering an engine-driven
  **dropdown (Select)** per axis (row and compact variants are the same control; *amended by
  #110* — originally a Segmented strip, changed because the option list is unbounded and
  runtime-dynamic: user themes load async and grow it, and a closed dropdown keeps the topbar
  cluster compact. The generic pinned `enum` built-in keeps its Segmented — its option set is
  small and declaration-fixed). Theme ids are runtime-dynamic, which is exactly why these stay
  custom widgets and the declarations stay `string`-typed; #89 unchanged: the setting remains
  the single authority, the widget reports picks, apply-effects drive the engine.
- A new framework-emitted `chrome.themes` **action** item (title "Themes", `ui.icon: "palette"`,
  group "Appearance"; `theme.color`/`theme.density` join that group) whose shell-supplied handler
  opens `dialog.sc-themes`. The hardcoded `ThemeSwitcher` + Themes `LabeledAction` leave the
  topbar; `theme-switcher.tsx` becomes the widget implementation.

### 6. The topbar pin strip

A `TopbarPins` component between the menu bar spacer and Add Panel: reads the effective
`chrome.topbar.pins`, renders each resolvable id through the registry (`compact`,
`chrome.topbar.labelStyle`-aware for actions), and SKIPS — with one console warning — ids that
are unknown, unpinnable, or hidden-invalid. Pinned value-widgets stay disabled until
`settingsLoaded` (the #89 pre-load-pick rule carries over).

## Not in scope

Panel/view-scope pinning (topbar is app chrome); drag-reordering the strip (list order is
metadata/user-list order; a reorder UI can come later without a contract change); pinning
framework dialog-presentation enums (nothing stops it later — they are ordinary enum items, but
they stay out of the default sets).

## Delivery (slices)

1. **Framework**: `action` type (framework-fenced) + `ui.icon` + widget-descriptor registry +
   pin toggles in `SettingsDialog` + `chrome.topbar.pins` emission (stored-value contract,
   copy-on-write toggle writes) + metadataVersion 1.2 with the chrome-block default + server
   validation + `metadata/vectors/` fixture arms.
2. **Migration**: `TopbarPins` strip; theme widgets registered; `chrome.themes` action;
   hardcoded switcher/Themes button removed; unit + e2e migration (theme specs drive the
   switcher via its pinned rendition).

## Consequences

- The topbar becomes metadata- and user-composable; apps promote their own settings (an enum
  refresh-rate, a boolean sound toggle) to one-click chrome.
- `theme.color`/`theme.density` appear in the Settings dialog for the first time (rows render
  the same engine-driven control as the pins — one implementation).
- The settings package gains two small, host-agnostic seams (widget registry, pinning prop);
  everything policy-shaped stays in the app-shell.
- Existing persisted settings are untouched; a user who never pins sees no change beyond the
  new rows and default-identical topbar.
