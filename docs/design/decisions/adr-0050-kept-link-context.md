# ADR-0050 — a followed panel can keep its context when its links are cut

**Status**: Accepted (#314), 2026-10-30. Design gate: the stand-in reviewer at Opus max (four rounds
to ALL CLEAR, then a check of Codex's fixes), then Codex (two rounds; round 2's one Minor, a wording
contradiction about an explicit `clear`, was resolved without a further round).
**Issue**: #314 ("When the user unlinks the depth ladder, it should continue to display the last
selected instrument.")

**Amends**
- [ADR-0016](adr-0016-panel-linking-fdc3-channels.md): a consume overlay is "cleared on unlink" and
  never persisted. That is now the default, not the only behaviour. A `resubscribe` rule may declare
  that its overlay is **kept**, and the context values it was built from are persisted as framework
  state.
- [ADR-0031](adr-0031-direct-panel-links.md) and [features/panel-linking.md](../features/panel-linking.md)
  T12/T16: "with none left it clears and the panel's own state is restored". This also becomes the
  default (`clear`), not the only behaviour.

## Context

A panel that follows another re-scopes its own subscription to what the source selected. The ladder
follows the watchlist with a `resubscribe` rule on `fdc3.instrument`. When the user cuts the ladder's
last link, the shell drops that source's context and recomputes the overlay from the sources that
remain. With none left the overlay is `null`, so the ladder re-subscribes unscoped, and the
instrument the user was watching is gone. For a ladder, a book, a depth chart or candles, "unscoped"
is not the panel's own state in any useful sense: it is every instrument at once.

The user wants the panel to keep showing the last instrument. Asked how far that should go, they
chose (2026-10-30):

1. **An option in the metadata**, declared on each consume rule: keep or clear.
2. **Persisted**: the kept context survives a reload or a reopened workspace while the panel stays
   unlinked.

### Facts the design rests on

The commands that prove them are posted to #314 ("Facts: the commands"); the corrections from design
round 1 are posted there too.

- **F1. Where the overlay clears.** `wireViewLinking` keeps the last context per `(type, source)` for
  each view and recomputes the overlay from them. `onSourcesChanged` drops the departed sources and
  recomputes, so with none left the overlay is `null` (`link-coordinator.ts:276-350`). `recompute`
  has exactly two callers, `onContext` (`:337`) and `onSourcesChanged` (`:349`). Neither the
  coordinator nor the overlay compares a new value with the old one, so an identical overlay is
  pushed again.
- **F2. The overlay is per view.** There is one coordinator per panel (`app-shell.tsx:831`), and it
  fans contexts out to one `wireViewLinking` per view, each with its own `PanelLinkOverlay`. The
  overlay holds the last value and replays it to a reader that registers late
  (`panel-link-overlay.ts:22-45`). A consume rule belongs to a view, so a kept context is per view.
- **F3. Readers of the overlay, and what a repeated value costs.**
  - The table view ANDs the overlay onto the user filter (`table-view.ts:860`).
  - The chart view (`chart-view.tsx:348-372`, not a gauge) and the pack view (`pack-view.ts:383-388`)
    re-scope the subscription with `updateFilter`. A single-series chart, and a series pack without
    `seriesKey`, also **re-point** their store on every apply.
  - For an unchanged filter, the server's `WindowDiffer` emits nothing (`ViewInstance.java:290-299`),
    so a re-pointed store is never refilled. The panel blanks.
  - A record view uses the `parameter` reaction and has no overlay reader. A view that declares
    params may not use `filter` or `resubscribe` (`ViewParams.java:54,450-458`).
- **F4. Mount order: views mount after the links are seeded.**
  - `restoreFragment` (`app-shell.tsx:4757-4838`) calls `controller.restore`, then `panelLinks.seed`
    (`:4805-4807`).
  - The panel's content, and so its coordinator and `wireViewLinking`, is created later, in
    `MountedPanel`'s `useEffect` (`layout/src/mounted-panel.tsx:92-111`). dockview adds panel content
    with a state update (`setPortals`), with no `flushSync` anywhere.
  - So `seed`'s notification never reaches the seeded panel's coordinator, and `seed` returns early
    for a panel with no sources (`panel-links.ts:263-265`).
  - `openFromCapture` also seeds before `openWith` (`:3629-3643`).
  - The source's retained context is replayed asynchronously after `join`
    (`connection/src/link-bus.ts:113-125`). A targeted replay that lands before the coordinator has
    registered is dropped (`connection/src/client.ts:686-690`).
  - So nothing applies a stored value unless the view applies it itself when it is wired. The design
    stand-in's probe printed `fromJSON → seed → mount(useEffect)`.
- **F5. Framework-owned panel state.**
  - Each window's `panelFramework` map (`{ instanceId?, linkSources?, settings? }`,
    `workspace-document.ts:32-77`) is written only by the window that owns the panel
    (`panel-links.ts:14-17`).
  - It is copied verbatim for live panels (`buildOwnWindow`, `app-shell.tsx:2448-2450`) and
    published to the saver.
  - On load it is parsed field by field (`asPanelFramework`, `workspace-document.ts:211-253`, which
    keeps an entry if any field survives, `:244-248`), with no bounds. The restore loop names each
    field (`app-shell.tsx:4766-4785`).
  - A closed panel's entry is deleted by `reconcile` (`panel-links.ts:286`).
- **F6. Window moves carry named fields.** `MoveCapture` carries `panelId`, `viewState`,
  `linkSources`, `instanceId` and `panelSettings` (`window-move.ts:10-36`).
  - `parseMovePayload` is all-or-nothing (`:89-114`): a bad field fails the move, and the source
    re-mints the panel's identity after its timeout.
  - Captures are built at `app-shell.tsx:3674-3685` and `:3817-3828`, and applied by
    `openFromCapture` before `openWith`.
- **F7. The precedent.** ADR-0033's `parameter` reaction outlives the link. It persists in
  `viewState`, the view hydrates its value at mount by reading only the **declared** params
  (`record-view.ts:85-101,147`), and a replay writes over it.
- **F8. Closed windows.** The saver merges retained documents for windows that are saved but not
  live, and a cut replayed over them strips `linkSources` with no context in hand
  (`app-shell.tsx:2548-2599`). A closed window's panel can only keep a context the document already
  holds.
- **F9. The server stores the workspace document opaquely**, capped at 128 KiB of UTF-8
  (`WorkspaceRepository.MAX_DOCUMENT_BYTES`, `utf8Length`), with no schema. An over-cap save is
  refused with no notice to the user (`SwpEndpoint.onWsPut`, deciding in `WsResources.put`). Any bound on what the client stores is
  the client's.
- **F10. `setPath` follows `__proto__`** (`link-coordinator.ts:447-471`). Rebuilding a context from
  stored keys would let a tampered document write to `Object.prototype`; the round-1 probe confirmed
  this.
- **F11. Versions.** Publish knows 1.0–1.24 (`MetadataValidator.KNOWN_METADATA_VERSIONS`).
  - A new key is additive when a document below its version ignores it (1.24's precedent,
    `FirstRun.check`).
  - `LinkRules.check` takes no version today (`LinkRules.java:35-38`).
  - The client's gates are `SchemaGates` (`interpreter.ts:1937`), in scope at the only
    `interpretLinking` call (`:3624`).
- **F12. A linking change in a metadata update is breaking** (`model-diff.ts:160,190-192`). The panel
  gets the reload badge and keeps its old rules until it is reloaded.

## Decision

### D1. The rule: `onUnlink` on a `resubscribe` consume rule (metadata 1.25)

```jsonc
{ "type": "fdc3.instrument", "reaction": "resubscribe", "fields": { "symbol": "id.ticker" },
  "onUnlink": "keep" }
```

- `onUnlink` is `"keep"` or `"clear"`. It is optional, and its absence means `clear`, which is
  today's behaviour.
- The key is valid on any **`resubscribe`** rule, and `"clear"` is accepted there on any view type
  (it is the default). **`"keep"` is valid only on a `resubscribe` rule of a `chart` or pack view**:
  - Those views have no user filter for a kept scope to hide rows from: a pack sends the link
    clauses as its whole filter (`pack-view.ts:383-388`), and a chart's `liveFilter` is the link
    filter alone. The scope is what they show, and most say so (the ladder captions its symbol,
    `depth-ladder.ts:135`; the depth chart labels its book, `depth-chart.ts:147`).
  - A **table** view ANDs any overlay, `filter` or `resubscribe` alike (`link-coordinator.ts:260-261`,
    `table-view.ts:860-863`), silently into its own filter. A kept one would be invisible once the
    link indicator goes, with nothing to clear it (see *Alternatives*). So `keep` is refused on a
    table view whatever its reaction, and on a `filter` rule.
  - `parameter` already outlives the link (F7).
  - `highlight` has nothing standing to keep.
- **Publish refuses** (1.25+):
  - a value other than those two strings;
  - `onUnlink` (either value) on a `filter`, `highlight` or `parameter` rule, or on an `emits` rule;
  - `"keep"` on a rule of a view that is not a `chart` or pack view (a `table`, a `record`, a form);
  - the count and path limits of D3, which the metadata alone decides:
    - at most **8** distinct context paths read by a view's `keep` rules of one type;
    - each such path at most **128** UTF-8 bytes;
    - at most **4** types with `keep` rules per view;
    - at most **16** views with `keep` rules per panel.
- **Below 1.25 the key is ignored** by both the validator and the client, as 1.24's keys were. The
  publish rules are their own class, `UnlinkRules.check(root, version, err)`, called once per document
  (`MetadataValidator` is at its file-length cap).
- **The client is lenient** (ADR-0015): it honours `keep` only on a `resubscribe` rule of a chart or
  pack view in a 1.25+ document, and reads anything else as `clear`. That is the same acceptance as
  publish, pinned by one fixture (D7). The four limit checks are publish-only, a narrower contract
  on the server side
  (CLAUDE.md allows it): the client honours `keep` in a document publish would refuse for a limit, and
  its writer's bounds (D3) then decide what persists.

### D2. What `keep` does

This is per view, as the overlay already is (F2).

- **While the panel follows a source**, nothing changes. The overlay is computed from the live
  sources, the newest context per type winning (ADR-0031), and cutting one of several sources falls
  back to the others.
- **The kept values** of a type are the string values, at the context paths the view's `keep` rules
  for that type read, of the context the overlay **last showed**. They are updated whenever the
  winner of that type changes, and belong to the view, not to a source.
- **When no live source of that type is left**, a `keep` rule builds its clauses from the kept
  values; a `clear` rule contributes nothing, as today. So with every link cut, a `keep` panel goes
  on showing what it showed.
- **A context from any source replaces the kept values**, including a re-link's replay, exactly as
  ADR-0033's replay writes over a hydrated param.
- **Two rules on one type**, one `keep` and one `clear`: each rule decides for itself.
- **An overlay is applied only when it changes** (fixes F1/F3 for every rule, not only `keep`).
  `recompute` compares the clause list it would apply, in a canonical form, with the last one it
  applied, and does nothing when they are equal. Cutting a `keep` panel's last source therefore
  sends nothing: the kept clauses equal the live ones. Without this, the cut re-pushes the same
  filter, and a single-series chart or pack re-points and blanks (F3). This also stops today's
  identical re-push when a non-winning source is cut.
  - The baseline belongs to each `wireViewLinking` instance and starts as a "nothing applied" marker
    distinct from `null`, so the first `null` is still applied.
  - **Accepted change:** after a reject storm, a table resends `{clauses: []}` and drops the link
    clause from the server filter while keeping it locally (`table-view.ts:881-886`). Today an
    incidental equal re-push can restore it; after D2 only a changed context does. This is rare, and
    a table cannot be kept (D1).

### D3. Persistence: `linkKept` in the panel's framework state

The kept values are **framework-owned panel state** (F5), not `viewState`: they describe a link,
which the view does not own and may reset.

```jsonc
"panelFramework": {
  "panel.depth-ladder": {
    "instanceId": "…", "linkSources": ["…"],
    "linkKept": { "view0": [ { "type": "fdc3.instrument", "values": { "id.ticker": "SIM00007" } } ] }
  }
}
```

- **Keyed by view id**, which is the view's declared `id` or its default (`view0`, …). A change of
  default id is a metadata change (D6).
- **What is stored**: the kept values of D2, never a whole context, which is arbitrary JSON from
  another panel. A path whose value is not a string is not stored; the overlay skips it as well
  (`contextToFilter`).
- **What this stores, and for how long.** These are data values the user selected, such as an
  instrument's ticker. View state already holds values of this kind: a table's filter values, search
  text and expanded keys, and ADR-0033/0035 params. This is the first in **framework** state.
  - They are stored owner-only with the workspace (F9's repository).
  - They are held until a followed source replaces them, and indefinitely while the panel stays
    unlinked.
  - They are deleted when the panel closes (`reconcile`) or its saved window is dismissed. Closing a
    window keeps them, and deleting the workspace is API-only today.
  - They travel with any copy of the workspace; a future duplicate or share-by-copy decides whether
    to strip them.
  - Context values may be an application's business identifiers. Declaring `keep` only on a rule
    whose paths carry nothing secret is the **application author's** responsibility, stated in doc 07.
  - `features/workspaces.md` is amended to stop promising "no data values".
- **When it is written.** On every change of a view's kept values, whether the panel is linked or
  not. Writing only at the cut would lose them for a panel in a closed window (F8).
  - Each write updates the owning window's `panelFramework` and schedules the existing debounced save
    (800 ms).
  - A value equal to the **stored** one is not written, so a reload that replays the same
    instrument saves nothing.
  - The precedent is a record view's param, which already saves on every selection
    (`record-view.ts:517`).
  - Each landed save is a full-document `WS_PUT` and a `workspace.save` audit row, at the user's
    selection rate, debounced.
- **Bounds**, in UTF-8 bytes, applied identically by the reader (`asPanelFramework`, and the move
  parser) and the writer:
  - at most **16** views;
  - at most **4** types per view, with no type repeated;
  - at most **8** values per type;
  - each path and value a non-empty string of at most **128** bytes;
  - the panel's whole `linkKept`, serialized, at most **4 KiB**.

  A **reader** drops a panel's `linkKept` that breaks any bound, and keeps the entry's other fields
  (the second guard at `workspace-document.ts:244-248` counts it like any other field). Nothing is
  truncated, because a half-kept context scopes to something the user never saw.

  A **writer** whose new value would break a bound **deletes** that view's stored entry rather than
  leave an older one in place. The kept values still apply in memory; a reload then shows the
  panel's own view, not an instrument older than the last one shown.

  The realistic case is one type with one value: 72 bytes, 83 with the `"linkKept":` key. Publish
  enforces every count and path bound (D1), so a publish-valid view's kept values persist unless a
  **value** breaks its own bound (empty, or over 128 bytes), or the panel's whole `linkKept` exceeds
  4 KiB. The cap is reached by long values, or by a panel whose metadata declares many keep paths,
  types and views: one view at D1's per-view limits with 128-byte paths is already about 4.4 KiB.
  Either way the kept values apply in memory and are not persisted. That is accepted: no realistic
  app comes near it (the market panels read one path each). Without the 4 KiB cap the per-field
  bounds would allow 16 × 4 × 8 × 256 = 128 KiB in one panel, so the cap is load-bearing.
  At the cap, 32 panels fill the server's limit; at the realistic size, about 1,800 kept views
  would (F9). A document that does reach it hits F9's existing silent refusal, which this
  change neither causes nor fixes.
- **Pruning.** The entry goes with the panel's framework entry when the panel closes (`reconcile`,
  F5). The port is **per panel** (D4) and knows every view the panel declares. On read, views, types
  and paths that the current `keep` rules do not declare are ignored. On every write, the panel's
  `linkKept` is first rebuilt from the declared views, types and paths only, and then the bounds are
  applied. So an entry for a view the panel no longer has, which never mounts and is never read,
  cannot hold space a live view needs. So a metadata change from `keep` to
  `clear` stops being applied at the panel's next mount (F12). The stale entry is ignored on read,
  and stays stored until the panel's next write or its close.
- **Restore** names `linkKept` in the restore loop (F5). A missing field means nothing is kept.

### D4. Applying it: the view applies its stored values when it is wired

`wireViewLinking` gains an optional `kept` port, `{ stored, write(next) }`, and applies the stored
values itself (F4: nothing else will). The shell builds the port per view when it builds the view's
internal `PanelHost` (`keptPortFor` in `app-shell.tsx`, through `createPanelHost`), so no published
surface changes. Its writer prunes against the panel's declarations in the CURRENT model
(`modelRef.current`), which is what makes it per panel in effect: every write rebuilds the whole
panel's `linkKept` (D3). The logic is `createKeptPort` in `link-kept.ts`, unit-tested there.

- **Reading `stored`.** For each `keep` rule of the view, and each `(column ← path)` in its fields,
  the stored value is read with `Object.hasOwn(values, path)` from the entry of the rule's type.
  Clauses are built directly from those values. **No context is rebuilt and `setPath` is never
  called** with a stored key (F10). Stored keys that no rule declares are never touched, which is
  F7's construction.
- **At wire time**, if any `keep` rule has stored values, `recompute` runs once. The overlay holds
  the result and replays it to the view when the view registers its reader (F2). The view's first
  subscribe is still unscoped; the kept scope follows as a `SUBSCRIBE_UPDATE`. A source's replay
  arriving later replaces it (D2), or is a no-op when equal. The design stand-in checked both reader
  timings: a chart or pack registers during its mount, and its first flush clears before it applies
  data, so nothing blanks.
- **`write`** is called with the view's new kept values whenever they change (D2). It is not called
  for a value equal to the stored one.

The two mount sites that can carry a `keep` rule are the chart and the pack view (D1). The port
reads and writes `panelFramework[panelId].linkKept` under D3's bounds and calls `scheduleSave`. Only
the owning window wires a view, so only it writes: F5's
ownership rule holds.

The port **updates an existing framework entry and never creates one**. `reconcile` deletes a closed
panel's entry before React disposes its coordinator (`panel-links.ts:285-287`), and a targeted replay
can still arrive in that gap (`client.ts:686-690`). A write that created the entry would hand a
reopened panel the closed one's state (`panel-instance.ts:70`), breaking "reopening a closed panel is
a NEW panel" (`panel-links.ts:283-284`).

### D5. Window moves

`MoveCapture` gains `linkKept`, carried by the two capture builders. `openFromCapture` writes it into
the target window's `panelFramework` before `openWith`, so D4 finds it at mount. A re-minted identity
keeps it, since it belongs to the panel, not to its identity.

`parseMovePayload` checks it with D3's bounds, and **a bad `linkKept` is dropped while the move goes
ahead**. It is never a reason to refuse the move, unlike the other fields (F6): failing it would cost
the panel its identity and its followers over a convenience.

### D6. Version skew and metadata changes

These are recorded as accepted:

- **An older client** does not know `linkKept`. As a move target it drops the field, and as the saver
  it rebuilds retained fragments from the fields it names, which drops it too
  (`workspace-document.ts:233-250`). The panel then shows its own view after a reload. Nothing is
  corrupted, and the next write from a current client stores it again.
- **A metadata update** that changes a view's linking reaches the panel at its next mount (F12), and
  D3's pruning applies then. Renaming a view's id loses its kept values, since the stored key no
  longer matches, and the next write prunes the old key. Changing which view is `view0` hands the
  entry to the view that now has that id, which applies it only if it declares `keep` rules of the
  same type and paths. That is the same caveat `viewState` has (`interpreter.ts:3296-3302`).

### D7. One fixture for both languages

`metadata/vectors/link-unlink/cases.json` holds documents, and for each consume rule the expected
publish errors (Java) and the effective `onUnlink` the client reads (TS). It covers:

- `keep` and `clear` on `resubscribe`;
- `keep`, and also `clear`, on `filter`, `highlight` and `parameter`: refused, and read as `clear`;
- `onUnlink` on an `emits` rule: refused;
- an unknown value, and a non-string value: refused, and read as `clear`;
- `keep` on a table view's `resubscribe` rule: refused, and read as `clear`;
- `clear` on a table view's `resubscribe` rule: accepted, and read as `clear`;
- `keep` on chart and pack views: accepted;
- the D1 limits at the edge, accepted, and one over each, refused:
  - 8 and 9 distinct keep paths of one type (counted across two rules of that type);
  - a path of 128 and 129 bytes;
  - 4 and 5 keep types per view;
  - 16 and 17 keep views per panel;
- the key in a 1.24 document: ignored by both.

`@soliscode/app-schema` describes `onUnlink` (`describe.ts`). Its corpus test runs the fixture's
valid documents.

The runtime behaviour (D2–D5) is client-only, and tested where it lives:

- `link-coordinator.test.ts`:
  - wire with stored values and no source: the kept clauses reach the overlay;
  - cut the last source of a `keep` rule: no `applyFilter`;
  - a hostile stored key `__proto__.x` leaves `Object.prototype` untouched;
  - multi-source fallback, then the kept values;
  - one `keep` and one `clear` rule on the same type: the cut withdraws the `clear` rule's clauses,
    keeps the `keep` rule's, and persists only the `keep` rule's paths;
  - a write after the panel's framework entry is gone creates nothing.
- `chart-view.test.ts`, with real wiring: cut the last source of a `keep` single-series chart, and
  see no re-point and no `SUBSCRIBE_UPDATE`.
- `workspace-document.test.ts` and `window-move.test.ts`: every bound, and the move that drops a bad
  `linkKept` and goes ahead.
- The market e2e (D8), end to end.

Each test names the mutation that fails it.

### D8. The market example

`examples/market/metadata/market.json` moves to 1.25. Its instrument followers, all pack views,
declare `keep`: the candles, the order book, the depth chart, the ladder and time & sales. The
blotter's `highlight` is unchanged.

The market e2e gains a test:
1. select an instrument;
2. unlink the ladder;
3. select another instrument in the watchlist;
4. see the ladder keep the first instrument;
5. reload and see it still kept.

## Consequences

- An application chooses, per `resubscribe` rule, whether cutting the panel's links means "stop
  following and keep what you show" or "stop following and go back to your own view". Existing
  documents are unchanged.
- The workspace document grows by one small field per kept view, rewritten on selection changes
  through the existing debounced save.
- **A kept panel goes back to its unscoped view only by being closed and reopened**, since
  `reconcile` drops its entry. Re-linking replaces the kept context but keeps keeping. A "Show all"
  chrome action is a follow-up if users need it.
- Overlays are applied only when they change (D2), for every rule. That removes a re-push, and the
  re-point it causes, that exists today.
- The overlay is no longer always cleared on unlink. ADR-0016's line and the specs that repeat it are
  amended to "unless a `resubscribe` rule keeps it":
  - `features/panel-linking.md`;
  - `components/frontend/panel-linking.md`;
  - `components/frontend/data-layer.md`;
  - `system/05-frontend-architecture.md`;
  - `modules/client-packages.md`;
  - `features/workspaces.md`;
  - `components/frontend/layout-manager.md`;
  - `modules/examples-tools-deploy.md` (the market document, 1.25);
  - doc 07.

## Alternatives considered

- **Keep for every `resubscribe` rule, with no option.** The user chose an option in the metadata.
- **`keep` on `filter`, or on a table view.** A table ANDs the kept clause into its own filter with no
  visible cue and no control to clear it, across reloads. It could be revisited with a "kept filter"
  cue in the table's toolbar.
- **Persist in `viewState`, as ADR-0033's params do.** A view may reset or reject its `viewState`,
  and the overlay is not the view's own state (ADR-0031).
- **Persist the overlay clauses.** Clauses name columns, which a metadata change can rename. Values
  keyed by the context paths the rule reads are rebuilt into clauses by the current rule.
- **Rebuild a context from the stored values and reuse `contextToFilter`.** That passes stored keys
  to `setPath`, which follows `__proto__` (F10).
- **Write only at the cut.** This loses the context for a panel in a closed window (F8).
- **Let `seed` apply it.** `seed` runs before the view is wired (F4).
