# ADR-0027: Sound overrides are framework-emitted `sound.<eventClass>` settings

- **Status**: Accepted (Codex design gate 2026-08-21: approve-with-changes; the event-class id
  contract, the honest override widget, and a wrong claim about sentinels are folded in below)
- **Issue**: #145
- **Implements**: `features/notifications-and-sounds.md` T10–T12 **in part** — the per-event-class
  override only. T12's master mute and volume are not delivered here (see §Scope)
- **Relates**: ADR-0026 §6 / #143 (the `soundRef` value rule this rides on), ADR-0022 (the
  framework-emitted `dialog.*` settings this copies), ADR-0023 (`chrome.*`), #89 (`theme.*`)
- **Date**: 2026-08-21

## Context

Everything for per-user sound overrides exists except the wire.

`SoundMap` implements `setOverride(eventClass, override)` with the full precedence model — a
concrete asset wins, `'none'` silences, `'default'`/absent falls back to the metadata declaration,
and a `userCustomizable: false` declaration locks the sound so the override is inert. It is
unit-tested. `SoundEngine` re-exports it. The `soundRef` setting type exists in both the client
interpreter and the Java validator, `SoundRefWidget` renders an input and a preview button, and #143
just gave its values a validation rule.

**`setOverride` has no callers.** `app-shell.tsx` seeds the notification runtime with `model.sounds`
and calls `map.configure(...)` on metadata updates — the declaration path only. A user can set a
sound and nothing happens: the value persists, the widget previews it, and the notification keeps
playing the metadata default. No error, no log. It is the least discoverable way for a feature to be
missing, and it is why #143's sink surface turned out to be a single preview button.

### The gap that shapes the design

T12 says the user picks *"default / none (mute) / an alternative from **the published asset list**"*.
**No published asset list exists.** Nothing in doc 07 declares one, and `sounds[]` carries only
`event`, `default` and `userCustomizable`. So the enum-over-published-assets reading of T12 is not
buildable without first inventing a metadata concept — a schema addition with its own version bump,
which is a larger change than wiring the override it is supposed to serve.

## Decision

### 1. The framework emits one `sound.<eventClass>` setting per customizable declaration

Exactly the pattern already used three times: `chrome.<container>.labelStyle` (ADR-0023),
`dialog.<id>.presentation` (ADR-0022), `theme.color`/`theme.density` (#89). The interpreter derives
them from `sounds[]` rather than apps declaring them, so the settings cannot drift from the event
classes that exist.

- one setting per `sounds[]` entry with `userCustomizable !== false` — a locked declaration emits
  **nothing**, because `SoundMap` would ignore the override anyway and a control that does nothing is
  worse than no control;
- `sound.` joins `chrome.`, `theme.` and `dialog.` as a **reserved prefix** in both the client
  interpreter and the Java `MetadataValidator`, so an app cannot squat the namespace;
- scope `['global', 'app']`, matching the other emitted settings: a sound preference is a property of
  the user, not of a panel.

**An event class becomes part of a setting id, so it needs a contract it does not currently have.**
Today `sounds[].event` is validated only as a non-empty string, on both sides. That is fine while it
is a map key and not fine once `sound.<eventClass>` is an id: a class with a space, a NUL, or a
`.`-shaped collision produces an unusable declaration, and **duplicate** classes produce duplicate
settings. Duplicates are the nastier half — `SoundMap` is last-declaration-wins, so a document
declaring the same class twice, once locked and once customizable, could emit a control that does
nothing. So this ADR adds two publish rules, mirrored client-side as drops:

- `sounds[].event` must match the id grammar already used for setting ids, so `sound.<event>` is a
  well-formed id by construction;
- `sounds[].event` must be **unique** within the document.

Both are server-rejected at publish and defensively dropped by the interpreter, the same split every
other metadata rule here uses.

### 2. Type `soundRef`, not an enum

Because there is no asset list to enumerate (above). `soundRef` already exists, already has a widget,
and #143 already gave it a validation rule reaching the settings package by injection — so this
composes with what is there instead of adding a parallel mechanism.

The cost is that T12's "alternative from the published asset list" becomes "any same-origin path",
which is **wider than specified and narrower than free-form**. Recorded rather than smuggled: if a
published asset list is ever introduced, the emitted setting's type is the thing to revisit.

**But the generic widget is dishonest for these rows**, and the design gate was right to stop it. The
stock `soundRef` control is an input plus a Preview button that calls `new Audio(ref)` — so with
sentinels as bare text, `default` renders as if it were a file path and previewing `none` genuinely
tries to fetch `/none`. The emitted settings therefore select a dedicated control via `ui.widget`,
presenting the three choices T12 actually names:

| choice | stored | |
|---|---|---|
| **Default** | the `'default'` sentinel | `SoundMap` falls back to the declaration |
| **Silent** | `'none'` | `SoundMap`'s existing sentinel |
| **Custom** | the path | the existing input + Preview, enabled only in this mode |

`type` stays `soundRef`, so #143's validation still applies to the custom path; only the *presentation*
is specialised, through the `ui.widget` seam that already exists for exactly this.

**Default stores the sentinel rather than resetting the override** — corrected during implementation.
Resetting reads better in the abstract, but it makes "no override" indistinguishable from "an
override that happens to equal the declaration's asset", so the control cannot render its own state:
a freshly-emitted setting would open showing **Custom**. The emitted setting therefore *defaults* to
`'default'` too, which is `SoundMap`'s existing vocabulary and unambiguous in both directions.

**Known and accepted**: clearing the Custom input leaves the box empty while the stored path stays
active — blank is "no path chosen yet", not a reset, so nothing is destroyed and the source badge and
Reset button still show the override. Confusing in a small way, safe in a large one; a remount or any
external change restores the stored value. The alternative — blank resets — is exactly the
destructive sequence MR review caught.

**The mode is local state, not derived per render.** Choosing Custom has to reveal the path input
*before* anything is stored, and the empty string it would otherwise commit is not a valid ref — so
the write is rejected, the control snaps back to Silent, and the input is unreachable. Selecting
Custom stores nothing; the path input writes when it holds a valid ref.

### 3. `'none'` and `'default'` are values of that setting, and both collide

`SoundMap` already reads them as sentinels. They therefore have to survive the `soundRef` validation
#143 added — and both do, because both are legal relative paths.

**That is also the flaw, and it applies to BOTH**: `isSafeAssetRef` accepts `'none'` and `'default'`
alike, so a user cannot select a file literally named either one in the app root. A draft of this
section named only `none`; the sentinel-as-default correction below makes `default` collide the same
way, and it is the same trade. **Deliberately accepted, and named here so it is not rediscovered as a
bug** — with the reasoning corrected, because a draft of this section offered "a sentinel no path can
spell (a leading `!`, say)" as the alternative and **there is no such string**: `isSafeAssetRef`
accepts any non-empty relative path without controls, backslashes or scheme syntax, so `!none` is
just as spellable as `none`. A genuinely impossible sentinel would need a different value *type* or a
validator exception for an otherwise-invalid string — both larger than the collision they avoid.

Switching sentinels is also not free: `'none'`/`'default'` are already persisted values and already
pinned by `SoundMap`'s tests. The tri-state widget above removes most of the sting anyway, since a
user picks **Silent** rather than typing `none`.

### 4. The wiring lives in app-shell, and re-applies on both change paths

app-shell is the composition root that already holds the `SettingsService` and the notification
runtime — and it is the only one that does; the detached `dialog-window-shell` has no runtime, so
sounds play in exactly one place. It:

- reads through an **app-scoped** accessor. These settings declare `['global', 'app']`, and an
  accessor built with an empty context skips the app scope outright — a value saved on the App tab
  would persist, display in the dialog, and never play. Found in MR review, and invisible to any test
  that only exercised the global scope;
- **applies every current `sound.*` effective value explicitly when the runtime is created.** Not a
  detail: `SettingsAccessor.watch()` does not fire on subscribe, so a subscription alone leaves every
  override unapplied until the user next changes one — the feature would look wired and do nothing
  until touched, which is the failure mode #145 is about in the first place;
- subscribes to settings changes and re-applies on each — this is what makes it *live*, per T12;
- re-applies on **runtime recreation**, which is the path that actually loses overrides.

**A draft of this section had that last point backwards**, warning that `map.configure(...)` would
drop overrides on a metadata update. It does not: `loadDeclarations` clears only the `declared` map,
while `overrides` is touched solely by the constructor and `setOverride`, so a metadata update
preserves them. The real loss path is the runtime effect keyed on
`[connection, toastNotifier, injectedPlayer]` — a connection change builds a **brand-new
`SoundMap`** seeded from declarations only, and every override is gone with no error and no log.

Which is the same class of bug as #145 itself, one level in, so the tests enumerate the paths rather
than trusting the argument: runtime creation, runtime **recreation** on a connection change, settings
load, a local change, an external cross-window change, and a metadata update.

## Scope

**In**: emitting the settings, wiring them to `setOverride`, both change paths, and the reserved
prefix on both sides. Also — found while implementing — the interpreter now drops a declaration whose
asset fails the #141 rule: the declaration gained a *second* consumer in the emitted setting's
`default`, and a declaration default is not a stored value, so nothing downstream would have checked
it.

**Out, deliberately**: T12's *"master sounds-enabled toggle and volume"* — so **T12 is not complete
after this**, and the ADR should not be read as claiming it is. `SoundMap` has `setMuted` already, so
the toggle is a small follow-on; volume has **no representation anywhere** in the sound engine, and
inventing one is a feature rather than a wiring. Filed separately rather than half-built here.

## Consequences

- A sound setting starts doing something, which is the point.
- One more framework-emitted namespace; the settings dialog gains a "Sounds" group whose size follows
  the app's `sounds[]`.
- An app with no `sounds[]` emits nothing and sees no change.
- #143's injected `soundRef` validator now guards a setting the framework itself emits, so the two
  changes have to stay wired together — the composition-root test from #143 already asserts that.
