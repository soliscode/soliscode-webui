# Design and review discipline

The full reasoning, with the incidents behind it, for the condensed rules in `CLAUDE.md` ("Before
designing a change" and "Safety claims"). The `soliscode:design-reviewer` and `soliscode:code-reviewer`
agents read this file (`.claude/soliscode-project.md`, "Review focus"); read it yourself before a
design with more than one moving part.

## Before designing a change: reconnaissance

**Written after #186 cost 13 design-gate rounds and 7 MR rounds.** Nearly every design finding was one
species: a claim about what the code *does*, asserted without checking, which the reviewer then had to
go verify. "This closes the issue" (it did not — the defect was on a path the slice never touched);
"there are three comparison sites" (there were five, and the fifth was live code the change would have
broken); "`coerce` is the single construction point" (the `principal` injection bypassed it); "publish
can check this" (publish is in a module that cannot see the thing it must ask); "collect the error
rather than throwing" (the throw had three consumers, one of them the boot). Each is two minutes of
`grep`. Each cost a round.

The gate is adversarial review of a design; it is not a way to discover what the code is. **Establish
the facts first, then design against them.** A design written *about* the code rather than *from* it
turns the gate into a discovery process, at one round per fact.

Before writing the design, for the subsystem being changed:

- **Every call site** of what is being changed, and every *consumer* of its failure. Not "who calls
  this" but "what happens to each caller when it fails" — the same throw reaching publish, activation
  and a `@PostConstruct` has three different outcomes, and the third is a server that will not boot.
- **What each candidate component can SEE.** A rule needs its inputs present: the rule that a param
  must name a claim the session supplies cannot live where the param's `type` is not in scope.
- **What a failure there actually DOES.** Refuse? Throw? Log and continue? A component that catches
  and warns *by design* cannot host a refusal, and one that runs once at boot cannot host a
  per-republish check.
- **Module dependency directions**, before claiming any component can call any other.

Write those down with the commands that establish them. A structural claim in a design — *"there are
N sites"*, *"this component refuses"*, *"X can reach Y"* — carries its proof, so round 1 verifies
rather than discovers. A claim that cannot be cheaply proved is a signal the design is resting on a
guess.

**The placement checklist**, because six of #186's findings were one shape — *a rule given a home that
cannot ask the question it needs to ask*:

> Can this component see the rule's inputs? What does a failure here do, and to whom? Who are ALL the
> consumers, and do they differ? Is it on a boot path? Does it run once, or on every change?

**Cut by blast radius, not by feature.** #186 could have shipped as three independent MRs — the
identity fix, the constraint layer, the placement rule. As one design, every newly discovered fact
reopened the whole thing.

**Write the hostile-input test at implementation time, not at review time.** #186's `OutOfMemoryError`
and a 24-second parse were found by RUNNING, after the design was approved — implementation-induced
risk a design review cannot see. When a change touches what parses untrusted input, measure it.

**Round 1 returning Criticals means the design was not ready for review**, not that the review worked.
Treat the round count as a signal about preparation.

### Safety claims: a citation is not a proof

**Written after #233 spent nine review rounds on seven Blockers that were all one mistake.** The
reconnaissance above is about what the code DOES — call sites, consumers, placement. These are claims
about what CANNOT HAPPEN, and they fail differently: *"detached sessions are covered at RESUME"*, *"a
re-point reaches no row the subscriber was not already receiving"*, *"the generation guard catches that
race"*, *"`unserve` fences them, so no subscriber is left"*. Every one was universally quantified and
discharged with a citation — and a citation proves an instance, never a universal. Each failed at the
quantifier's boundary, on the case the cited code did not reach.

> **A safety claim needs an ENUMERATION or an IMPOSSIBILITY, never an example.** Either list the paths
> by which the bad thing could happen and close each, or make the bad state unreachable.

The checks, in hit-rate order. The first three are minutes each and would have caught five of the seven:

- **Quote the whole statement into the design, not the call.** `dropForbiddenSubscriptions()` was cited
  as proof that RESUME re-authorizes; the line reads `dropped = changed ? dropForbiddenSubscriptions()
  : List.of()`. Pasting it would have ended that round before it started. Same for a null-guarded
  comparison written as a conjunction (`was != null && now != null && ...`, which answers *false* for
  the one-null case that mattered).
- **"X already handles this" — follow X to where its effect LANDS**, not to the call that schedules it.
  Thread, queue, lock. Twice the answer was "it is enqueued on `broadcastPool`", which is not the same
  claim as "it has happened".
- **Name the variable each guard guards, then list the decision's OTHER inputs.** `settledAt` guards the
  contract generation. The decision also depended on the RBAC policy, which had no generation and so no
  guard — invisible until written down as two inputs rather than one race.
- **For a comparison used as a gate, write down what it does NOT constrain.** "Same physical sources"
  does not constrain an intermediate's predicate; "same input ids" does not constrain what those ids
  compile to; `Table.equals` deliberately constrains neither. Every one of those gaps shipped as a
  Blocker first.
- **Treat an ordering-dependent claim as FALSE until the ordering is enforced.** If the argument is
  about which of two asynchronous things gets there first, it is not a containment. #233's fix only
  worked once it made the unsafe state unreachable (a re-pointed table does not keep the output its
  subscribers are attached to) instead of racing it with a faster sweep.
- **An ABSENCE needs an instrument that can see the whole window.** `await(type)` consumes and discards,
  so an absence asserted through it covers only "and nothing afterwards". Assert over a recorded frame
  list, and expect the stronger claim to fail — in #233 it did, because it was false rather than merely
  unproven.

**Express every claim as a mutation**: *if I break this, that test fails.* A claim with no such sentence
is unverified, and the honest move is to say so at the site (`UNCOVERED, not passing`) rather than let
green stand in for it. #233's mutation ledger retired two guards built on false premises and one dead
reporting path that had cost a design round of its own.

**Check what the OBSERVER can see, not just that the state exists.** Two rounds were spent designing for
a window that no caller could be inside, because every writer and every reader of it hold the same lock.
Establishing that a window exists is half the work; the other half is whether the code being written can
ever observe it.

## Slices and steps: what may be cut

**Written after #184's slice 6 spent three design-gate rounds on its own CUT rather than its content.**
Round 1 rejected it partly on stale facts; round 2 found part A unshippable without part B; round 3
found it unshippable without part C as well. The content barely moved across those rounds, and the
conclusion was that the original undivided slice had been right.

The cause was not size. It was cutting along a **conceptual** boundary — wire / limits / TTL — and
calling it blast radius. The real dependencies ran the other way: the wire made the demand value
unbounded and only the limits bounded it; the migration left stale cross-topic entries and only the
TTL cleared them. Three mutually dependent parts. No choice of slice *size* fixes that; checking the
dependency direction before cutting does, and costs minutes.

**A cut is a claim about dependencies, and it needs the same verification as any other claim** (see
the reconnaissance section above — this is the same failure in a different place).

### The test

> A slice must be **shippable alone, leaving nothing worse.**

If that cannot be stated in one sentence with evidence, it is not a slice. Applied to the example: the
wire slice alone would have made demand values unbounded, whose first symptom is a silently dropped
publish — it fails the test on inspection, before any reviewer sees it.

**The burden of proof is on the cut, not on the whole.** Default to one slice; a division has to earn
itself. This is the opposite of how #184 was run, where dividing was the default and the divisions
were then argued about at a round each.

### Slice vs step

Two different units, and most of what gets called a slice is the second:

| | means | costs when wrong |
|---|---|---|
| **slice** | independently shippable; its own task, review and squash commit | a false independence claim, found a round at a time |
| **step** | a review round's diff inside one task | nothing — just a smaller diff to read |

The benefit wanted from fine-grained work is *reviewable increments*, and that comes from **steps**.
The cost of fine-grained *slices* is false independence. #186 shipped as four commits in one MR and
read well; #184's slice 6 shipped as nothing for three rounds. So: **fewer, larger slices; more,
smaller steps within them.**

### Do not over-correct

#184's genuinely independent slices (1, 2, 4a–4d, 5a, 5b) shipped with no cut-related churn, because
each added a capability nothing else depended on — that is what independence looks like and it is
worth having. The rule is not "bigger". It is **do not claim an independence you have not checked.**
