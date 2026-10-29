# ADR-0048: a pack panel sends commands the application maps for its view (contract 2)

**Status**: Proposed (#299)
**Issue**: #299 (click-to-trade on the finance depth ladder, #298)

**Amends** [ADR-0045](adr-0045-panel-packs-and-metadata-only-panels.md): D3 (the declaration gains
`commands`), D4 (`PanelContext` gains `commands`; contract 2) and D5 (a pack view's metadata gains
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
     `grep -rn "submitCommand(" client/packages --include='*.ts' | grep -v test`.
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
     `readsMember`, `resolvesMembers`, `:139-205`), pinned against the TS AST answers
     (`expr/src/roots.ts`) by the shared action vectors.
   - The expression language has no conditional. Proof: `BINARY_LEVELS` and `primary()` in
     `ExprParser.java:49-56`, `:445-475`.
5. **Forbidden commands are hidden per session, not removed.** `MetadataFilter.forbiddenCommands`
   (`server/webui-metadata/.../MetadataFilter.java:139-148`) collects the commands the session's
   roles do not satisfy. A command-target action to one is dropped (`:236-243`). A form view on one is
   kept, and the server refuses its submit (`:44-46`).
6. **The contract version is checked on both sides.**
   - Server: `PackDeclaration.SUPPORTED_CONTRACTS = Set.of(1)` (`PackDeclaration.java:33`), and
     `:94-99` refuses any other value.
   - Shell: `packs.ts:298` refuses a module whose `contract` is not in `SUPPORTED_CONTRACTS`.
   - SDK: `definePack` types `contract: 1` (`contract.ts:127-137`).
7. **A pack view's content change always reloads it.** A pack view's `readopt` returns `needs-reload`
   (`pack-view.ts:117`, `:139`, `:358`). The change key is the view's JSON (`model-diff.ts:247`) plus,
   for a form only, its bound command's JSON (`commandJson`, `:185-189`).
8. **`config.command` is read as a view command for every view type** (#290): `ViewCommand.read`
   reads `/config/command` then `/command` (`ViewCommand.java:22-39`), called for every view
   (`MetadataValidator.java:868-875`).
   - Unaffected here: this design uses a new view key, `commands` (plural), never `command` or
     `config.*`. #290 stays its own fix.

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
- **`params`**: at most 16, ids unique, with the same pattern. Every param is REQUIRED: an intent is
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
This is a convention for pack authors, written in the SDK docs, not a rule.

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

**Publish refuses**, naming the path (Java, `ViewBindings.checkPackView`, beside the slot and option
checks):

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
   - The free-root question needs one new token-level helper beside `readsRoot`: `rootsOf(source)`,
     every IDENT that is not a property, not a keyword literal, not `in`, and not a builtin callee.
   - Its TS twin is the existing AST walk (`roots.ts`), pinned by new cases in
     `metadata/vectors/expr/`, which both languages run.
7. A REQUIRED command param that is not bound. A mapping has no form to supply it, so it would fail
   on every click.

**Roles.** `MetadataFilter` drops a mapping entry whose command the session may not use (Fact 5),
as it drops a command-target action. That intent is then unavailable to the panel, so a user without
the role never sees a trade affordance. The server's role check (Fact 2) still refuses a crafted
send.

**The client stays lenient** (ADR-0015). `interpretPackKeys` keeps a well-formed entry and drops a
malformed one, which makes that intent unavailable, never a broken panel. A dropped entry is logged
once per view with the reason.

**Reload.** The view's change key (Fact 7) gains the JSON of every command its mapping names, as a
form's does. A republish that changes a mapped command's params badges the panel for reload rather
than leaving it sending against the old definition.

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
  /** Whether the application mapped `intent` for this view; fixed for the life of the mount. */
  available(intent: string): boolean;
  send(intent: string, params: Readonly<Record<string, IntentValue>>): Promise<CommandOutcome>;
}

export interface PanelContext {
  // …contract 1's members, unchanged…
  readonly commands: PanelCommands;
}
```

**`send`**, in the shell (`app-shell/src/pack-commands.ts`, new):

1. **Unmapped.** If the intent is unmapped (or undeclared): `not-sent`, "not available".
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
- A contract-1 module gets the same context. It never reads `commands`, so nothing it relies on
  changed.
- Contract 2 exists so that an older server REFUSES a declaration with `commands` by its contract
  ("unsupported panel contract: 2"), instead of by an unknown key, and so an older shell refuses the
  module rather than mounting a pack that calls a member it lacks.
- `definePack` takes `contract: 1 | 2`.
- The pack template moves to 2, so `tools/pack-template/verify.sh` runs.
- The shared-module set is unchanged.

**What a pack may do with it.** Sending is a user's act. The SDK documents that a pack sends only in
response to a user gesture on the panel. That is a contract rule the shell cannot enforce (D1: code in
the page), and the server's checks are the enforcement.

### D4. The finance depth ladder trades on a click

The ladder declares `buy` and `sell` (D1's example) and becomes contract 2 with the rest of the pack.

The other finance panels keep the read-only narrowed context (`read-only-context.ts`). Only the
ladder's mount adds `commands`, and the module scan keeps proving that the other panels cannot reach
it.

The detail is in [finance-depth-ladder.md](../features/packs/finance-depth-ladder.md), "Click to
trade". In short:

- **Where a click trades.** A click in a row's BID cell sends `buy` at that row's price, and a click
  in its ASK cell sends `sell`, with the symbol and the bar's quantity. Only the primary button
  trades, only in the book state, and only when that intent is available.
- **Re-centering pauses while the pointer is over the ladder.** That way a price never moves under a
  still pointer.
- **A click is refused if its row changed under it.** The price under the cursor must be the same at
  the press and at the release, and must have been stable for 300 ms before the press. That covers
  what the pause cannot: a link change, a resize or density change, and a derived tick refining.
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
- **Pause re-centering always, not only with trading on.** Rejected: a read-only ladder has nothing
  to misclick, and following the market while being looked at is what auto-center is for.

## Consequences

- Any pack panel can act on data through the application's own commands, with no server or protocol
  change. The role and param checks are the same as for a form.
- `metadataVersion` 1.23 is new (`view.commands`); the JSON schema (`app-schema`) gains it.
- Shared fixtures:
  - `metadata/vectors/packs/declarations.json` gains intent cases;
  - `metadata/vectors/packs/views.json` gains mapping cases, each refusal in D2 with its accepting
    neighbour;
  - `metadata/vectors/expr/` gains root cases.
- Cancel-by-click (cancelling a working order at a price) needs the ladder to SHOW the user's working
  orders, which is a second table. A pack view binds one. That is a follow-up issue, not this one.
- Keyboard trading on the ladder is not offered: a key that places an order needs its own design
  (focus, confirmation). The follow-up issue records it.
