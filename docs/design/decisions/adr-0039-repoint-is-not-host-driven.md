# ADR-0039: `Subscription.repoint` is not host-driven, and the host has nowhere to drive it from

**Status**: Accepted
**Amends**: [ADR-0035](adr-0035-parameterised-subscriptions.md) §2 — corrects both places it says the
host drives `repoint`: the interface comment (`:151`) and the prose below it (`:192`). ADR-0035's
decision stands; only this claim about host behaviour is reversed.
**Issue**: [#222](https://gitlab.com/soliscode/soliscode-webui/-/issues/222)

## Context

`Subscription.repoint(FieldMap)` has been on the data-source SPI since ADR-0035 §2, with a default that
throws. **Three** places said the host drives it:

- `Subscription.java` — "The default throws, **and the host catches it and does close-then-reopen**"
- ADR-0035 §2 (`:151`), in the proposed interface itself — "Default: **closed and reopened by the host**"
- ADR-0035 §2 (`:192`) — "`repoint` has a default that throws, **and the host catches it**: a plugin
  that cannot re-point gets close-then-reopen, which is correct for any source and free for a stateless
  one. Only a plugin with an expensive connection needs to implement it."

The count took four attempts, which belongs in an ADR about a claim nobody checked. #222 was filed saying
three (two of them actually the client-tier primitive — the wrong three), corrected to two, and the MR
review found the third real one above, inside a code block where a grep for the prose does not reach.
**"How many places assert this" is a structural claim and needs the same verification as any other.**

**None of them was ever true.** Established by grep, not inference: no production caller anywhere under
`server/*/src/main`, no `::repoint`, no reflective lookup; no implementor in this repo or in the first
external consumer (which implements `Subscription` and overrides only `close()`); the TCK never calls it;
`docs/consuming/` never mentions it; and nothing in `protocol/` implies it (SWP carries `params` on
`SUBSCRIBE`, and `SUBSCRIBE_UPDATE` deliberately carries none).

Surfaced by the #221 design gate while enumerating host→plugin crossings.

### Why it cannot simply be wired

The host reconciles a **set**: `SourceRuntime.applyDemanded(Set<TableScope>)` opens the scopes that
appeared and closes the ones that went away. A scope change at the plugin boundary already *is*
close-then-reopen, and there is no "same logical subscription, re-pointed" for the host to hand a plugin.

ADR-0035's own slice list rejected the alternative on its merits rather than deferring it:

> **Per scope, not per table with a re-point.** Two viewers on two directories need both scopes live at
> once, which one stream cannot represent; … A router that tried to infer a re-point from a set
> difference would be guessing which of two scope changes was the "same" viewer.

That reason is structural. Aggregated demand has no viewer identity, so there is no future release in
which this method acquires a caller. There *is* an in-place re-scope one tier up —
`ResumableSession` re-resolves a live handle on `SUBSCRIBE_UPDATE` — but it does not reach the plugin
stream, and `SUBSCRIBE_UPDATE` carries no params by design.

### A name that collides across tiers

`PanelStore.repoint()` (ADR-0016, client) is live, correct and unrelated: it is how a browser drops the
old scope's rows atomically on a re-scope. **ADR-0035 §4's "a re-point CLEARS; it does not diff" is about
that one**, not about this SPI method — it cites ADR-0033's record view, which uses the client store.
The issue that found this method dead got the tier wrong in its own first filing. That is how easy the
confusion is.

## Decision

### 1. The claim is struck; the method stays

ADR-0035 §2's prose is struck in place and its interface comment corrected. `Subscription.repoint`'s javadoc now says the host does not
call it, why it cannot be wired, and which `repoint` the reader is probably thinking of.

### 2. `@Deprecated`, not removed

Deprecated with no `forRemoval`: **discouraged**, which is exactly the status. It is the only
*mechanical* signal available to the one person the old text could mislead — an author with an expensive
connection who implements it and gets nothing, with no error and no log to tell them. Prose alone did not
work for as long as the method has existed.

Not removed, because under plugin-spi.md §SPI versioning a breaking SPI change is a **major bump plus a
dual-support release cycle**, and loadability is "same major, host minor ≥ plugin minor". Every plugin
declares SPI 0.x — the bundled six at 0.1.0 (kafka, rest, sql), 0.2.0 (simulator), 0.3.0 (system) and
0.4.0 (filesystem), plus the first external consumer at 0.5.0 — so a major bump would stop all of them
loading. That is a disproportionate price for deleting surface that costs nothing to keep, now that it
describes itself honestly.

**This is deliberately the smaller fix.** #222 is a documentation defect; the first proposal was to
delete published SPI surface and write a new versioning exception to justify calling the removal
additive. Reviewed and rejected: architecturally cleaner, but the repo's own rules price it far above the
defect.

### 3. If a source ever needs to avoid an expensive reopen

That is a real requirement and this method is not the answer to it. It would need demand to carry viewer
identity, which ADR-0035 declined with a reason that still holds. Say so on #222 rather than implement
`repoint`.

## Consequences

- No SPI version bump: no surface added or removed, and host→plugin behaviour unchanged (the host did
  nothing before and does nothing now).
- The `Subscription` interface stays functional — `close()` is still the single abstract method — so
  plugin lambdas (`return () -> { … }`, which the Kafka source uses) are unaffected either way.
- `SubscriptionParamsTest.repointDefaultsToRefusingRatherThanIgnoring` stays, with the deprecation
  suppressed and a note that refusing is now the method's whole behaviour. The default's shape is still a
  contract for anyone who implements against it.
- ADR-0035 keeps `Accepted` with an "amended by ADR-0039" note, per the decisions README convention.
- **Dead surface is now the documented state of this method, not a discovery waiting to be made again.**
  The recurring defect in this project is a rule asserted in documents and implemented nowhere (#143's
  optional wiring, #184's guard that could not fire, ADR-0036's "no raw threads" asserted in seven
  documents and enforced in none). The cost is never the dead code; it is the next author who trusts the
  document.

## Alternatives considered

- **Wire it.** Needs viewer identity at the demand layer, which ADR-0035 rejected on its merits. A new
  design, not a fix for a false sentence.
- **Strike the method.** Breaking removal: major bump + dual-support cycle, which unloads every existing
  plugin. Rejected on cost, not on taste — it is the cleaner end state.
- **Correct the text and leave the method undecorated.** Rejected: the text was already wrong for years
  and nobody noticed, so a second round of prose is not a control. `@Deprecated` is.
