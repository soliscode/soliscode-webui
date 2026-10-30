# ADR-0049 — the first-run layout and the event log come from metadata

**Status**: Accepted (#282), 2026-10-29. Design gate: 6 rounds (1 to 4 Codex; 5 and 6 the stand-in
reviewer at Opus max while Codex was at its limit; a retroactive Codex design check is owed, #308)
**Issue**: #282 (doc 16 G5: an application from metadata alone; a prerequisite of the market app, #300)

**Amends**
- [ADR-0032](adr-0032-panel-events.md) §5: the event log is enabled by the application's metadata,
  not by an app-code prop.
- [ADR-0031](adr-0031-direct-panel-links.md), "First-run seeded links": the first-run links are
  declared by the application's metadata, not by an app-code prop.

## Context

Doc 16 G5 requires an application served by the stock shell with no application-specific client code.
Today three things a served app needs are app code, all in the demo client's entry, all keyed by app id
(`client/apps/demo/src/shell.tsx`):

1. `DEFAULT_PANELS_BY_APP` (`:35-44`): the panels opened on a user's first run, passed as
   `AppShellProps.defaultPanels` (`:185`).
2. `DEFAULT_LINKS_BY_APP` (`:65-70`): the direct links seeded on first run, passed as
   `AppShellProps.defaultLinks` (`:186`, ADR-0031).
3. `EVENT_LOG_APPS` (`:63`): the apps given the framework's panel-event log, passed as
   `AppShellProps.builtinEventLog` (`:187`, ADR-0032 §5).

A new application, such as the market app (#300), can only get any of them by editing that file.

### Facts the design rests on

Each fact names its source. The commands that prove them are posted to #282 ("Facts: the commands"),
re-derived against `main` by the round-6 reviewer.

1. **When the defaults apply today** (`app-shell.tsx`, `handleLayoutReady`, `:5120-5240`). All of
   these must hold:
   - the window won the main-window claim;
   - the user's workspace document (`${app.id}:default`, server-side, per user) loaded with no entry
     or an empty document;
   - the layout is still empty.

   The panels open in order (the first is the anchor, the second goes right, the rest go below), with
   autosave suppressed and no audit.
   - Links are seeded through the audit-free `panelLinks.seed`, only between panels that opened.
   - A saved workspace, even an empty one, is never re-seeded.
   - A default naming a panel the model lacks is skipped silently (`openWith` returns at `:3490-3493`).
2. **Role-forbidden panels never reach the client.** `MetadataFilter` prunes panels by `requiredRoles`
   (`MetadataFilter.java:82-107`), and the actions and menus that open them. `defaultWorkspace` and
   `chrome.eventLog` pass through it untouched today (it also strips `tables[].sourceOptions`, which is
   not role filtering). An app-gated session gets a skeleton document with no panels (`:333-345`).
3. **The event log is one model panel.** `withEventLog` adds `chrome.event-log` (view type
   `sc-event-log`, `requiredRoles: []`) to `model.panels` when the flag is on and the app does not
   declare that id (`event-log-view.ts:68-87`, `:392-398`).
   - That gives one catalog entry and nothing else: no menus, no actions.
   - It is applied again on every live metadata refresh (`app-shell.tsx:6013`).
   - An app that names `sc-event-log` in its own panel gets a placeholder (`mountsEventLog`,
     `:1251`), unless that panel's id is exactly `chrome.event-log`: `mountsEventLog` accepts the
     framework's id and type as a pair (`event-log-view.ts:89-103`).
   - If the app declares a panel with the id `chrome.event-log` itself, `withEventLog` keeps the APP's
     panel (`:392-398`, pinned by `event-log-view.test.ts:226`). Nothing reserves the id at publish:
     panel ids take `MetadataIds.problem` only (`MetadataValidator.java:642`).
4. **ADR-0032 §5's reason for the gate.** "A builtin panel is otherwise injected into every app's
   catalog — including an application author's — with no docs, no role gating and no publish
   validation" (`adr-0032-panel-events.md:226-231`). The concern is an author being SURPRISED by a
   panel they did not ask for. It is not about who may debug.
5. **doc 07 names `defaultWorkspace`** (`07-metadata-schema.md:47`) as a placeholder with no shape.
   Nothing parses it, and no validator rule exists, so a document of ANY version may carry the key
   today and publish. Unknown `chrome` keys are deliberately ignored (`MetadataValidator.java`,
   `validateChrome`).
6. **Link usefulness** is decided by `inertReasonFor(emits, sinkConsumes)` (`link-candidates.ts`): a
   link is useful when the source emits some context type the sink consumes. The link picker shows a
   useless pair disabled, with the reason.
7. **The bundled documents.**
   - `demo.json` is at 1.9: its defaults are four panels and two links, and it has the event log.
   - `demo-system.json` is at 1.20: five panels, no links, and the event log.
   - `dev-harness.json` is at 1.23: no defaults, and the event log on through its own shell's prop
     (`dev-harness/src/shell.tsx:135`).
   - The demo and demo-system e2e suites assert the default panels and links (`market.spec.ts:64-91`,
     `:141-158`; the e2e-system specs). The dev-harness `event-log.spec.ts` opens the log from the
     catalog.

## Decision

### D1. `defaultWorkspace`: the first run, declared (metadataVersion 1.24)

```json
"defaultWorkspace": {
  "panels": ["panel.watchlist", "panel.price-chart", "panel.blotter", "panel.order"],
  "links": {
    "panel.price-chart": ["panel.watchlist"],
    "panel.blotter": ["panel.watchlist"]
  }
}
```

- **What a first run is, exactly** (Fact 1, unchanged): the user's saved workspace document for the
  app is MISSING, or present with no document body (`!entry || !entry.document`). A saved document
  holding a valid but EMPTY layout is a user's choice and is never re-seeded. Not a first run either,
  and none of them seeds anything:
  - a document that does not parse;
  - a document whose layout fails to restore;
  - a workspace LOAD that fails (a timeout, say): the user's first change then saves a document, so
    that user never gets the first run. Not seeding there is deliberate: a failed load is no evidence
    that there IS no document, and a seeded layout would hide the failure behind a normal-looking one.
    (The first change's save overwrites the server's document whether or not anything was seeded;
    that gap is filed at `app-shell.tsx`, the load-failure branch, and is the recovery-copy work's.)
- **`panels`**: the panels a user's FIRST RUN of the app opens, in order, placed exactly as today's
  defaults are (the first is the anchor, the second right of it, the rest below the panel two before).
  Declaring geometry is not in this release: a split layout, sizes and several windows are a later
  minor (`features/layout-and-windowing.md:151`).
- **`links`**: `{ sinkPanelId: [sourcePanelId, …] }`, ADR-0031's shape, seeded on that first run
  between panels that opened.
- **When it applies** is Fact 1, unchanged: the source of the list moves, from a prop to the model.
  One change: ids that name no panel are DROPPED before the opens (design round 5), because the rest
  are placed relative to the first, and an unknown first id used to open nothing at all.

**Compatibility.** Below 1.24 the key is IGNORED, as it is today (Fact 5), by both the validator and
the client. An unchanged older document that carries it still publishes and boots, and gets no first
run from it. From 1.24 it is read and validated.

**Publish refuses** (1.24+):
1. `defaultWorkspace` that is not an object, or with a key other than `panels` and `links`.
2. `panels` that is not an array of strings; an id that is not a declared panel; a duplicate; more
   than 16 entries.
3. `links` that is not an object of arrays of strings, or with any of:
   - a sink or source that is not in `panels`;
   - a panel linked to itself;
   - a duplicate source;
   - a pair that could carry nothing: the source's declared `linking.emits` types and the sink's
     declared `linking.consumes` types do not intersect. This is the verdict `inertReasonFor` gives the
     link picker, applied to the declared linking (Fact 6). A default that would sit there doing
     nothing is a publish error, not a silent dead edge.

**Roles.** `MetadataFilter` prunes `defaultWorkspace` for the session (Fact 2):
- it drops each `panels` entry whose panel was pruned;
- it drops each `links` entry whose sink was pruned;
- it drops each pruned source.

The client would skip them anyway (Fact 1). Pruning keeps the delivered document consistent and keeps
a forbidden panel's id out of the session. The app-gated skeleton has no `defaultWorkspace`.

**The client stays lenient** (ADR-0015). The interpreter (gate `v124`) reads `panels` as the strings
it finds, and `links` as the string arrays it finds; anything else is dropped. Ids that name no panel
are dropped before the opens (above).

### D2. `chrome.eventLog`: the application turns the event log on

```json
"chrome": { "eventLog": { "requiredRoles": ["support"] } }
```

- **Presence enables it.** `"eventLog": {}` enables it for every session. The object's only key is
  `requiredRoles` (optional; empty or absent means everyone). It is checked by the SAME
  `requireRoles` rule a panel's is (`MetadataValidator.requireRoles`), not a stricter copy: one rule
  in one place.
- **No shadowing.** Publish refuses `chrome.eventLog` when the app also declares a panel with the log's
  id, `chrome.event-log`: `withEventLog` would keep the app's panel and the requested log would silently
  never appear (Fact 3). The rule is on the NEW key only, so 1.24 is purely additive (ADR-0015): a
  document with such a panel and no `chrome.eventLog` publishes and behaves exactly as before. A
  vector holds the refusal and both neighbours.
- **Roles.** `MetadataFilter` removes `chrome.eventLog` for a session whose roles do not intersect a
  non-empty `requiredRoles`. A support role can have the log and traders not.
- **Publish refuses** a non-object, an unknown key, or a `requiredRoles` the panel rule refuses
  (1.24+). Below 1.24 the key is IGNORED, like any unknown `chrome` key today (Fact 5).
- **The client** adds the panel exactly as `withEventLog` does today when `model.eventLog` is
  set (Fact 3), on boot and on every refresh. A refresh that turns it off removes the panel from the
  model, so an open log is badged for reload like any removed panel.

**Why this answers ADR-0032 §5's concern.** The gate protected an application author from a builtin
panel they did not ask for, with no docs, no role gating and no publish validation (Fact 4):
- with this design the author asks for it, by name, in their own document;
- it has role gating (`requiredRoles`, pruned per session);
- it has publish validation (D2's refusals);
- it has docs (doc 07 and ADR-0032).

The default is unchanged: an application that says nothing gets no event log.

### D3. The props are removed, so there is one switch

`AppShellProps.defaultPanels`, `defaultLinks` and `builtinEventLog` are REMOVED, not kept beside the
metadata.
- Two spellings of one default is how they drift, as the stale `builtinEventLog` doc (Fact 3's code)
  already shows.
- `@soliscode/app-shell` IS published: `release.sh` packs every `client/packages/*` and
  `client/packs/*` (`tools/release/release.sh:247`), so far to the local registries only (ADR-0047). So
  removing the props is a breaking change of a 0.x package.
  - Its known consumers, the `market` and `simulator` projects, reference neither `@soliscode/app-shell`
    nor these props (`grep -rln "defaultPanels\|defaultLinks\|builtinEventLog\|@soliscode/app-shell"
    ~/aidev/market ~/aidev/simulator --include='*.ts' --include='*.tsx' --include='package.json'`
    finds nothing).
  - The next release's notes record the removal, and what replaces it.

The demo client's three maps are deleted. The dev-harness shell drops its `builtinEventLog` prop.

The bundled documents carry what the maps did:
- `demo.json` moves to 1.24, with D1's four panels and two links, and `chrome.eventLog: {}`.
- `demo-system.json` moves to 1.24, with its five panels and `chrome.eventLog: {}`.
- `dev-harness.json` moves to 1.24, with `chrome.eventLog: {}` and no `defaultWorkspace` (its
  fixtures reset the workspace around every test and expect an empty first run).

Moving `demo.json` from 1.9 and `demo-system.json` from 1.20 applies every later minor's rules to
them. `BundledDocumentsTest` and `BundledMetadataValidityTest` validate both at 1.24, and anything
they refuse is fixed in the document.

### D4. Tests

- **Shared vectors** in `metadata/vectors/default-workspace/cases.json`: each refusal in D1 and D2
  with its accepting neighbour. Java validates; the TS interpreter pins what the client keeps (the
  lenient reads, including a well-formed `chrome.eventLog: {}` below 1.24, which stays off).
  - Each case also lists its `inertLinks`: the first-run links that carry nothing. The Java runner
    asserts publish refuses exactly those, and the TS runner computes the same set with the link
    picker's own `panelEmitTypes`/`panelConsumeTypes` and `inertReasonFor`. The two agree on every
    vector case.
    - Round 5 found them disagreeing on a split node's stray `view`, which the validator and the client
      never read.
    - Round 6 found a second divergence: a link rule whose `fields` value is not a string (`1`,
      `true`) passes publish (`LinkRules` reads it with Jackson's coercing `asText`), but the client
      drops the rule.
    - `FirstRun` therefore counts only the rules the client KEEPS: a textual `type` outside `chrome.`,
      and `fields` with at least one non-empty string value. That is a rule on the new key, so 1.24
      stays additive; tightening `LinkRules` itself would refuse existing documents. A vector for each
      shape.
    - This is agreement on the cases written, not a proof that they cannot drift.
- **The app schema** describes `defaultWorkspace` and `chrome.eventLog`, and its corpus test (every
  key in every valid vector and bundled document is described) covers them.
- **`MetadataFilterTest`**:
  - a forbidden panel dropped from `panels` and from `links`, as a sink and as a source;
  - `chrome.eventLog` removed for a session without its role, and kept for one with it;
  - the app-gated skeleton.
- **app-shell unit tests**, which today drive the props, are ported to metadata:
  - a first run opens `defaultWorkspace.panels` and seeds its links (the ORDER of placement is today's
    code, not newly asserted);
  - a metadata refresh landing during boot, before the workspace load answers, that adds a first-run
    panel: every first-run panel still opens (`openWith` resolves from the newest model; the
    mutation "resolve from the boot model" turns it red);
  - a saved workspace (even empty) wins;
  - a first-run id that names no panel is skipped and the rest still open (design round 5 found that
    an unknown FIRST id opened nothing, since the rest are placed relative to it; it is now dropped
    before the opens);
  - a saved document that does NOT parse opens nothing and seeds nothing (today's
    `app-shell.tsx:5234-5237`, pinned now): the mutation "seed after a parse failure" turns it red.
    Seeding there would hide the failure behind a normal-looking layout. (It would not protect the
    document either way: today the user's first change overwrites an unreadable document whether or
    not anything was seeded. That is the gap the future recovery-copy work closes.);
  - a saved document whose layout fails to RESTORE seeds nothing either;
  - below 1.24, a document carrying `defaultWorkspace` or `chrome.eventLog` publishes and the client
    ignores both (a vector each);
  - `chrome.eventLog` adds the catalog entry, and its absence does not;
  - a refresh turning it OFF removes the panel, and a refresh turning it ON adds it. The mutation
    "inject at boot only" turns the second red;
  - an app panel `chrome.event-log` at 1.23 still wins (today's behaviour, kept below 1.24).
- **e2e**:
  - the demo's `market.spec.ts` (four default panels and their links) and the e2e-system specs (five
    default panels) pass unchanged, now driven by metadata: that is the proof;
  - the dev-harness `event-log.spec.ts` passes with the log enabled by `dev-harness.json`.
- **Mutations:**
  - the interpreter ignoring `defaultWorkspace` turns the demo e2e red;
  - the filter not pruning turns `MetadataFilterTest` red;
  - each publish rule turns its vector red.

### D5. The 1.24 scope, against what the other specs promised

Three specs described a richer `defaultWorkspace` than anything built. This ADR builds today's
behaviour from metadata, and those specs are brought to this scope, with the rest left as stated
future work:
- **`features/workspaces.md` T6** said the default "becomes the user's first autosaved workspace" and
  that "Reset to default" exists. In 1.24 the seed runs with autosave suppressed (Fact 1), so it is
  meant to be saved on the user's first change (intent; not pinned by a test). "Reset to default" is unbuilt and stays future work.
- **`features/layout-and-windowing.md`** said it provides "the initial multi-window layout". In 1.24
  it is one window, in the fixed placement (D1); geometry and windows are future work.
- **`components/frontend/app-shell.md`** and **`layout-manager.md`** ("Corrupt/incompatible
  `dockLayout`") said a restore failure falls back to `defaultWorkspace`. Today neither failure seeds
  anything:
  - a document that does not PARSE opens nothing (`app-shell.tsx`, the `parseWorkspace` early
    return);
  - a document that parses but whose layout fails to RESTORE is rolled back by the controller
    (`layout-controller.ts`, `restore`; its rollback is best-effort, and swallows a rollback failure).
    Either way the default path is never reached, because defaults run only when there is no document.

  Both stay so in 1.24, and both are tested. The fallback is future work: it needs the "keep the
  broken one under a recovery name" half designed with it. Today the user's first change overwrites
  the unrecovered document either way.
- **`features/panel-linking.md`** prescribed the `builtinEventLog` and `defaultLinks` props, and said
  links are "not the Application Definition". It now names `chrome.eventLog` and
  `defaultWorkspace.links`, the one place an application declares links, and only for a first run.

Each of these specs is edited in this change to say so.

## Alternatives considered

- **Keep the props as overrides beside the metadata.** Rejected (D3): two sources of one default, and
  the prop would let app code contradict the document.
- **`chrome.eventLog: true` (a boolean).** Rejected: role gating was one of ADR-0032's three missing
  safeguards, and a boolean cannot carry it. The object leaves room for it now.
- **The event log as an ordinary panel the app declares (`view.type: "sc-event-log"`).** Rejected:
  `mountsEventLog` deliberately refuses that (Fact 3). A framework surface reached by writing a view
  type string is the injection ADR-0032 guards against, and the log's id and placement are the
  framework's.
- **Declaring layout geometry now.** Deferred (D1): today's defaults have none, the market app needs
  none, and a split or multi-window first-run layout needs its own design.
- **Not validating link usefulness at publish.** Rejected: a default edge that can carry nothing
  looks linked in the header and does nothing. That is a misleading first impression the author would
  only find by watching.

## Consequences

- A served application needs no client code for its first run or for the event log, so the market
  app (#300) can be a document file alone.
- The demo client becomes a stock shell entry: no app-id maps remain in it.
- `metadataVersion` 1.24 is new (doc 07, `KNOWN_METADATA_VERSIONS`, the interpreter's `v124`, the app
  schema).
- `features/workspaces.md` T6's "Reset to default" is still unbuilt. When it is built, it uses
  `defaultWorkspace`.
