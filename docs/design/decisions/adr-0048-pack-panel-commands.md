# ADR-0048: a pack panel sends commands the application maps for its view (contract 2)

**Status**: Accepted (design gate: 8 rounds: 1 to 4 Codex, 5 to 8 stand-in reviewer at Opus max; Codex
review owed, #308)
**Issue**: #299 (click-to-trade on the finance depth ladder, #298)

**Amends** [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md): D3 (the declaration gains
`commands`), D4 (contract 2's `PanelContext2` adds `commands`; the contract number is redefined) and D5 (a pack view's metadata gains
`commands`).

## Context

A pack panel cannot send a command. `PanelContext` (`client/packages/panel-sdk/src/contract.ts:92-114`)
offers `selection.report` and nothing that reaches the command pipeline, so the depth ladder (#298)
ships read-only, without the feature that defines a trading ladder: clicking a price to place an order.

### Facts the design rests on

Each fact names the command that proves it.

1. **Every command, from any surface, travels in one frame that carries no origin.**
   - `Command { command_id, params, group_id }` (`protocol/swp/soliscode/swp/v1/command.proto:14-22`).
     The correlation rides on the envelope.
   - Every client send goes through `CommandTracker.submit` (`data/src/command-tracker.ts:103`), and
     its only caller of `connection.submitCommand` is `command-tracker.ts:120`. Proof:
     `grep -rn "\.submitCommand(" client/packages --include='*.ts' | grep -v test` (the dot: the
     shell's own `submitCommand` helper in `submit-invoke.ts`, added here, wraps the tracker).
   - Line citations in this ADR are to `main` at the time of writing; the branch shifts some.
   - So a panel command needs **no protocol change**: it reuses the tracker and the frame.
2. **The server gates a command per command, never per view.** `CommandRouter.submit`
   (`server/webui-command/.../CommandRouter.java:115-135`) checks, in order:
   - the catalog (`UNKNOWN_COMMAND`);
   - admission;
   - roles: `requiredRoles` empty, or intersecting the session's, else `FORBIDDEN` (`:125`);
   - the declared params (`validate`, `:268-275`: type, required, enum, bounds), else `VALIDATION`
     with field errors.

   No check asks which view sent the command (the frame cannot say). The application's mapping below
   is therefore API discipline, as the pack boundary is (ADR-0045 D1: a pack is code in the page). The
   **server's role and param checks are the enforcement**, unchanged.
3. **A form-less send path exists and is shared.**
   - `submitAndReport` (`app-shell/src/submit-invoke.ts`) converts raw values through the command's
     declaration (`buildCommandParams`, `components/src/field-contract.ts:357`). It refuses to send
     what the declaration rejects, submits, and flattens a reject's field errors into one line
     (`rejectionText`).
   - Its callers are the `mode: "submit"` action paths (`app-shell.tsx:5785`, `:5832`) and the
     dropdown pick (`choice-invoke.ts:54`).
4. **Actions already map command params from a context by expression.**
   - A command action target's `bind` maps each command param to an action-expression string
     (`interpreter.ts` `commandTarget`, `:2422-2475`). A literal is a quoted expression (`"'BUY'"`).
   - Publish checks that each key is a param of the command and each value parses
     (`MetadataValidator.validateCommandBind`, `:1580-1606`).
   - The Java parser answers root and member questions at token level (`ExprParser.readsRoot`,
     `readsMember`, `resolvesMembers`, `:139-205`); the TS side answers them from its AST
     (`expr/src/roots.ts`). **Nothing shared pins the two today**: the shared runner
     (`ExprVectorTest.java:28-32`, over `metadata/vectors/expr/expressions.json`) asserts parse
     acceptance only, and each language tests its root helpers separately (`ExprParserTest`,
     `roots.test.ts`). D2 adds the shared fixture.
   - The expression language has no conditional. Proof: `BINARY_LEVELS` and `primary()` in
     `ExprParser.java:49-56`, `:445-475`.
5. **Forbidden commands are hidden per session, not removed.** `MetadataFilter.forbiddenCommands`
   (`server/webui-metadata/.../MetadataFilter.java:139-148`) collects the commands the session's
   roles do not satisfy. A command-target action to one is dropped (`:236-243`). A form view on one is
   kept, and the server refuses its submit (`:44-46`).
6. **The contract version is checked on both sides.**
   - Server: `PackDeclaration.SUPPORTED_CONTRACTS = Set.of(1)` (`PackDeclaration.java:33`), and
     `:94-99` refuses any other value.
   - Shell: `packs.ts:298` refuses a module whose `contract` is not in `SUPPORTED_CONTRACTS`. It
     compares the module's id and version with the declaration's (`:304`) but **not its contract**, so
     a module and its declaration can disagree on the contract today.
   - SDK: `definePack` types `contract: 1` (`contract.ts:127-137`).
7. **A changed pack view keeps RUNNING on its old definition until the user reloads it.**
   - A pack view's `readopt` returns `needs-reload` (`pack-view.ts:117`, `:139`, `:358`). The change key
     is the view's JSON (`model-diff.ts:247`) plus, for a form only, its bound command's JSON
     (`commandJson`, `:185-189`).
   - On a breaking or needs-reload change the shell BADGES the panel and keeps the mount running
     (`app-shell.tsx:5918-5955 on main, :5947-6001 on the branch`: "running on a STALE definition … until the user reloads it").
   - So a reload badge does not stop a stale mount from acting. A send must check the live model
     itself (D3).
   - The live model is `modelRef.current` (`app-shell.tsx:1437-1439`), which the form's
     `editing.getCommand` already reads at submit time (`:3440`).
8. **`config.command` was read as a view command for every view type** (#290, since fixed: both
   sides now read it for `form` views only, doc 07 §Panels and views): `ViewCommand.read`
   reads `/config/command` then `/command` (`ViewCommand.java:22-39`), called for every view
   (`MetadataValidator.java:868-875`).
   - Unaffected here: this design uses a new view key, `commands` (plural), never `command` or
     `config.*`. #290 stays its own fix.

9. **Not every finance panel is narrowed today.** The depth chart, time and sales and the ladder
   mount through `narrowContext` (`read-only-context.ts`). The candlestick passes the full context
   (`client/packs/finance/src/candlestick.ts:73-77`), and so does the order book
   (`order-book.ts:76-108`), which needs `selection` (`:324`, `:402`).

## Decision

### D1. The pack declares what a view type can send: its INTENTS

A view type may declare `commands`, each a named INTENT with a fixed signature:

```json
"commands": [
  { "id": "buy",  "title": "Buy at a price",
    "params": [ { "id": "symbol", "type": "string" },
                { "id": "price", "type": "decimal" },
                { "id": "quantity", "type": "decimal" } ] },
  { "id": "sell", "title": "Sell at a price", "params": [ "…as buy…" ] }
]
```

- **`id`**: the option-id pattern `[a-zA-Z][a-zA-Z0-9]*`, unique within the view type.
- **`title`**: required, non-blank. The shell names the intent with it in a failure notification.
- **`params`**: at most 16, ids unique, with the same pattern. The evaluator never reads `constructor`
  or `prototype` (`expr/src/evaluate.ts:40-44`: `FORBIDDEN_KEYS`, own properties only), so
  `intent.constructor` is always `undefined`. Those two ids are therefore REFUSED as param ids
  (`__proto__` cannot match the pattern), pinned by declaration vectors on both sides. Every param is REQUIRED: an intent is
  a fixed signature, so the application's mapping can rely on every one being present.
- **Param `type`**: one of
  - `string`: any string;
  - `decimal`: a plain decimal string matching `^-?[0-9]+(\.[0-9]+)?$`, at most 64 characters, never
    a number, so it is exact;
  - `integer`: a safe integer number;
  - `boolean`.
- At most 16 intents per view type.
- Any other key is refused, as everywhere in the declaration (`PackDeclaration` is strict).
- A declaration that declares `commands` on any view type must name `contract: 2` (D3); a contract-1
  declaration with `commands` is refused.

**Why intents, not app commands:** the pack never names an application's command or its params
(ADR-0046 D5 holds in both directions). An intent says what the PANEL means, "buy at this price", and
the application decides what that is in its domain.

**Why `buy` and `sell` rather than one intent with a `side` param:** the expression language has no
conditional (Fact 4). An application whose order command takes `side: "BUY" | "SELL"` would otherwise
need a value map in the mapping. With one intent per side, each mapping binds a literal (`"'BUY'"`).
This is a convention for pack authors, written in the SDK's TSDoc on `PanelCommands`, not a rule.

### D2. The application maps each intent it wants to one of its commands

A pack view may declare `commands`, an object keyed by intent:

```json
"view": {
  "type": "finance.depth-ladder", "table": "book", "bind": { "…": "…" },
  "commands": {
    "buy":  { "command": "cmd.limitOrder",
              "bind": { "symbol": "intent.symbol", "price": "intent.price",
                        "qty": "intent.quantity", "side": "'BUY'" } },
    "sell": { "command": "cmd.limitOrder",
              "bind": { "symbol": "intent.symbol", "price": "intent.price",
                        "qty": "intent.quantity", "side": "'SELL'" } }
  }
}
```

- `bind` maps each COMMAND param to an action expression, evaluated against exactly one context
  root, `intent`, whose members are the intent's params.
- An intent the application leaves out is **unavailable**: the panel is told so (D3) and offers no
  way to send it. A pack view with no `commands` sends nothing.

**Where publish checks it.** Not in `ViewBindings.checkPackView`: it receives the pack, the table and
the settings (`ViewBindings.java:39-67`), but no command catalog. The checks run in
`MetadataValidator.Context`, which already sees `commands[]`, at the view loop beside the
`ViewBindings.checkView` call (`:877`), through a new class `ViewCommandMappings.check(view, viewType,
commandShapes, err)`.
- `commandShapes` is a map from command id to `CommandShape(params, required)`. It is built in the
  first pass where `commandParams` is built today (`:229-233`, `:371-390`), which records only the
  param ids; it gains the required ones. `commandParams` becomes a view of it.
- The per-entry bind check (an object; each key a param; each value a parsing string) moves out of
  the private `validateCommandBind` (`:1580-1606`) into a static `CommandBinds.check(bind, base,
  commandId, params, err)`. The action target and the view mapping both call it, so the two cannot
  drift. Its messages are unchanged, and the existing action vectors pin that.

**Publish refuses**, naming the path:

1. `commands` on a core view type, or below `metadataVersion` 1.23.
2. `commands` that is not an object; an entry that is not an object, or whose keys are not exactly
   `command` and `bind`.
3. A key that is not a declared intent of the view type.
4. A `command` that is not a string naming one of `commands[]`.
5. A `bind` that is not an object, or whose key is not a param of that command, or whose value is not
   a string that parses (`ExprParser.check`). These are the action rule's checks (Fact 4), reused, not
   re-implemented.
6. A `bind` value that reads any root other than `intent`, reads `intent` other than as
   `intent.<member>` (`resolvesMembers`), or names a member that is not a param of the intent. A typo
   (`intent.qty`) is a publish error, not a click that silently fails.
   - Two new token-level helpers beside `readsRoot`:
     - `rootsOf(source)`: every IDENT that is not a property, not a keyword literal, not `in`, and not
       a builtin callee;
     - `membersOf(source, root)`: `Optional<Set<String>>`, the COMPLETE set of static member names
       read off `root` (each `root.<ident>`), or empty when any use of `root` is not `root.<ident>`
       (the `resolvesMembers` shapes).
     - `readsMember` only answers about a member already named, so it cannot find a typo in
       `intent.symbol + intent.typo`; `membersOf` can.
   - The rule is: `rootsOf ⊆ {intent}`, and `membersOf(source, "intent")` is present and a subset of
     the intent's params.
   - Its TS twins are the existing AST walks (`roots.ts`): `memberPathsOf`, which already returns the
     member set or `undefined`, and a new `rootsOf(expr)` beside `referencesRoot`.
   - **The pin is a new shared fixture**, `metadata/vectors/expr-roots/roots.json` (its own directory: the TS grammar runner reads every file in `metadata/vectors/expr/` as grammar cases). Each case is
     `{ source, roots: [...], members: { "<root>": [...] | null } }`:
     - `roots`: the free roots, sorted;
     - `members`: per root, the static member names, or `null` when a use is not `root.<ident>`
       (`resolvesMembers` false, `memberPathsOf` undefined).
   - New runners on both sides assert the case exactly: `ExprRootsVectorTest` (Java: `rootsOf`,
     `membersOf`) and `roots.vectors.test.ts` (TS: `rootsOf`, `memberPathsOf`). The cases include a
     typo member beside a good one.
   - The cases cover keyword literals, `in`, the `size`/`has` callees, string contents that look like
     idents, `a.intent` (a property, not a root), `intent[x]`, a bare `intent`, and nesting.
7. A REQUIRED command param that is not bound. A mapping has no form to supply it, so it would fail
   on every click.

**Roles.** `MetadataFilter` drops a mapping entry whose command the session may not use (Fact 5),
as it drops a command-target action. Today it prunes actions only (`MetadataFilter.java:209`), so this
is new filter code. `MetadataFilterTest` gains cases for a pack view placed directly in a panel and
one nested in a layout, each with a permitted and a forbidden mapping. That intent is then unavailable to the panel, so a user without
the role never sees a trade affordance. The server's role check (Fact 2) still refuses a crafted
send.

**The client stays lenient** (ADR-0015). The interpreter keeps a WELL-FORMED entry and drops any
other, which makes that intent unavailable, never a broken panel.
- Well-formed means exactly two keys:
  - `command`, a non-empty string;
  - `bind`, an object whose every value is a string that compiles.
- An entry with any other key is dropped (round 5). A key a later minor adds may RESTRICT a send (a
  confirmation, say), so an older client that ignored it would fail open.
- `views.json`'s `client.commands` pins it.
- A dropped entry is logged with the reason.

**A stale mount never sends.** A badged panel keeps running (Fact 7), so the badge alone would let a
mount send through a mapping the application has since changed.
- At mount, the shell records the MOUNT KEY:
  - the JSON of the view's whole interpreted definition, as the change key compares it
    (`viewContentJson`, `model-diff.ts:247`: everything but the title, so its table, `bind`, options
    and `commands`);
  - plus the JSON of each command its mapping names.

  A mapping-only key is not enough. A table or `bind` change leaves the mount running on its old
  subscription with the mapping unchanged: a table change is breaking (`model-diff.ts:132`), and a
  `bind` change reaches the view's `readopt`, which answers `needs-reload`. Either way the panel is
  badged and keeps running, and the ladder would send a symbol and a price from data the application
  no longer binds.
- **INVARIANT: the key changes only on a change that also badges the panel**, so a stale send always
  has a badge to reload from.
  - A view change reaches a pack view's `readopt`, which answers `needs-reload`.
  - A mapped command's change is breaking (`model-diff.ts`, this change).
  - The bound TABLE is deliberately not in the key (round 5). An ADDED column badges nothing
    (additive by doc 07), so a key that included the table would refuse every click with no badge.
  - A column RETYPE is breaking, so it is fenced by the pending set below, in the same synchronous
    turn that swaps the model (`app-shell.tsx:6014` → `:6040` on the branch, with no `await` between them).
  - Each key component has a test for the fence and for the badge.
- **The badge itself is also consulted.** The shell's pending-reload set (`app-shell.tsx:5918-5955 on main, :5947-6001 on the branch`,
  the set the badge shows from) is exposed to the pack view as `pendingReload(viewKey)`. A mount whose
  panel is in it is stale whatever the key says.
- `available` and `send` recompute that key from the live model (`modelRef.current`: the same panel
  and view, by id) on every call.
- If the key differs, the view is gone, or the panel is pending reload, the mount is STALE:
  - `available` answers false for every intent;
  - `send` answers `not-sent`, "This panel's definition changed. Reload the panel.", and sends
    nothing.
- That covers:
  - any change to the view's table, `bind`, options or mapping (the key);
  - a retype of the bound table's columns (the pending set);
  - a remap;
  - a change to a mapped command's definition;
  - a mapping the role filter now drops (Fact 5): the entry is gone from the live model, so the key
    differs.
- Each case has a test with the panel left mounted, including a table change, a column retype and a
  `bind` change, each with the mapping unchanged, and a panel in the pending set with an unchanged key.
- The key is computed per call, and calls follow user gestures, so its cost (one `JSON.stringify` of
  a view) is not on a paint path.
- The view's change key (Fact 7) also gains the JSON of every command its mapping names, as a form's
  does, so such a change badges the panel as well.

### D3. The contract: `ctx.commands`, contract 2

```ts
export const CONTRACT = 2;

/** An intent param's value, per its declared type: decimal as a plain string, integer as a number. */
export type IntentValue = string | number | boolean;

/** The terminal outcome of one send. Exactly one per send; the promise never rejects. */
export type CommandOutcome =
  | { readonly status: 'done' }                              // the command's result arrived
  | { readonly status: 'refused'; readonly message: string } // rejected; field errors flattened in
  | { readonly status: 'unknown'; readonly message: string } // timed out or disconnected after sending
  | { readonly status: 'not-sent'; readonly message: string };// unavailable, bad params, or a bind failed

export interface PanelCommands {
  /**
   * Whether `intent` can be sent now: the application mapped it for this view at mount, AND the mount
   * is not stale (D2). It never turns true after mount, so a panel may build its UI from it at mount;
   * `send` is the fence, and a panel that skips `available` is still refused.
   */
  available(intent: string): boolean;
  send(intent: string, params: Readonly<Record<string, IntentValue>>): Promise<CommandOutcome>;
}

/** Contract 1's context, unchanged. A contract-1 mount is typed against it and cannot name `commands`. */
export interface PanelContext { /* …contract 1's members… */ }

/** Contract 2's context: contract 1's plus `commands`. */
export interface PanelContext2 extends PanelContext {
  readonly commands: PanelCommands;
}
export type MountPanel2 = (element: HTMLElement, ctx: PanelContext2) => PanelInstance;

export function definePack(pack: { id; version; contract: 1; views: Record<string, MountPanel> }): PackModule;
export function definePack(pack: { id; version; contract: 2; views: Record<string, MountPanel2> }): PackModule;
```

**The contract reaches the code that builds the context.**
- `PackModule` becomes a union discriminated by contract: `{ contract: 1; views: Record<string,
  MountPanel> } | { contract: 2; views: Record<string, MountPanel2> }`.
- The registry's `LoadedView` (`packs.ts:28`, today `{ mount: MountPanel }`) becomes
  `{ contract: 1; mount: MountPanel } | { contract: 2; mount: MountPanel2 }`. It carries the contract
  `checkModule` accepted.
- `pack-view.ts` switches on it. A contract-2 view gets `context(…)` plus `commands`; a contract-1
  view gets `context(…)` alone. The compiler checks both calls, with no cast.

**The contract is in the types and at runtime.**
- A contract-1 pack's mounts receive a `PanelContext`, so naming `ctx.commands` does not type-check.
- The shell builds a context with `commands` only for a module whose contract is 2. A contract-1
  module's context object has no `commands` key at all; a test pins that.
- `checkModule` (`packs.ts`) also refuses a module whose `contract` differs from its declaration's
  (Fact 6), as it refuses a mismatched id or version. That is tested both ways (module 2 against
  declaration 1, and module 1 against declaration 2).
- A contract-2 pack may still type a mount as `MountPanel`, since `PanelContext2` is a
  `PanelContext`. That is how a panel that must not send declares so (D4).

**A disposed mount never sends.** The mount key alone does not end with the mount: a pack may keep
`ctx.commands` after unmount, while its view still exists unchanged.
- `PanelCommands` has an ACTIVE latch. `available` answers false and `send` answers `not-sent`
  ("This panel is closed.") once it is off.
- `unmountPack` (`pack-view.ts:262-276` on the branch), through which every teardown path runs, turns the latch off
  BEFORE it calls the pack's `dispose`. Today it calls `dispose` before `live = false`, so a send from
  inside `dispose` would otherwise go out.
- Tests:
  - an ordinary dispose, then a send;
  - a send from inside the pack's `dispose`;
  - a mount that throws (the registry tears it down through the same `unmountPack`);
  - a remount, where the OLD context's send is refused and the new one's works.

**`send`**, in the shell (`app-shell/src/pack-commands.ts`, new):

1. **Latch, staleness and the gesture.**
   - If the latch is off, or the mount is stale (D2): `not-sent`, as above.
   - Where the browser reports transient user activation (`navigator.userActivation`), a send outside
     it is `not-sent`: "Commands are sent only in response to the user." That is a partial check of
     the gesture rule below.
   Then, if the intent is unmapped (or undeclared): `not-sent`, "not available".
2. **Params.** Unless the params match the intent's declaration exactly (the same keys, each value
   of its declared type, a `decimal` plain): `not-sent`, naming the param. A pack bug never reaches
   the bind.
3. **Bind.** Evaluate every bind expression against `{ intent: params }`. A throw or an `undefined`
   gives `not-sent`, naming the command param.
4. **Build and submit.** Build the command's params through `buildCommandParams`, then submit
   through the shell's one `CommandTracker`, as `submitAndReport` does (Fact 3). The shared part is
   factored so both paths run the same code:
   - a build error gives `not-sent`;
   - a result gives `done`;
   - a reject gives `refused` with `rejectionText`;
   - a timeout or a disconnect gives `unknown`, with the command's `unknownOutcomeGuidance`.
   Steps 1 to 4 run SYNCHRONOUSLY, with no `await` before the submit, so no model swap can fall
   between a fence and the send. A missing tracker (disconnected) and a `submit` that throws are both
   `not-sent`.
5. **Failure notification.** Every outcome other than `done` is ALSO raised by the shell as a
   warning notification, "<intent title>: not applied", with the message.
   - A pack cannot swallow a refused order: the user is told whatever the panel draws.
   - The panel's own feedback is in addition to that.

**Field errors** reach the panel flattened into `message`. The pack does not know the command's
param names (D1), so a per-field map would name fields the pack has never heard of.

**No pack access to the command, its id, or its params.** The pack sees intents and outcomes only.

**Versioning: contract 2 is contract 1 plus `commands`.**
- The server and the shell accept contracts **1 and 2** (`SUPPORTED_CONTRACTS = {1, 2}` on both
  sides).
- A contract-1 module gets exactly contract 1's context (above).
- Contract 2 exists so that an older server REFUSES a declaration with `commands` by its contract
  ("unsupported panel contract: 2"), instead of by an unknown key, and so an older shell refuses the
  module rather than mounting a pack that calls a member it lacks.
- `definePack` is overloaded by contract (above).
- The pack template moves to 2 (its list sends nothing, so it keeps a `MountPanel`), and
  `tools/pack-template/verify.sh` passes against the packed SDK.
- The shared-module set is unchanged.

**What a pack may do with it.** Sending is a user's act. The SDK documents that a pack sends only in
response to a user gesture on the panel.
- The shell checks it only partly: transient activation (step 1) proves that SOME gesture happened
  recently, not that it was on this panel.
- The kit fails a pack that sends during its lifecycle steps, where no gesture happens.
- The server's checks remain the enforcement (D1: a pack is code in the page).

### D4. The finance depth ladder trades on a click

The ladder declares `buy` and `sell` (D1's example) and becomes contract 2 with the rest of the pack.

**Only the ladder can reach `commands`, by construction, not by a name scan.** The finance pack
becomes contract 2, so the shell hands EVERY finance mount a `PanelContext2` (Fact 9).
- The pack's registration (`index.ts`) wraps every other mount in a narrowing that drops `commands`:
  - all four (the candlestick, the order book, the depth chart, time and sales) are registered
    through a new `withoutCommands(ctx)`; the depth chart and time and sales still narrow further
    with `narrowContext` inside their own mounts;
  - `withoutCommands(ctx)`. It COPIES exactly contract
    1's members, listed one by one, as `narrowContext` does, including the order book's `selection`.
    A member a later contract adds cannot pass through it unnoticed. It lives in its own module
    (`commandless-context.ts`), apart from `read-only-context.ts`, whose importers' scans ban the word
    `selection`.
- Each is typed `MountPanel` (contract 1's context), so its source cannot name `commands`.
- The ladder's mount builds `narrowContext(ctx)` plus `commands`.
- `pack.test.ts` mounts every view type through the registration (`financeViews`, exported for it)
  with a context that HAS `commands`. It asserts the EXACT key set each inner mount received: contract
  1's for every one but the ladder, and contract 1's plus `commands` for the ladder. Its mutation,
  unwrapping one mount, turns it red.

The detail is in [finance-depth-ladder.md](../features/packs/finance-depth-ladder.md), "Click to
trade". In short:

- **Where a click trades.** A click in a row's BID cell sends `buy` at that row's price, and a click
  in its ASK cell sends `sell`, with the symbol and the bar's quantity. Only the primary button
  trades, only in the book state, and only when that intent is available.
- **Re-centering pauses while the pointer is over the ladder,** with or without trading mapped (the
  owner's requirement). Auto-center never moves the anchor under a pointer the browser has reported
  (`pointerenter`). Re-lays the user did not cause, which cannot be held back, disarm trading (below).
  One unreported case is recorded in the ladder doc ("One known gap", round 8): a panel shown again
  under an unmoved mouse can re-center once before the browser reports the pointer. The backstop
  bounds it, and it is accepted for now.
- **A click trades only what was PAINTED.** It reads the symbol and the price from the last paint,
  never from `data.rows()`. The feed notifies a frame or more before the ladder paints, and a link
  change delivered but not yet drawn must not send the new symbol at a price of the old one (round 5).
- **Rows the user did not move disarm clicking until the pointer leaves.** While the pointer is over
  the ladder, the anchor never moves except by the user's own scroll or Center. But some changes
  re-lay the rows anyway:
  - a link change (a new instrument: its prices are not the old one's, so keeping the old anchor
    would show prices it does not trade near);
  - a first book;
  - a resize, width change or density change (it moves the cells under a still pointer even when no
    price changes);
  - the rows moving on screen with no resize (chrome appearing above the ladder: a toolbar strip, a
    header). This is checked at the press too, since a move with no resize paints nothing;
  - a derived tick refining;
  - a span book returning to a ladder.

  Any of these under the pointer DISARMS trading until the pointer leaves, so no click lands on a
  price the user did not aim at. The press and the release must also be on the same cell, at the same
  price.
- **A backstop covers the moment before the pointer arrives.** A press within 500 ms of a re-lay the
  user did not cause is refused, paused or not.
  - The pause and the disarm protect a pointer already over the ladder.
  - A touch has no hover: the pointer enters with the tap itself, so the re-centering just before it
    is exactly what a tap is exposed to. A fast entry, and an overlay lifting off a resting pointer,
    are the mouse's versions.
  - The 500 ms window is a deliberate trade-off: longer than the time it takes a person to see a price
    and press, short enough not to block deliberate trading.
  - The design records the choice (round 5, option (a)). The alternatives were to refuse pointers
    with no hover, or to accept the risk.
- **Feedback.** The bar reports the last send and its outcome.

### D5. The dev harness proves it end to end

`dev-harness.json` gains `cmd.limitOrder` on `book-sim`, with params:
- `symbol` string;
- `side` enum BUY/SELL;
- `price` decimal;
- `qty` int64, minimum 1.

The market simulator acks and succeeds any command other than `cmd.order` (`MarketSimulatorPlugin.execute`, `:432-464`).

The e2e ladder panel maps `buy` and `sell` to it. The spec then asserts:
- that a click sends and the bar reports done;
- that while the pointer rests over the ladder the anchor does not move across a period in which the
  unpaused spec sees it move;
- that it resumes after the pointer leaves.
- And on a touch screen (Playwright `hasTouch`), a `tap()` on a bid cell trades: the real touch event
  order, in which the pointer leaves before the click.

## Alternatives considered

- **The pack names app command ids in its options.** Rejected: an option is pack-defined
  configuration, and a command id in it would make the pack's declaration the place an application's
  command surface is wired. That is ADR-0046 D5 reversed. It also collides with #290's reading of
  `config.command`.
- **Expose the `CommandTracker` (or `connection`) to the pack.** Rejected: the pack would name
  commands and params itself (same objection), and every pack would re-implement conversion, field
  errors and the unknown-outcome guidance.
- **A server-side origin check (the frame names the view).** Rejected for now: it needs a protocol
  minor (Fact 1), and it proves only what the client chose to claim. The client is the same page as
  the pack, so the claim is no stronger than the mapping. The role check is the boundary today for
  forms and actions too.
- **One intent with a `side` param, and a value map in the mapping.** Rejected: it adds a second
  mapping vocabulary beside expressions (D1's reason).
- **Contract 1 with `commands` optional (`ctx.commands?`).** Rejected: an older server would refuse
  the new declaration key with a confusing unknown-key error, and an older shell would mount the pack
  and hand it `undefined`. A contract number makes both refusals explicit, at no cost to contract-1
  packs.
- **A timed guard (a row's price stable for 300 ms before the press).** Rejected in round 3: timing
  is not proof, and it missed geometry changes that alter no price.
- **Pause re-centering only with trading on.** Rejected: the owner asked for the pause whenever the
  cursor is over the ladder. A read-only ladder pauses too, so the two modes behave alike, and a
  ladder that later gains a mapping does not change how it moves.

## Versioning: what the contract number is now (amends ADR-0045 D4, "Version")

ADR-0045 said: "`contract` is a major. A pack built for another major is not mounted", and it made a
major bump of a shared module a contract major. This ADR replaces that with:
- **The number is a FEATURE LEVEL within one shared-module generation.** Contract 2 is contract 1
  plus `commands`. A shell lists the levels it mounts (`SUPPORTED_CONTRACTS`, today 1 and 2), and a
  pack names the one it is built for.
- **A shared-module major starts a new generation.** That covers React, react-dom, antd, ECharts and
  the SDK itself. The ADR making that change numbers the generation's first level, and says which
  earlier levels the shell stops mounting. Levels of one generation never mean two different
  shared-module sets.

## Consequences

- **The first public release.** The issue left open whether click-to-trade ships in the first public
  release or follows it. It ships in it: the owner asked for #299 to proceed, with the hover pause, and
  a trading ladder without it is the read-only one #298 shipped.
- **Future restrictions go inside a mapping entry.** The client drops an entry carrying a key it does
  not know (D2), which fails closed. A send-restricting key at the VIEW level (beside `commands`) would
  be ignored by an older client and fail open, so a later minor puts any such restriction inside the
  entry.
- **Installing across releases (amends ADR-0046 D4).**
  - A contract-2 pack installed on a server whose release only knows contract 1 is refused as a
    whole: "unsupported panel contract: 2". Every panel of that pack is off, not just its commands.
  - So the finance pack, from 1.1.0 (contract 2, two intents, the `quantity` option), installs on
    this release and later only. N±1 holds from here on, but not across this boundary.
  - The pack's version moves from 1.0.0 to 1.1.0, so the boundary is visible in the version.

- Any pack panel can act on data through the application's own commands, with no server or protocol
  change. The role and param checks are the same as for a form.
- `metadataVersion` 1.23 is new (`view.commands`); the JSON schema (`app-schema`) gains it.
- Shared fixtures:
  - `metadata/vectors/packs/declarations.json` gains intent cases;
  - `metadata/vectors/packs/views.json` gains mapping cases, each refusal in D2 with its accepting
    neighbour, including an accepted mapping that leaves an OPTIONAL command param unbound. Its Java
    runner already validates whole documents (`ViewBindingsVectorTest` calls `MetadataValidator`),
    so the checks' new home is covered;
  - `metadata/vectors/expr-roots/roots.json` is new.
- Cancel-by-click (cancelling a working order at a price) needs the ladder to SHOW the user's working
  orders, which is a second table. A pack view binds one. That is a follow-up issue, not this one.
- Keyboard trading on the ladder is not offered: a key that places an order needs its own design
  (focus, confirmation). The follow-up issue records it.
