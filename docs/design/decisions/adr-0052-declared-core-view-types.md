# ADR-0052 — core view types declared on the panel contract

**Status**: Proposed (#278)
**Issue**: [#278](https://gitlab.com/soliscode/soliscode-webui/-/issues/278) (doc 16 G1/G4: the KPI tile)
**Feature spec**: [features/kpi-tile.md](../features/kpi-tile.md)

**Amends**
- [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md) D4 ("One registry; two levels of
  context") and D5 ("Core view types keep their existing config shape"): a NEW core view type may be
  *declared* like a pack type (slots, `data`, options) and receive only `PanelContext`. Such a type is
  written with `bind` and `config` like a pack view. The four existing core types (`table`, `chart`,
  `form`, `record`) are unchanged.
- [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md) D2: `kpi` joins the reserved ids a pack
  may not take.

## Context

Doc 16 G4 says the new core view types (KPI tile, Markdown panel) are written against the public
panel contract **only**: "if they cannot be, the contract is not ready". G2 says every panel type is
usable from metadata alone: type, table, bind, config, settingDefaults. #278 is the first such type.

ADR-0045 built two paths and nothing between them:

- **Pack types** (`<packId>.<name>`) have a declaration, are validated by `bind`/`config` against it, and
  mount through `mountPackView` with `PanelContext` only.
- **Core types** are unqualified, have no declaration, take their own config shape, and mount through
  `mountViewContent`'s if-chain with the internal superset. Publish refuses `bind` on them
  (`ViewBindings.checkView`: *"'bind' is for pack view types; a core view binds through its config"*).

A core type on the public contract fits neither path. It is not a pack: it is compiled into the shell and
the server, and it is unqualified (D2). But it needs everything the pack path provides: a declaration,
the declaration-driven publish rules, the feed and the context.

### Facts the design rests on

1. **Every call site that tells a pack type from a core type.** `git grep -nE "isPackViewType|packType\("
   -- client/packages/*/src server/*/src/main` (main sources):
   - client `interpreter.ts` (3): `interpretLinking`'s 1.25 gate (`:3657`), `interpretPackCommands`
     (`:3660`), `interpretPackKeys` (`:3768`: `bind` and `options` are read for pack types only);
   - client `app-shell.tsx` (2): `panelHasChart` keep-alive (`:398`), and the `mountViewContent`
     dispatch to `mountPackView` (`:1212`);
   - server `MetadataValidator.validateViewContent` (`:848` `known`, `:897` `packType` for
     `ViewCommandMappings`), and `ViewBindings.checkView` (the version gate, `bind`/`config`, and
     `settingDefaults`' consumed list).
2. **The mount reads only the registry interface.** `mountPackView` calls `deps.registry.viewType`,
   `.indexState`, `.whenSettled`, `.problem`, `.load` (`pack-view.ts:119-300`). A type whose
   `viewType` is defined never waits for the pack index (`:135-160`): the wait is only for an unknown type.
3. **The registry refuses client-side registration on purpose** (`packs.ts:84-88`): a pack an
   application could register would defeat "panels from metadata alone". A core type is not an
   application's: it is the framework's, the same in every shell build.
4. **The validator's pack rules read only a `PackDeclaration.ViewType`** (`ViewBindings.checkPackView`,
   `ViewCommandMappings.check`), never the pack it came from.
5. **The core consumed settings are already a pinned pair**: `ViewTypeCatalog.CORE_CONSUMED_SETTINGS`
   (Java) and `CONSUMED_BY_VIEW_TYPE` (TS), pinned by `metadata/vectors/view-types/consumed-settings.json`.
6. **The public-contract proof for the finance pack is an import rule** (`.dependency-cruiser.cjs`,
   `packs-use-only-the-public-contract`), which `pnpm arch` enforces.

## Decision

### D1. A declared core type is a view-type declaration with no pack

A **declared core type** has exactly the declaration a pack view type has (ADR-0045 D3: `name`,
`title`, `data`, `slots`, `options`, `settings`), parsed by the same parser in each language, with three
differences:

- its type is its **unqualified** name (`kpi`), not `<packId>.<name>`;
- it is contract **1**: it declares no `commands` (a core type that sends would need ADR-0048's
  mapping for a core view, which no type needs yet);
- its settings, if it ever declares any, are named `<name>.*`, the namespace rule a pack's follow.

Each language parses it with a new entry point beside the pack parser (`parseCoreViewType`), which
calls the existing per-view-type parse with the name as the namespace and returns the unqualified type.
A declaration that does not parse is a programming error: Java fails class initialisation, and a TS
test parses every one.

### D2. One declaration, two runtime copies, one fixture

The runtime copies are a Java resource in `webui-metadata`
(`com/soliscode/webui/metadata/core-view-types.json`) and a TS constant in `app-shell`
(`core-panels/declarations.ts`). Both are pinned to **`metadata/vectors/view-types/core-view-types.json`**:
each language's test asserts its copy is deep-equal to the fixture. This is the consumed-settings
precedent (fact 5); neither build reads the other's tree, so the server boots without a client build
and the published `app-shell` carries its own copy.

`consumed-settings.json` gains the new type's entry (its declared settings, empty for `kpi`), so its
keys stay the full core set, which S7's schema generator reads (ADR-0045 §S7).

The advisory JSON Schema (`@soliscode/app-schema`) closes a declared core view's `bind` and `config`
from the same declaration it would read for a pack view. That obeys S7's rule (close only what publish
closes at every version): below its version publish refuses the type outright, so a closed `bind` is
never stricter there.

### D3. The server: the catalog answers for declared core types

`ViewTypeCatalog` gains the declared core types, built from the resource, the same in every catalog
(`CORE` included). `packType(type)` becomes **`declaredType(type)`**: a pack type's declaration, or a
declared core type's. Every reader of `packType` (fact 1) reads a declaration's slots, options and
intents, never its pack (fact 4), so each keeps its meaning:

- `ViewBindings.known`: a declared core type is known.
- `ViewBindings.checkView`: a declared core type gets the pack-view rules (`table` required, `bind`,
  `config`, the `highlight` refusal, `settingDefaults` against its declared settings). Its **version
  gate is its own** (`kpi`: 1.32, D5), not 1.22.
- `ViewCommandMappings`: unchanged. It refuses `commands` on an unqualified type before it reads the
  declaration (`!isPack`), so a declared core type cannot take `commands`.
- `PackDeclaration.reservedIds()` gains every declared core name, so no pack can take the id `kpi`.

### D4. The client: core panels beside the pack registry, on the pack mount

- **`app-shell/src/core-panels/`** holds each declared core type's mount, written on
  `@soliscode/panel-sdk` only. A new arch rule, **`core-panels-use-only-the-public-contract`**, refuses
  any import from it but the SDK, its own directory, and the shared modules: the finance rule's shape
  (fact 6), and the G4 proof for core types.
- **`withCorePanels(registry)`** wraps the window's pack registry. For a declared core type, `viewType`
  returns its declaration, `problem` is undefined, `load` resolves its mount at contract 1, and
  `consumedSettings` its declared settings; everything else delegates. It registers nothing into the
  pack registry, so fact 3's rule stands: the core set is fixed at build time.
- **`isDeclaredViewType(type)`** (pack-qualified, or a declared core name) replaces `isPackViewType` at
  the call sites that mean "has a declaration" (fact 1): `interpretPackKeys` (`bind`, `options`),
  `interpretLinking`'s gate, `panelHasChart`, and the `mountViewContent` dispatch.
  `interpretPackCommands` keeps `isPackViewType`: a core type has no commands (D1).
- `mountPackView` is unchanged. A declared core type's declaration is always known (fact 2), so its
  panels never wait for, or depend on, `/packs/index.json`.

### D5. Version

A declared core type is refused below the metadataVersion that introduces it (`kpi`: **1.32**,
*"view type 'kpi' requires metadataVersion 1.32+"*), and the client renders it only from that version.
Below it, the client shows the unknown-type problem it shows today. Adding a type to an existing
version would let a 1.31 document publish against a server that renders it and a client that does not.

## Alternatives considered

- **Ship the KPI tile as a pack** (`core.kpi`, or in a "core" pack). Rejected: every pack is
  operator-installed (ADR-0046 D1), so a core panel would vanish from any deployment that did not install
  it, and a bundled document could not name it (ADR-0046 D5). G1 says core panels ship in the framework.
- **Give the KPI tile a hand-written core config shape**, as `chart` has. Rejected: the type would then
  need its own publish rules in both languages and a mount on `CoreContext`, and would prove nothing
  about the public contract (G4).
- **Read the client's declaration from the server build** (a Maven resource copied from
  `client/`). Rejected: ADR-0046 removed exactly that coupling for the finance pack; a fixture-pinned pair
  has the same guarantee with no cross-tree build step.
- **Register core types into the pack registry.** Rejected: the registry's "no client registration"
  rule (fact 3) is what makes the pack set a server fact. A wrapper keeps that rule literally true.

## Consequences

- The KPI tile (#278) and the Markdown panel (#279) are each one declaration plus one mount, and their
  publish rules are the pack rules, already pinned by `metadata/vectors/packs/`.
- A future declared core type is: a declaration in the fixture and both copies, a mount in
  `core-panels/`, a version, and an entry in `consumed-settings.json`.
- A contract gap a core panel hits is closed in the SDK, as for a pack, which is the G4 intent.
