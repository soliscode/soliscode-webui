# Command Router

## Module

`webui-command` (depends on `webui-metadata` model, `webui-transport-spi`, `webui-security`,
`webui-audit`).

## Responsibility

Validates `COMMAND` frames against metadata (parameter schema, required roles), manages
correlation and per-session idempotency, routes commands over the Transport SPI to the adapter
owning the target source, tracks the ACK→RESULT/REJECT/TIMEOUT lifecycle with defense-in-depth
timeouts, and audits every submission. Its routing overhead is a normative SLO (L4: p99 < 25 ms,
[03-nfr-and-slos](../../system/03-nfr-and-slos.md)).

## Public interface

```java
public interface CommandRouter {
  void submit(SessionHandle s, int subId, CommandFrame cmd);   // full lifecycle owned here
}

// transport-facing (webui-transport-spi)
public interface CommandClient {
  CompletionStage<Void> send(String adapterGroup, CommandEnvelope env);   // fire toward owner
  void onReply(Consumer<CommandReply> handler);                            // RESULT | REJECT
}

record CommandEnvelope(String commandId, String sourceId, UUID routeId,
                       long correlation, String sessionId, FieldMap params,
                       Map<String,String> traceContext, Duration timeout,
                       List<TableRef> refreshes) {}   // #316: re-read on a successful result
```

## Internal design

**Validation.** Command definitions (doc 07) are compiled at metadata activation into
`CompiledCommand{paramValidators, requiredRoles, sourceId, adapterGroup, timeoutMs, refreshes}` — a flat,
allocation-free validator chain (type, required, enum values, min/max). On `submit`:
rate-limit check (session limiter) → role intersection → param validation. Failures return
`COMMAND_REJECT{code, field_errors[]}` immediately without touching the transport; `field_errors`
carry param ids for form mapping (doc 08).

**Param rules (1.34, ADR-0055 D1–D3).** A param's `visibleWhen` and `requiredWhen` are compiled into
the command as `Expr` trees (webui-expr's evaluator twin of `@soliscode/expr`). Param validation first
evaluates visibility in the order publish proved acyclic, a hidden param reading as absent to later
rules, then `requiredWhen` over the visible values; a runtime error is false, and an exhausted
evaluation budget (ADR-0055 D3) rejects. This is the first step of param validation, after the
unknown-command, rate-limit and role checks (which audit as before), and after a shape gate: every
present declared param must have its declared carrier (a flat list for a `list` param), or the frame is
rejected before any rule reads it. Every hidden param is removed from
the frame, and each visible param's validator then runs with its effective requiredness. From there the
stripped frame is the only frame: the validation reject's audit, the fingerprint, the duplicate and
in-flight rejects, the submission audit and the handoff. Every **declared** param a servicer sees has
been validated; an undeclared id still passes through unvalidated, as before (a follow-up). `enabledWhen` is presentation and is not compiled. The shared `metadata/vectors/expr/` and
`metadata/vectors/command-rules/` vectors pin both sides.

**Publish refuses what the compile refuses (#313).** The declaration rules the compile needs (the
target source has an `adapterGroup`, a positive integer `timeoutMs`, `params` an array of unique ids,
boolean `required`/`sensitive`, string and non-empty enum `values`, and finite, ordered
`minimum`/`maximum` on numeric types only (a number, or on `int64`/`decimal` the exact string form,
doc 07 §Commands, #320), a list param being checked as its `items` type) live in ONE
class, `CommandRules` (`webui-metadata`). The validator reports every violation at publish; the compile
runs it first and throws on the first. Before, 13 shapes published cleanly, and the compile then
stopped the monolith at boot (`MarketDataBackend.start`) or, on a hot-swap, logged and kept the
previous catalog (`MetadataService.activateCommands`), so the new document ran with stale commands.

Each rule reads the document as the compile did, so every document that published and compiled before
still does, to the same catalog, but for the first change below. What changes: a non-empty OBJECT `params` is refused at both gates
(publish never checked its entries, reading `params` only as an array, so a bad entry published and
then failed the compile, and a valid one compiled into a validator no client fills, since the client
reads only an array), while `{}` or a scalar stays "no params" at both, as it always
compiled; a floating bound past the double range (`1e400`) is a publish error, where it made the
compile throw; and the compile now also refuses a non-integer `timeoutMs` (`"5000"`), which it used to
coerce and publish already refused. The compile refuses a non-array `commands` itself, so it fails
closed without relying on publish. `metadata/vectors/command-compile/cases.json` runs every
case against both gates (`CommandCompileVectorTest`), with the invariant that a document that
publishes compiles.

**Correlation and idempotency.** The client-assigned `correlation` is unique per session
(doc 08). The router keeps a per-session idempotency window: `correlation → CommandState` in a
time-bounded map (TTL = 2 × command timeout, capped count). A duplicate `correlation` inside the
window does **not** re-route: if a terminal outcome is cached it is re-sent; if still in flight,
the duplicate is dropped (the original's outcome will arrive). This yields at-most-once delivery
to the plugin; exactly-once is the plugin/downstream's job if required (doc 06). The router also
stamps a server-side `routeId` (UUID) used on the bus, so client correlation values never need
to be globally unique.

**Routing and lifecycle.** The owning adapter is resolved from metadata
(`command.source → dataSource.adapterGroup`); the envelope (with W3C trace context, doc 10) goes
out via `CommandClient.send`. On successful hand-off to the transport the router sends
`COMMAND_ACK{server_ts}` on the COMMAND lane — ACK means *accepted for delivery*, not executed.
State machine per command:

```
VALIDATED → ROUTED(ack sent) → RESULT | REJECT | TIMEOUT      (terminal, exactly one)
```

Replies arrive on the reply stream keyed by `routeId`, are matched to state, forwarded to the
session as `COMMAND_RESULT`/`COMMAND_REJECT`, and cached in the idempotency window. **Dual
timeouts**: the router arms `timeoutMs` from metadata (timer wheel shared with `webui-conflation`
infrastructure) and emits `COMMAND_TIMEOUT` if no reply lands; the client independently arms its
own timer (doc 08) so a dead UI server still yields a user-visible outcome. A late reply after
local timeout is logged + counted, not forwarded (the terminal state already shipped).

**A throwing sink cannot strand a command (#335).** The router decides each transition under the
command's lock, then runs its side effects: the session emit, then the outcome audit, which runs
even when the emit threw. Freeing the in-flight slot, scheduling the correlation's eviction, and
draining or arming the deadline after an ACK run even when a side effect throws, an `Error`
included. Otherwise one bad emit would leak one of the session's in-flight slots for good, and an ACK
whose emit threw would never be timed out. The first throw propagates, with any later one suppressed
into it. Where nobody reads it, it is logged with its stack trace: on the hand-off's completion and
the audit executor (the router's own log), and on the deadline timer (`SystemDeadlineScheduler`,
which catches any `Throwable`). A submission audit that throws anything, an `Error` included, counts
as DROPPED, so the command fails closed and frees its slot. A `CommandClient.send` that throws instead
of returning a failed stage (the in-proc transport's executor rejects once shut down) is logged and
treated as a failed hand-off (`ROUTING_UNAVAILABLE`), so it frees its slot; that throw does not reach
`submit`'s caller.

**Refresh on success (#316, doc 07 §A command's `refreshes`).** `refreshes` compiles to a list of
`(sourceId, tableId)` pairs, resolved from `tables[].source` at activation (empty below 1.29). The
router does not act on it: the re-read has to happen where the table is materialised, and the UI server
holds no plugin host. It **copies the pairs onto the envelope** at submit (`CommandEnvelope.refreshes`),
so the plan travels with the command it belongs to, and the adapter-side `CommandBridge` acts on it.
When the plugin's `result(...)` wins the terminal, the bridge emits the `Result` and then, in a `finally`
(so a throwing reply consumer does not skip it), hands the envelope to a success hook. In the monolith,
`CommandService` calls `DefaultPluginHost.invalidateTable(sourceId, tableId)` for each of the envelope's
pairs. The rule is the reply the bridge emitted: only a `Result` runs the hook, so a reject, an
internal reject (a malformed reply, a plugin fault) and a second terminal call refresh nothing.

- **Threads and locks.** The hook runs on whichever thread called `result()`: the transport's command
  executor when the plugin answers inside `execute`, the plugin's scheduler thread when it answers
  later. Either can be a thread the host is draining while reconcile holds a source's monitor across a
  plugin call. So `invalidateTable` takes **no host or runtime monitor**, exactly like `invalidate`: it
  walks the runtime's `scopeStates` (a `ConcurrentHashMap`) for the table's scopes and calls each
  materialisation's `invalidated`, whose only lock is its own per-scope `readLock`, and the read itself
  is dispatched to the source's scheduler, never run inline. A test holds the runtime's monitor on
  another thread and asserts `invalidateTable` still returns.
- **Containment.** The hook is wrapped: a throw is logged at WARNING and never reaches the reply, the
  plugin or the bus.
- **Bound at submit, resolved at result.** The plan is the submitted command's, not whatever the
  catalog says when the result lands: an activation while the command is in flight can remove the
  command or change its `refreshes`, and a lookup at result time would then drop or replace the
  refresh. For a table with no `refreshMs` a dropped refresh is permanent, since nothing else reads it
  again. The pairs are resolved against the host as it is when the result arrives (DEBUG, counted as
  zero, when a pair reaches nothing). Three activations can still leave a pair with nothing to re-read:
  - the new document removed the table's source: correct, nobody holds that table any more;
  - it moved the table to another source: the old pair names a source that no longer serves it, and the
    new source's scopes were read when they opened, which may be before the command's effect;
  - it restarted the table's source: its scopes are fenced when the result arrives, and the restart's
    own read may come before the effect.

  The last two are accepted because a document activates only at boot outside dev (the hot-swap path is
  `DevMetadataController`, doc 07 §Commands rollout note), so a command cannot be in flight across one.
  Revisit them, as #320's fence is revisited, when cross-instance activation or the RBAC publish API lands.
- **Where the table is.** Only the executing host's scopes are re-read. Publish requires the table's
  source to share the command source's group, which is sufficient only while commands run in the
  monolith, where one JVM runs every source of the group. A bus `commandServer` must not ship until the
  refresh reaches the table source's active holder in a multi-instance group (#328).
- **Late results.** This router drops a terminal that lands after its deadline; the bridge keeps no
  deadline, so a late `Result` is still emitted on the adapter side and still runs the hook. The
  effect happened even though the user saw `COMMAND_TIMEOUT`.
- **Counted** in its own host counter, `commandRefreshesAccepted()` (scopes whose re-read was
  accepted), not in `invalidationsAccepted()`, which stays "source-signalled".

**Audit hook.** Command submission is security-critical: the audit event (user, session, command
id, params minus `sensitive`-marked fields, outcome-so-far) is written **synchronously on the
session's virtual thread** (doc 10) *concurrently with* transport hand-off — the two are forked
and ACK is sent when both complete (audit durability before the user sees acceptance). Terminal
outcomes append an async outcome event.

**L4 design implications (p99 < 25 ms receive→forward).** Everything on the submit path is
non-blocking or bounded: precompiled validators (no JSON-schema interpretation per call), role
check against the cached entitlements snapshot, no repository reads (metadata is in memory),
transport send is async with a bounded local buffer, and the synchronous audit insert is a
single prepared-statement row whose latency budget (< 10 ms p99) is part of the L4 budget — if
the audit DB degrades past budget, the router falls back to the bounded async audit buffer with
the `audit.dropped`/degraded alarm (Q4) rather than failing or slowing commands; the fallback is
itself audited. Measured by `swp.command.routing_overhead` (receive→forward) and
`swp.command.ack_latency` (L5).

**Unknown outcome on failover.** If the UI server dies after routing, the client receives no
ack/result; on resume (different instance) there is no command state to recover — the client
surfaces status `UNKNOWN` for in-flight commands and never silently retries non-idempotent
commands (doc 11 failure table). The router supports this by design: command state is
intentionally ephemeral and session-local; a *user-initiated* resubmit arrives as a new
correlation and is treated as a new command.

## Interactions

Gateway (COMMAND lane in/out, head-of-line per D1), Session Manager (limiter, identity,
entitlements), Metadata Service (compiled command defs, swap on activation), Transport SPI
(command send/reply), Audit (sync submit event, async outcome), Plugin Host → plugin
`execute(cmd, callback)` on the adapter side, and Plugin Host `invalidateTable` for a successful
command's `refreshes`.

## Failure modes

- Transport send fails fast (bus unavailable): `COMMAND_REJECT{ROUTING_UNAVAILABLE}` — no ACK is
  sent, so the user knows it never left.
- Adapter crash post-delivery: router timeout fires ⇒ `COMMAND_TIMEOUT` (never silence); the
  downstream may still have executed — explicitly surfaced as a timeout, not a failure.
- Reply for unknown `routeId` (restart races): counted and dropped.
- Idempotency-map pressure: count-capped per session; overflow rejects new commands with a typed
  reject (a session legitimately exceeding it is beyond the command rate limit anyway).

## Performance notes

- L4: `swp.command.routing_overhead` p99 < 25 ms; L5: `swp.command.ack_latency` p95 < 150 ms /
  p99 < 300 ms (excluding downstream per A7).
- D1: COMMAND lane outranks all data; reject/ack frames are tiny and uncompressed.
- Command volume is low by nature (doc 08) — the design optimizes tail latency, not throughput.

## Testing notes

- Unit: validator matrix from metadata fixtures; idempotency window truth table (dup before ack /
  in flight / after terminal / after TTL); state machine exhaustive transitions; dual-timeout
  race (reply vs. timer) — exactly one terminal frame, asserted by property test.
- A throwing sink (#335): a Timeout emit that throws an `Error` (still audited), an outcome audit
  that throws on a reply, an ACK emit that throws (logged), a submission audit that throws an
  `Error`, and a `send` that throws synchronously each still free the slot, so the next command
  routes rather than being rate-limited. A second throw while settling is suppressed into the first.
  The deadline timer logs a throwing task with its trace.
- Integration (monolith + two-tier): end-to-end lifecycle against the simulator plugin; adapter
  kill mid-command ⇒ TIMEOUT; UI-server kill ⇒ client UNKNOWN flow.
- Perf: L4/L5 assertion under C1 load with audit DB at nominal and degraded latency.
- `refreshes` (#316):
  - the `metadata/vectors/command-compile` cases, run against publish and the compile: each refusal
    (not an array, a blank or non-string entry, a duplicate, an unknown table, a virtual table, a
    `subscribe` table, another adapter group), an accepted declaration, and a malformed `refreshes` in a
    1.28 document that publishes, compiles and yields no pairs;
  - the bridge, with a stub hook: a `Result` runs the hook once; a reject, an internal reject, a
    malformed result and a second terminal call never do; a throwing hook still delivers the `Result`;
    a throwing reply consumer still runs the hook;
  - the plan is bound at submit: a result held by the plugin across an activation that removes the
    command still refreshes what the submitted command named;
  - the host: `invalidateTable` re-reads every held scope of the table and no other table's; it returns
    while another thread holds the runtime's monitor; a burst is debounced to the floor;
  - end to end in the monolith: an `ActionPlugin` command naming a pull table with no `refreshMs`, served
    by a different data-source plugin; after `RESULT`, the source's `snapshot` runs again.
