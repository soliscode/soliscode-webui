# ADR-0015 — Versioning and Compatibility Rules

**Status**: Accepted
**Date**: 2026-06-12

## Context

Three things version at different speeds: the **codebase** (server + client + tooling, released
together from one monorepo), the **wire protocol** (SWP — clients and servers of different builds
must interoperate during rolling upgrades), and the **metadata schema** (Application Definitions
are deployed at runtime, independently of binaries — O4). The operational requirements are
strict: rolling server upgrades with at most one reconnect/resume cycle per client (O1, L9);
mixed server/adapter versions on the bus mid-rollout; database migrations that old code can run
against; and clients that update on *their* schedule (content-hashed assets, refresh prompted,
forced only for security — [11-deployment-and-operations](../system/11-deployment-and-operations.md)).
Q3 makes documented compatibility rules with cross-version CI tests normative.

## Decision

- **One semantic version for the repo release.** All Maven artifacts and `@soliscode/*` packages
  version in lockstep (`vX.Y.Z` tags trigger publish); Changesets-style per-package versioning is
  deliberately not used while versions are locked
  ([12-monorepo-layout](../system/12-monorepo-layout.md)).
- **Protocol version and metadata schema version evolve independently** of the release version,
  and more slowly. The protocol version (`major.minor`) is negotiated in `HELLO`
  ([08-protocol](../system/08-protocol.md)); Application Definitions carry their schema version
  and are validated by the Metadata Service.
- **N±1 minor interop** is the compatibility contract at every seam that crosses a rollout
  boundary:
  - **Protocol (Client ↔ UI Server)**: servers support the current and previous minor within a
    major. New optional fields = minor bump (Protobuf-safe, unknown fields ignored per
    ADR-0004); breaking changes = major bump with dual-version support through one release
    cycle. Unknown message types get `ERROR{UNSUPPORTED_TYPE}` without closing.
  - **Bus schema (UI Server ↔ Adapter Server)**: the internal Protobuf encoding versions with
    the protocol module under the same additive-minor rules, so mixed-version tiers coexist
    mid-rollout.
  - **Database**: Flyway migrations are **expand/contract** — version N runs correctly against
    N+1's expand phase; contract (dropping old columns/tables) lands only after no N instance
    remains (ADR-0010).
- Together these rules are what make the rolling-upgrade procedure of doc 11 safe: drain,
  reconnect, resume-or-gap, with old and new versions live simultaneously.

## Alternatives considered

- **Lockstep everything (protocol/schema version = release version).** Rejected: would imply a
  protocol change every release, forcing clients and Application Definitions to re-certify
  constantly; in reality the protocol and metadata schema change rarely and must say so
  explicitly.
- **Independent per-package/per-module versions.** Rejected for now: real version independence
  multiplies the compatibility matrix and release bookkeeping for a solo developer (A10) with no
  external consumers yet; the monorepo releases as one unit. Revisit if artifacts gain
  independent consumers.
- **No formal compatibility window ("upgrade everything atomically").** Rejected: atomic
  upgrades of a multi-tier system contradict O1/O3 — some mixed-version operation is physically
  unavoidable during any rollout; refusing to define it just makes it undefined.
- **N±2 or longer support windows.** Rejected: each supported version widens the cross-version
  test matrix (Q3) quadratically; N±1 minor is the minimum that makes rolling upgrades safe and
  is therefore the contract.

## Consequences

**Positive**: one version to reason about for releases; protocol/metadata stability is an
explicit promise rather than an accident; rolling upgrades, mixed-version bus operation, and
runtime metadata deployment all rest on stated, tested rules; Protobuf's additive-field model
does most of the mechanical work.

**Negative**: discipline costs — every protocol/bus/schema change must be classified
(additive-minor vs breaking-major) and breaking changes pay a dual-support release cycle;
expand/contract migrations take two releases to finish removing anything; the cross-version CI
matrix (current vs previous minor, both directions) is a permanent build cost.

**Follow-up obligations**: cross-version client/server protocol tests in CI (Q3,
[13-testing-strategy](../system/13-testing-strategy.md)); a compatibility-classification
checklist in the MR template for changes under `protocol/`, transport encodings, and Flyway
migrations; metadata schema version validation with clear errors on unsupported versions; buf
breaking-change detection wired into the `codegen` CI stage.

## Amendment 2026-11-01: the handshake refusal is stable across majors (#319)

A server refuses a `HELLO` whose protocol major it does not speak, with `ERROR{UNSUPPORTED_VERSION}`
and the close reason `unsupported protocol version`
([08-protocol](../system/08-protocol.md), §Versioning and compatibility). That refusal is only ever
seen across a major bump, so it has to be understood by a peer of the other major. A major bump
therefore keeps these wire-stable, whatever else it breaks: the `Frame` envelope, `HELLO.proto`
(`ProtocolVersion`), the `ERROR` message, and the refusal close reasons. The client recognises the
refusal by the `ERROR`, or by the close reason alone when it cannot decode the `ERROR`.
