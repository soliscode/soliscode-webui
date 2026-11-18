# ADR-0052 — core view types declared on the panel contract

**Status**: Accepted (#278), 2026-11-15. Design gate: 3 rounds, the stand-in reviewer; Codex was at its
usage limit, so a retroactive Codex design review is owed (#308)
**Issue**: [#278](https://gitlab.com/soliscode/soliscode-webui/-/issues/278) (doc 16 G1/G4: the KPI tile)
**Feature spec**: [features/kpi-tile.md](../features/kpi-tile.md)

**Amends**
- [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md) D4 ("One registry; two levels of
  context") and D5 ("Core view types keep their existing config shape"): a NEW core view type may be
  *declared* like a pack type (slots, `data`, options) and receive only `PanelContext`. Such a type is
  written with `bind` and `config` like a pack view. The four existing core types (`table`, `chart`,
  `form`, `record`) are unchanged.
- [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md) D2: every declared core name (`kpi`)
  joins the ids a pack may not take, in both languages.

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

1. **Every main-source site that tells a pack type from a core type.**
   `git grep -nE "isPackViewType|packType\(|indexOf\('\.'\)" -- 'server/*/src/main' 'client/packages/*/src'`
   (excluding tests), plus the core-type lists (`VIEW_TYPES`, `RESERVED_IDS`, `consumed-settings.json`'s
   readers):
   - client `interpreter.ts`: `interpretLinking`'s 1.25 gate (`:3657`), `interpretPackCommands`
     (`:3660`), `interpretPackKeys` (`:3768`: `bind` and `options` are read for pack types only);
   - client `app-shell.tsx`: `panelHasChart` keep-alive (`:398`) and the `mountViewContent` dispatch
     to `mountPackView` (`:1212`);
   - client `view-settings.ts:70`: a type not in `CONSUMED_BY_VIEW_TYPE` asks the pack registry;
   - client `panel-sdk/src/declaration.ts:43-55`: `RESERVED_IDS`, the pack ids the SDK's parser refuses;
   - client `app-schema`: `catalog.ts` reads `consumed-settings.json`, and `generate.ts:161-169` gives
     each of its keys `coreViewRule`, which refuses `bind` (`:115`);
   - server `MetadataValidator.validateViewContent`: `known` (`:848`), and `packType` plus the
     `indexOf('.')` "is qualified" flag for `ViewCommandMappings` (`:898`);
   - server `ViewBindings.checkView`: the 1.22 gate, `bind`/`config`, and `settingDefaults`' consumed list;
   - server `UnlinkRules.java:105`: `keepable = "chart".equals(type) || type.indexOf('.') > 0`;
   - server `PackDeclaration.reservedIds()` (`:488-495`) and its setting-namespace `indexOf('.')` (`:492`).
2. **The mount reads only the registry interface.** `mountPackView` calls `deps.registry.viewType`,
   `.indexState`, `.whenSettled`, `.problem`, `.load` (`pack-view.ts:119-300`). A type whose
   `viewType` is defined never waits for the pack index (`:135-160`): the wait is only for an unknown type.
3. **The registry refuses client-side registration on purpose** (`packs.ts:84-88`): a pack an
   application could register would defeat "panels from metadata alone". A core type is not an
   application's: it is the framework's, the same in every shell build.
4. **The validator's pack rules read only a `PackDeclaration.ViewType`** (`ViewBindings.checkPackView`,
   `ViewCommandMappings.check`), never the pack it came from.
5. **The core consumed settings are a pinned pair**: `ViewTypeCatalog.CORE_CONSUMED_SETTINGS` (Java) and
   `CONSUMED_BY_VIEW_TYPE` (TS), pinned by `metadata/vectors/view-types/consumed-settings.json`.
6. **The public-contract proof for the finance pack is an import rule** (`.dependency-cruiser.cjs`,
   `packs-use-only-the-public-contract`), which `pnpm arch` enforces.
7. **The per-view-type parsers exist in both languages but are private**: TS `viewType()`
   (`declaration.ts:215`) builds `type: \`${packId}.${name}\`` (`:243`); Java `PackDeclaration.viewType`
   (`:172`) is private and the caller keys it `id + "." + name` (`:158`).
8. **Java initialisation order.** `PackDeclaration.RESERVED_IDS = reservedIds()` (`:44`) runs before the
   parser's own constant sets (`:45-53`) and already reads `ViewTypeCatalog.CORE_CONSUMED_SETTINGS`. A
   parse of the core declarations inside `ViewTypeCatalog`'s or `PackDeclaration`'s static initialiser
   could run the parser before those sets are assigned.

## Decision

### D1. A declared core type is a view-type declaration with no pack

A **declared core type** has the declaration a pack view type has (ADR-0045 D3: `name`, `title`,
`data`, `slots`, `options`), parsed by the same per-view-type parser in each language, with these
differences:

- its type is its **unqualified** name (`kpi`), not `<packId>.<name>`;
- it is contract **1**: it declares no `commands`. A core type that sends would need ADR-0048's
  mapping for a core view, which no type needs yet;
- it declares no `settings` in this release. A setting would have to reach the settings service, the
  settings menu and the server's namespace rule, which today read only the pack registry
  (`followPackSettings`, `app-shell.tsx:1696`, `dialog-window-shell.tsx:129`) and `packIds()`. The parser
  refuses a non-empty `settings`, so the path is built with the first type that needs it;
- it carries **`since`**, the metadataVersion that introduces it (D5).

**The parser entry point.** The SDK exports **`parseCoreViewType(entry)`**, taking a fixture entry `{ since, declaration }` and checking `since`
as a `major.minor`, beside
`parsePackDeclaration`. It is public API (the advisory-schema CLI uses it too), documented as the
framework's own, which a pack never needs. It runs the existing per-view-type parse (fact 7) with the
name as the namespace, then returns the declaration with `type` set to the name. Java gains the same as
a package-private `PackDeclaration.parseCoreViewType(JsonNode)`. A declaration that does not parse is a
programming error: Java fails at first use (D3), and a TS test parses every one. The SDK export makes
this a published-surface change, so `tools/pack-template/verify.sh` runs.

### D2. One declaration, two runtime copies, one fixture

The fixture is **`metadata/vectors/view-types/core-view-types.json`**:

```json
{ "viewTypes": [ { "since": "1.32", "declaration": { "name": "kpi", "title": "KPI", … } } ] }
```

Its runtime copies are a Java resource in `webui-metadata`
(`com/soliscode/webui/metadata/core-view-types.json`) and a TS constant in `app-shell`
(`core-view-types.ts`). Each language's test asserts its copy is deep-equal to the fixture. That is the
consumed-settings precedent (fact 5). Neither build reads the other's tree, so the server boots without
a client build and the published `app-shell` carries its own copy.

**`consumed-settings.json` stays the four undeclared core types.** A declared type's consumed settings
are its declaration's (none for `kpi`), as a pack type's are. Its keys keep meaning "a core type with
its own config shape", which the schema generator relies on (fact 1).

**The advisory JSON Schema** (`@soliscode/app-schema`). `readCatalog` also returns the declared core
types, parsed by `parseCoreViewType`, and embeds them in `dist/catalog.json`. The generator lists each
declared core type once in `viewTypes` and gives it `packViewRule`, with `commands` refused, in place of
`coreViewRule`. The new fixture joins the package's Turbo build inputs. That obeys S7's rule (close only
what publish closes at every version): below its `since` publish refuses the type outright, so a closed
`bind` is never stricter there. A schema test validates a corpus `kpi` document.

### D3. The server: the catalog answers for declared core types

A new holder class, **`DeclaredCoreTypes`**, owns the declared core types:

- **`NAMES`**, a literal set (`kpi`), which `PackDeclaration.reservedIds()` reads. It needs no parse,
  so fact 8's cycle cannot form. A test pins `NAMES` to the fixture's names.
- **The parsed declarations**, built in a lazily initialised nested holder on first use.
  `ViewTypeCatalog.declaredType` consults it **per call**, and no constructor or static initialiser
  touches it (`CORE` is built in `ViewTypeCatalog`'s static initialiser, before
  `CORE_CONSUMED_SETTINGS`, so a constructor that read the holder would re-form fact 8's cycle). The
  constraint is commented at the site, and a test loads `ViewTypeCatalog` first in a fresh, isolated class loader.
  A broken resource fails at first use.

`ViewTypeCatalog.packType(type)` becomes **`declaredType(type)`**: a pack type's declaration, or a
declared core type's (the same in every catalog, `CORE` included). Every reader keeps its meaning,
because each reads a declaration's slots, options and intents, never its pack (fact 4):

- `ViewBindings.known`: a declared core type is known.
- `ViewBindings.checkView`:
  - **below its `since`**: exactly one error, *"view type 'kpi' requires metadataVersion 1.32+"*, and
    no other rule of this method runs for the view (no slot, option, `bind` or `settingDefaults` errors);
  - **from its `since`**: the pack-view rules (`table` required, `bind`, `config`, the `highlight`
    refusal, `settingDefaults` against its declared settings, so any entry is refused for `kpi`), plus
    one rule a pack does not have: **`linking.emits` is refused** (*"a 'kpi' view reports no selection,
    so it cannot emit"*). A declared core type reports no selection in this release, and an emit rule
    would publish clean and never fire.
  - The non-declared core message becomes *"'bind' is for declared view types; this core view binds
    through its config"*.
- `ViewCommandMappings`: unchanged. It refuses `commands` on an unqualified type before it reads the
  declaration, so a declared core type cannot take `commands`.
- `UnlinkRules`: unchanged. `onUnlink: "keep"` stays valid on a chart or a **pack** view only, and is
  refused on `kpi`: the tile keeps no history, so keeping a scope buys it nothing. A
  `link-unlink/cases.json` case pins the refusal on a `kpi` in both languages.
- `PackDeclaration.reservedIds()` adds `DeclaredCoreTypes.NAMES`; the SDK's `RESERVED_IDS` adds the
  same names. A `packs/declarations.json` case, "a pack id that is a declared core type", pins it in both
  languages.

### D4. The client: core panels beside the pack registry, on the pack mount

- **`app-shell/src/core-panels/`** holds each declared core type's mount, written on
  `@soliscode/panel-sdk` only. A new arch rule, **`core-panels-use-only-the-public-contract`**, refuses
  any import from it but the SDK, its own directory, and the shared modules: the finance rule's shape
  (fact 6), and the G4 proof for core types.
- **`app-shell/src/core-view-types.ts`** (outside `core-panels/`, since it imports the `PackRegistry`
  type) holds the declaration copy (D2), `isDeclaredCoreType(type)`, and **`withCorePanels(registry)`**.
  The wrapper answers a declared core type itself: `viewType` returns its declaration, `problem` is
  undefined, `load` resolves its mount at contract 1, `consumedSettings` is empty. Everything else
  delegates. It registers nothing into the pack registry, so fact 3's rule stands: the core set is fixed
  at build time.
- **The interpreter decides, with the version.** A view whose type is a declared core type at or above
  its `since` is interpreted as a declared view: `bind` and `options` are read (`interpretPackKeys`),
  and the `ViewModel` carries **`coreDeclared: true`**. Below its `since`, neither: the view is an
  unknown type.
- **The dispatch** (`mountViewContent`) and `panelHasChart` take `isPackViewType(type) ||
  view.coreDeclared === true`. So a 1.31 document naming `kpi` shows today's *"uses type kpi, which this
  client cannot render"* problem.
- **Unchanged**: `interpretPackCommands` and `interpretLinking`'s `onUnlink` gate keep `isPackViewType`
  (no commands, no `keep`, D3), and `view-settings.ts`'s fallback asks the unwrapped window registry, which answers empty for a
  core name, as the wrapper would.
- `mountPackView` is unchanged. Every message a core view can reach is already type-neutral (it names
  the view type's `title`); the pack-specific ones (*"Loading panel pack…"*, *"No installed panel pack
  provides…"*, the index messages) are reached only for a type with no declaration. *(Corrected by
  ADR-0054 D3: "Loading panel pack…" is shown to every declared type before its first mount; it becomes
  "Loading…" for a declared core type, and a declared core type's mount may load lazily.)* A declared core type's
  declaration is always known (fact 2), so its panels never wait for, or depend on, `/packs/index.json`.

### D5. Version

A declared core type is refused below its `since` (`kpi`: **1.32**), and the client renders it only
from there (D3, D4). Adding a type to an existing version would let a 1.31 document publish against a
server that renders it and a client that does not. `packs/views.json` pins `kpi` at 1.21, 1.31 and
1.32 for both languages.

## Alternatives considered

- **Ship the KPI tile as a pack** (`core.kpi`, or in a "core" pack). Rejected: every pack is
  operator-installed (ADR-0046 D1), so a core panel would vanish from any deployment that did not install
  it, and a bundled document could not name it (ADR-0046 D5). G1 says core panels ship in the framework.
- **Give the KPI tile a hand-written core config shape**, as `chart` has. Rejected: the type would then
  need its own publish rules in both languages and a mount on `CoreContext`, and would prove nothing
  about the public contract (G4).
- **Read the client's declaration from the server build** (a Maven resource copied from
  `client/`). Rejected: ADR-0046 removed exactly that coupling for the finance pack. A fixture-pinned pair
  has the same guarantee with no cross-tree build step.
- **Register core types into the pack registry.** Rejected: the registry's "no client registration"
  rule (fact 3) is what makes the pack set a server fact. A wrapper keeps that rule literally true.

## Consequences

- The KPI tile (#278) and the Markdown panel (#279) are each one declaration plus one mount. Their
  publish rules are the pack rules, pinned for `kpi` by new `packs/views.json` cases.
- A future declared core type needs: a fixture entry and both copies, a mount in `core-panels/`, and
  a `since`. A type that needs settings, commands or selection first builds that path (D1, D3).
- A contract gap a core panel hits is closed in the SDK, as for a pack, which is the G4 intent.
