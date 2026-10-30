# ADR-0050 — a link can keep its context when it is cut

**Status**: Proposed (#314), 2026-10-30.
**Issue**: #314 ("When the user unlinks the depth ladder, it should continue to display the last
selected instrument.")

**Amends**
- [ADR-0016](adr-0016-panel-linking-fdc3-channels.md) "consume applies a **non-persistent overlay** …
  cleared on unlink": a consume rule may now declare that its overlay is **kept**, and a kept overlay
  is persisted.
- [ADR-0031](adr-0031-direct-panel-links.md) and [features/panel-linking.md](../features/panel-linking.md)
  T12/T16 ("with none left it clears and the panel's own state is restored"): that remains the
  default (`clear`), not the only behaviour.

## Context

A panel that follows another re-scopes its own subscription to what the source selected. The ladder
follows the watchlist with a `resubscribe` rule on `fdc3.instrument`. When the user cuts the ladder's
last link, the shell drops that source's context and recomputes the overlay from the sources that
remain. With none left the overlay is `null`, the ladder re-subscribes unscoped, and the instrument
the user was watching is gone. For a ladder, a book, a depth chart or candles, "unscoped" is not the
panel's own state in any useful sense: it is every instrument at once.

The user wants the panel to keep showing the last instrument. Asked how far that should go, they
chose (2026-10-30):

1. **Per link, in metadata.** An application declares it on each consume rule, `keep` or `clear`.
2. **Persisted.** The kept context survives a reload or a reopened workspace while the panel stays
   unlinked.

### Facts the design rests on

The commands that prove them are posted to #314 ("Facts: the commands").

- **F1. Where the overlay clears.** `wireViewLinking` keeps the last context per `(type, source)` for
  each view and recomputes the overlay from them. `onSourcesChanged` drops the departed sources and
  recomputes, so with none left the overlay is `null` (`link-coordinator.ts:276-350`).
- **F2. The overlay is per view.** One coordinator per panel (`app-shell.tsx:831`) fans contexts out
  to one `wireViewLinking` per view, each with its own `PanelLinkOverlay`. A host is made per
  `${panelId}/${viewId}` (`app-shell.tsx:1048,1133,1149,1191`; `panel-host.ts:115`). A consume rule
  belongs to a view, so a kept context is per view.
- **F3. Readers of the overlay.** The table view ANDs it onto the user filter
  (`table-view.ts:860`). The chart view (`chart-view.tsx:348`, not a gauge) and the pack view
  (`pack-view.ts:383`) re-scope the subscription with `updateFilter`. Record views and scoped tables
  use the `parameter` reaction instead (ADR-0033), which already outlives the link (F7).
- **F4. Restore pushes an empty overlay.** On restore, the views mount first (`wireViewLinking` runs
  during `controller.restore`, `app-shell.tsx:4787`). Then `panelLinks.seed` runs (`:4805-4807`); its
  `notify` reaches `onSourcesChanged` with no context yet, and the overlay becomes `null`
  (`panel-links.ts:270`). Only then does the bus replay the source's retained context, asynchronously
  (`connection/src/link-bus.ts:113-125`). A kept context must therefore be in the view's link state
  **before** `seed`, or `seed` erases it.
- **F5. Framework-owned panel state.** Each window's `panelFramework` map
  (`{ instanceId?, linkSources?, settings? }`, `workspace-document.ts:32-77`) is written only by the
  window that owns the panel (`panel-links.ts:14-17`). It is copied verbatim for live panels
  (`buildOwnWindow`, `app-shell.tsx:2448-2450`), published to the saver as the window's fragment,
  and parsed field by field on load (`asPanelFramework`, `workspace-document.ts:211-253`). There it
  has no length or count bounds today. The restore loop rebuilds each entry from the fields it
  **names** (`app-shell.tsx:4766-4785`). A closed panel's whole entry is deleted by `reconcile`
  (`panel-links.ts:286`).
- **F6. Window moves carry named fields.** `MoveCapture` carries `panelId`, `viewState`,
  `linkSources`, `instanceId` and `panelSettings`, and nothing else (`window-move.ts:10-36`, with the
  comment at `:31-33`). It is validated as hostile in `parseMovePayload` (`:89-114`), built at
  `app-shell.tsx:3674-3685` and `:3817-3828`, and applied by `openFromCapture` (`:3585-3646`).
- **F7. The precedent.** ADR-0033's `parameter` reaction is source-agnostic and outlives the link. It
  persists in `viewState`, hydrates at mount, and the replay writes over it (ADR-0033 §1;
  `record-view.ts:85-101,147`).
- **F8. Closed windows.** The saver merges retained documents for windows that are saved but not
  live. A cut replayed over them strips `linkSources` with no view of any context
  (`app-shell.tsx:2548-2599`). A closed window's panel can only keep a context the document already
  holds.
- **F9. The server stores the workspace document opaquely**, capped at 128 KiB
  (`WorkspaceRepository.MAX_DOCUMENT_BYTES`), with no schema. Any bound on what the client stores is
  the client's.
- **F10. Versions.** Publish knows 1.0–1.24 (`MetadataValidator.KNOWN_METADATA_VERSIONS`). A new key
  is additive when a document below its version ignores it (1.24's precedent, `FirstRun.check`). The
  client gates by version (`interpreter.ts` `VersionGates`, `v124`).

## Decision

### D1. The rule: `onUnlink` on a consume rule (metadata 1.25)

```jsonc
{ "type": "fdc3.instrument", "reaction": "resubscribe", "fields": { "symbol": "id.ticker" },
  "onUnlink": "keep" }
```

- `onUnlink` is `"keep"` or `"clear"`. It is optional, and its absence means `clear`, which is
  today's behaviour.
- It is valid only on the two **overlay** reactions, `filter` and `resubscribe`. `parameter` already
  keeps (F7). `highlight` has no standing state to keep: it is applied as a context arrives, and
  nothing withdraws it.
- **Publish refuses** (1.25+): a value other than those two strings, and `onUnlink` on a `highlight`
  or `parameter` rule.
- **Below 1.25 the key is ignored** by both the validator and the client, as 1.24's keys were. A
  document that already carries it keeps publishing and keeps its old behaviour.
- **The client is lenient** (ADR-0015): it honours `keep` only on a `filter` or `resubscribe` rule
  in a 1.25+ document, and reads anything else as `clear`. That is the same acceptance as publish,
  pinned by one shared fixture (D6).

### D2. What `keep` does

Per view, as the overlay already is (F2):

- **While linked**, nothing changes: the overlay is computed from the live sources, the newest
  context per type winning (ADR-0031). Cutting one of several sources falls back to the others.
- **The kept context** of a type is the context that type's overlay **last showed**. It is updated
  every time the winner changes. It belongs to the view, not to any source.
- **When no live source of that type is left**, a `keep` rule uses the kept context; a `clear` rule
  contributes nothing, as today. So with every link cut, a `keep` panel goes on showing what it
  showed. Cutting one of several sources still falls back to the others first.
- **A context from any source replaces it**, including a re-link's replay. The replay writes over the
  kept context exactly as ADR-0033's replay writes over a hydrated param.
- **Two rules on one type**, one `keep` and one `clear`: each rule decides for itself. The kept
  context feeds only the `keep` rule's clauses.

The panel has no "forget" control. A user who wants the unscoped view back links the panel to a
source, or the application declares `clear`. A reset is out of scope; it is noted under
*Consequences*.

### D3. Persistence: `linkKept` in the panel's framework state

The kept contexts are **framework-owned panel state** (F5), not `viewState`. They describe a link,
which the view does not own and may reset.

```jsonc
"panelFramework": {
  "panel.depth-ladder": {
    "instanceId": "…", "linkSources": ["…"],
    "linkKept": { "ladder": [ { "type": "fdc3.instrument", "values": { "id.ticker": "SIM00007" } } ] }
  }
}
```

- **What is stored.** For each view, keyed by view id, and for each type a `keep` rule consumes: the
  **string values at the context paths those keep rules read**, never the whole context. A context is
  arbitrary JSON from another panel (F9). The paths are what the clauses are built from, so nothing
  else is needed. A path whose value is not a string is not stored, which is also how the overlay
  treats it (`contextToFilter`).
- **When it is written.** On every change of a kept context, whether the panel is linked or not.
  Writing it only at the cut would lose it for a panel in a **closed** window: the cut reaches the
  retained document as an edge strip with no context in hand (F8). Each write schedules the
  existing debounced save (800 ms). A user's selection is the only thing that changes it, so the
  rate is the user's. An unchanged value is not rewritten.
- **When it is read.** At mount, before `seed` (F4). `wireViewLinking` is given the view's stored
  kept contexts and starts with them, so `seed`'s recompute produces the kept clauses rather than
  `null`. A live source's replay then writes over them (D2). A linked panel therefore also starts on
  its last instrument rather than unscoped. That narrows, and does not remove, the flash before the
  replay: the first subscribe is still unscoped (F4).
- **Bounds** (hostile input, F5 and F9). `asPanelFramework` keeps a `linkKept` entry only when it is
  well formed. Anything malformed is dropped, field by field, as for the other fields:
  - at most **16 views**;
  - at most **4 types** per view;
  - at most **4 values** per type;
  - each key and value a non-empty string of at most **128** characters;
  - and the panel's whole `linkKept`, serialized, at most **4 KiB**.

  Over a bound, the panel's `linkKept` is dropped, not truncated: a half-kept context scopes to
  something the user never saw. The realistic case is one type with one value, about 60 bytes. The
  4 KiB cap is what bounds the document: without it the per-field bounds still allow 16 × 4 × 4 ×
  256 characters, about 64 KiB per panel. A few such panels would reach the server's 128 KiB cap, and
  an over-cap save is refused with no notice to the user (`SwpEndpoint.onWsPut`). The writer (D5)
  applies the same bounds, so an honest document never holds what the reader would drop.
- **Pruning.** It is dropped with the panel's entry when the panel closes (`reconcile`, F5). A view
  id the current metadata does not declare, and a type no `keep` rule of that view consumes, are
  ignored on read and dropped at the next write. A metadata change from `keep` to `clear` therefore
  stops applying the kept context at once.
- **Restore** names the new field in the restore loop (F5). A missing field means nothing is kept.

### D4. Window moves

`MoveCapture` gains `linkKept`, validated in `parseMovePayload` with the same bounds (F6). The two
capture builders copy it. `openFromCapture` writes it into the target window's `panelFramework`
**before** the panel mounts, so D3's mount-time read finds it. A re-minted identity keeps it: the
kept context belongs to the panel, not to its identity.

### D5. Where it is computed

`wireViewLinking` gains an optional `kept` port: `{ initial, write(next) }`.

- `initial` is the view's stored kept contexts. They are filtered to the types the view's `keep`
  rules consume, then rebuilt into contexts by `setPath`.
- `write` is called with the new kept values whenever a `keep` type's winner changes, and only if
  the values differ from the last write. Values outside D3's bounds are kept in memory but not
  persisted: the shell writes nothing for that view rather than a value the reader would drop.
- `recompute` uses a type's kept context when the type has no live source and the rule is `keep`.

`app-shell.tsx` supplies the port at the four mount sites (F2). It reads and writes
`panelFramework[panelId].linkKept[viewId]` and calls `scheduleSave`. Only the owning window runs a
view's coordinator, so only it writes, which is F5's ownership rule.

### D6. One fixture for both languages

`metadata/vectors/link-unlink/cases.json` holds documents and, for each consume rule, the expected
publish errors (Java) and the effective `onUnlink` the client reads (TS). It covers:

- `keep` and `clear` on `filter` and `resubscribe`;
- `keep` on `highlight` and on `parameter` (refused; read as `clear`);
- an unknown value and a non-string value (refused; read as `clear`);
- the key in a 1.24 document (ignored by both).

The client's runtime behaviour (D2–D5) is client-only, tested in `link-coordinator.test.ts`,
`workspace-document.test.ts` and `window-move.test.ts`, and end to end in the market suite.

### D7. The market example

`examples/market/metadata/market.json` moves to 1.25. Its instrument followers declare `keep`: the
candles, the order book, the depth chart, the ladder and time & sales. The blotter's `highlight` is
unchanged. The market e2e gains a test: select an instrument, unlink the ladder, and see it keep the
instrument, and keep it after a reload.

## Consequences

- An application chooses per link whether cutting it is "stop following and keep what you show" or
  "stop following and go back to your own view". Existing documents are unchanged.
- The workspace document grows by one small field per kept view, rewritten on selection changes
  through the existing debounced save.
- **A kept panel cannot be reset to its unscoped view** except by re-linking it or a metadata change.
  If users need that, it is a chrome action ("Show all") for a follow-up.
- The overlay is no longer always non-persistent, so ADR-0016's line and the specs that repeat it
  are amended to say "unless the rule keeps it".

## Alternatives considered

- **Keep for every `resubscribe` rule, no option.** The user chose the per-link option, which also
  leaves a `filter` table free to clear.
- **Persist in `viewState`, as ADR-0033's params do.** A view may reset or reject its `viewState`,
  and the overlay is not the view's own state (ADR-0031). Framework state is where link state lives.
- **Persist the overlay clauses instead of the context values.** Clauses name columns, which a
  metadata change can rename. Values are keyed by the context paths the rule reads, and are rebuilt
  into clauses by the current rule.
- **Write only at the cut.** This loses the context for a panel in a closed window (F8).
