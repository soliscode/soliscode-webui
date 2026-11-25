# ADR-0044: auth failures are counted per refusal and audited per window, not written per attempt

**Status**: Accepted (design gate: 3 rounds, stand-in reviewer); amended by
[ADR-0053](adr-0053-audit-source-address.md) (`auth.failure.window` gains `sources`, D6) and
by #389 (`swp.handshake.refused` gains `origin_not_allowed`, D2)
**Issue**: [#266](https://gitlab.com/soliscode/soliscode-webui/-/issues/266)
**Amends**: [repository-and-audit.md §Synchronous path](../components/backend/repository-and-audit.md),
which lists "auth failures" among the events written through `writeSync` **one per event, durable
before the caller proceeds**. For a failure caused before authentication that rule is withdrawn; see
D3.

## Context

Doc 09 §Audit promises that auth failures reach the audit sink. They do not. `AuditGateway` records
session start, end and refresh, subscription revocation, command submission and outcome, and client
actions (`AuditGateway.java:166-318`), and nothing else. Since #264 the only trace of a refused HELLO
is one INFO line under a JVM-wide budget of 20 a minute (`SwpEndpoint.PRE_AUTH_LOG`). An attacker can
spend that budget and hide a real failure, such as an expired token, a wrong audience or an
unreachable JWKS, for the rest of the minute. The suppressed count is logged only on the next admitted
line, so a burst that ends is never reported.

### Facts the design rests on

| Fact | Established by |
|---|---|
| `TokenValidationException` is constructed at exactly three sites: `AuthService:170` (DENY mode), `AuthService:177` (missing token) and `OidcTokenValidator:75` (wraps **every** `Exception` from Nimbus as `"token rejected: " + message`). | `grep -rn "new TokenValidationException" server` |
| It reaches two consumers. `SwpEndpoint.onHello` (:338) sends ERROR and closes 4401, before the handshake. `SwpEndpoint.onTokenRefresh` (:389) closes 4401 "token refresh rejected", after it, on a session that has an identity. Neither consumer's failure path throws further. | `grep -n "TokenValidationException" SwpEndpoint.java` |
| Nimbus 10.9.1 distinguishes failures by type: `java.text.ParseException` (not a JWT); `BadJOSEException` and its subclasses `BadJWSException` (signature or key) and `BadJWTException`, whose subclass `ExpiredJWTException` covers `exp`; and `JOSEException` (processing, which includes the key source). | `unzip -l nimbus-jose-jwt-10.9.1.jar` |
| `AuditEvent.userId` and `sessionId` are "empty for pre-auth events". The columns are `NOT NULL`, so an empty string is the encoding. | `AuditEvent.java` javadoc; `V1__audit_event.sql:10-11` |
| The async sink has ONE bounded buffer (64k) shared by every audit event. On overflow an event is dropped and counted (`audit.dropped{reason=overflow}`). | `AsyncAuditSink.java:35, 118-119` |
| `AuditGateway` is an unconditional `@Component` with a static `instance()`. The endpoint, which the container creates, reaches it that way and null-checks it. | `AuditGateway.java:48, 145`; `SwpEndpoint.onActionLog` |
| A component that owns a scheduler creates it in its constructor and stops it in a `@PreDestroy`. | `SessionManager.java:64-98` |
| Every pre-handshake refusal goes through `SwpEndpoint.close(src, code, reason[, detail])` while `!handshaken`. The sites are `:141` (service unavailable), `:164` (malformed frame), `:170` (expected HELLO), `:324` (malformed HELLO), `:331` (unsupported version) and `:345` (unauthenticated). | `grep -n "close(src, \|close(newSocket" SwpEndpoint.java` |

## Decision

**D1. A failure has a fixed REASON, assigned where it is known, by TYPE.** `TokenValidationException`
carries a `Reason` enum. The message stays for the log; the reason is what gets counted and audited.
In metric tags and audit detail it is rendered lowercase snake_case, like the existing tags
(`Metrics.java:48-56`).

| Reason | Set at | When | Who can cause it |
|---|---|---|---|
| `not_configured` | `AuthService:170` | DENY mode | the deployment |
| `missing` | `AuthService:177` | null or blank token | anyone |
| `malformed` | validator | `ParseException`, **or** a `BadJWTException` caused by one: Nimbus wraps a payload that is not JSON (`DefaultJWTProcessor:266-274`), before the signature is checked | anyone |
| `header_rejected` | validator | any other `BadJOSEException`: plain/`alg:none`, a disallowed algorithm, a disallowed `typ` | anyone |
| `key_not_found` | validator | the key selector found no key for the token's `kid`, **or** the JWKS refetch that a miss forces was rate-limited (`RateLimitReachedException`) | anyone, by forging a `kid`; an IdP that rotated keys this server has not fetched; a JWKS key whose `use`/`alg` does not match; **and a valid token signed with a key the IdP has only just rotated in**, while forged `kid`s keep Nimbus's refetch budget (2 per 30 s) spent: it waits up to one 30 s window for the refetch that finds the new key. A forged-`kid` flood does **not** refuse tokens under a key already cached: the budget is spent only on fetches, every fetch that succeeds re-caches the JWKS with a fresh 5 min lifetime, so while the IdP answers, the flood keeps the cache fresh and it never expires starved. Measured on the shipped chain with time scaled by 1/150: no valid token was refused over 2.5 cache lifetimes, and on an idle machine a rotated key waited 50–200 ms of a 200 ms window (`OidcTokenValidatorTest` pins the first and bounds the second at five windows). An IdP that publishes a key at least one rate-limit window (30 s) before signing with it never opens the window ([#269](https://gitlab.com/soliscode/soliscode-webui/-/issues/269)) |
| `signature_rejected` | validator | `BadJWSException` (`DefaultJWTProcessor:415`, "Invalid signature") | anyone |
| `expired` | validator | `ExpiredJWTException` | a holder of a **genuinely signed** token |
| `claims_rejected` | validator | any other `BadJWTException` from the claims verifier: issuer, audience, required claims | a holder of a **genuinely signed** token |
| `validator_error` | validator | any other `KeySourceException` or `JOSEException`, e.g. `JWKSetUnavailableException`: the IdP was unreachable when asked | the IdP or the network. A forced refetch can be the occasion, but the refetch is rate-limited (30 s by default), so a flood shows as `key_not_found`, not as this. |

**The mapping is total.** The validator catches every `Exception` (`OidcTokenValidator:74`), and
anything not matched above, a `RuntimeException` from Nimbus included, is `validator_error`.

The order is most specific first, because the types nest: `ExpiredJWTException` < `BadJWTException`
< `BadJOSEException`, `BadJWSException` < `BadJOSEException`, and `RateLimitReachedException` <
`KeySourceException` < `JOSEException` (javap, 10.9.1).

**The key cases need a structural seam**, because Nimbus reports both "no matching key" and "wrong
algorithm" as a plain `BadJOSEException` (`DefaultJWTProcessor:394`), and those two mean different
things. So the validator wraps its `JWSVerificationKeySelector` in a selector of its own:
- if `!delegate.isAllowed(header.getAlgorithm())` it returns an empty list, which leads to
  `BadJOSEException` and `header_rejected`;
- otherwise it delegates, and if the delegate returns no key it throws `NoMatchingKeyException` (a
  `KeySourceException` subclass of ours), which maps to `key_not_found`;
- what the delegate throws passes through unchanged.

Rejection is unchanged: every path that refused before still refuses.

`expired` and `claims_rejected` therefore mean "signed by the IdP", which is the property that makes
them worth alerting on. Which type each real failure takes is **pinned by tests that drive each case
through `MockOidc`**: malformed, unsigned, HS256, a disallowed `typ`, an unknown `kid`, a bad
signature, expired, a wrong audience, and an unreachable JWKS. The tests are not assumed from this
table. Where Nimbus disagrees, the tests win and the table is corrected.

**D2. Two counters, never budgeted, owned by the ledger (D3) through an injected `MeterRegistry`.**
Names go in `Metrics` and doc 10's catalogue.
- `swp.handshake.refused{reason}` counts every refusal before the handshake: the endpoint's through
  `SwpEndpoint.close`, and (#389) the upgrade filter's `403` on a request to `/swp`, upgrade or not.
  `reason` is one of `service_unavailable`, `malformed_frame`, `expected_hello`, `malformed_hello`,
  `unsupported_version` and `unauthenticated`, and (#389) `origin_not_allowed`, which
  `SwpOriginFilter` counts when it answers `403` to a request on `/swp`: no socket exists, so it
  does not pass through `close()` (doc 09 §Browser-side considerations). Every pre-handshake close
  goes through `refuse(Refusal, detail)`, which counts and then calls the budgeted `close()` (#264),
  so the line and the count come from one call. The string overloads of `close()` are post-handshake
  only (3 sites); a new pre-handshake close must use `refuse()`. The call sites pass a `Refusal`
  enum instead of a bare string; it carries the code, the **wire reason (byte-identical to today's
  strings, e.g. "unsupported protocol version")** and the tag.
  - The enum covers the six pre-handshake closes only; `SwpOriginFilter` is the one caller that
    passes a tag outside it, a named constant, since its refusal has no close code or wire reason.
    The three post-handshake closes (`:395`, `:402`, `:774`) keep the string overload, because they
    are not refusals of a stranger.
  - The endpoint reads `AuthFailureLedger.instance()` at the moment it records, null-checked, and
    never caches it in `onOpen`.
  - **Not counted:** the container's 1009 frame-cap close, and a socket the client drops (EOF to
    `onError`). Neither passes through `close()`, and neither is a refusal.
  - **Best-effort:** `service_unavailable` fires when beans are missing (`SwpEndpoint:139-141`), and
    the ledger may be one of them.
- `auth.failures{phase=hello|refresh, reason}` counts every token failure, with `reason` from D1, plus
  `identity_mismatch` for `phase=refresh` (a `Reason` constant, so `ordinal()` indexing covers it; its
  `hello` cell is never used): a validly signed refresh token for another subject
  (`SwpEndpoint:398-403`), which is a session-fixation attempt.

Cardinality is bounded: 7 refusal values, and 2 phases × at most 10 reasons for auth failures.

**D3. HELLO failures are audited per WINDOW; refresh failures per event. The split follows who can
cause each.**
- **A failed HELLO can be caused by anyone.**
  - Written one per attempt, sync, each costs a durable insert per unauthenticated connection.
    Written one per attempt, async, each competes for the one buffer every other audit event shares,
    so an attacker could make legitimate records drop as `overflow`.
  - So `AuthFailureLedger`, a new `@Component` in `com.soliscode.webui.monolith`, counts them in a
    **fixed** `LongAdder[]` per phase, indexed by `Reason.ordinal()`.
  - Each tick drains every cell with `sumThenReset()`. The arrays are never replaced: replacing a
    reference would lose any increment made through the old one after it was summed. Each increment
    therefore lands in exactly one window. The `byReason` values are not a snapshot taken at one
    instant across reasons, and do not need to be.
  - Per window it writes **one** event: `action` `auth.failure.window`, severity `WARNING`, `userId`,
    `sessionId` and `appId` `""`, and `detail`
    `{"windowStartMicros","windowEndMicros","byPhase":{"hello":{…},"refresh":{…}}}` with zero reasons
    omitted. It writes nothing when the window was empty.
  - The tick is scheduled at a fixed rate with an **initial delay of one window**, never 0. A tick at
    start would run on the scheduler thread while a test is resetting and spending the shared budget,
    which is an ordering race, not an impossibility.
  - The window is `webui.audit.auth-failure-window-ms` (default 60000, and it must be > 0: the
    constructor throws, naming the property, so the server does not boot).
- **A failed refresh comes from a session that already has an identity.**
  - Refresh is reachable only after the handshake (`SwpEndpoint:156`). DEV mode never throws, and DENY
    mode never completes a handshake.
  - It is written per event, sync, as `auth.refresh.rejected` (severity WARNING), with the user,
    session and app, and `detail {"reason"}`. `identity_mismatch` included.
  - A per-endpoint latch makes it **at most once per socket**: the first rejection closes the socket,
    and any `TOKEN_REFRESH` frames already read are refused without another write, and are not counted
    either. One socket yields one refresh failure, in the meter as in the audit. The endpoint is one
    instance per connection, and `@OnMessage` is single-threaded per session, so a plain field is
    enough.
  - It is also counted in the window's `refresh` phase, so the window answers "how many, and of which
    kind" alone, and the two phases are never summed into one number.
- **Through the gateway.** Both go through `AuditGateway`. Its `recordSessionEvent` gains a severity
  parameter (it hard-codes INFO at `:213`), and its sync-then-degrade fallback is kept.
  `audit.session.fallback` is documented as covering every server-originated sync security event, not
  only session lifecycle.

**D4. The same tick reports the log budget's debt.** `LogBudget` gains `takeSuppressed()`, which
returns the count and resets it, under the same monitor as `admit()`. The ledger's tick logs it, under
the **ledger's** logger, as one INFO line: `"N pre-handshake log lines suppressed"`. Only the LIVE
ledger drains it (`instance == this`). The budget is one static per JVM
(`SwpEndpoint.PRE_AUTH_LOG`), and a JVM can hold several contexts, as the cached contexts of a test run
do. A ledger whose context is no longer the live one must not take another context's debt. So a burst that
ends is reported within one window, and #264's "never silent" holds. `LogBudget`'s javadoc ("not
before") changes to match.

**D5. Failure and shutdown, made structural.**
- `record(...)` is called on the endpoint's thread. It only increments counters and cannot throw into
  the refusal path.
- The ledger constructor-injects `AuditGateway` and `MeterRegistry`. This is a declared bean
  dependency, so Spring destroys the ledger **before** the gateway, the `auditSink` bean
  (`AuditConfiguration:24`, `destroyMethod="close"`) and the `DataSource` behind it. The order is
  enforced by the container, not by registration order.
- `@PreDestroy`:
  1. set `instance` to null **only if it is still this ledger** (`if (instance == this)`): with
     several contexts in one JVM, a closing context must not unregister the live one;
  2. `shutdown()` the scheduler, then a bounded `awaitTermination` (5 s), so a tick in flight finishes
     its write and is not interrupted mid-JDBC with its counts already drained;
  3. then one final tick on the caller's thread, so the last partial window is written. If the wait
     times out, the final tick waits for the in-flight one (`tick` is synchronized) and then drains
     what is left; a JDBC write hanging past the wait delays shutdown by as long as it hangs. A `record` that read `instance` just
     before step 1 and increments after the final drain is lost. The final tick reports the log
     budget's debt if this ledger WAS the live one, which the atomic unregister in step 1 remembers. That is best-effort at shutdown, and
     is accepted.
- The tick catches and logs anything a write throws, because a `ScheduledExecutorService` silently
  cancels a periodic task that throws.
- **Testable without time.**
  - There is a package-private constructor that takes the executor, a clock **and the `LogBudget`**,
    as `SessionManager:77-81` does, and `tick()` is package-private. The ledger's own tests drive a
    ledger they own, with a budget they own, and never touch the static one.
  - **Every** test context gets a one-hour window from
    `server/webui-monolith-app/src/test/resources/application.properties`. Main ships only
    `application.yaml`, so nothing is shadowed. A per-class property would cover only that class's
    context, while the other cached contexts in the same surefire JVM keep ticking at 60 s.
  - An IT that asserts the ledger's counts or audit rows must use a context **only it creates**, as
    `SwpAuthIntegrationTest` does with its own `webui.metadata.bundled`. In a context reused from the
    cache, the static `instance` can be another context's ledger, or null after an `AFTER_CLASS`
    close, which is the same static pattern as `AuditGateway.instance()`.
  - The test `application.properties` loses to profile files: a window set later in
    `application-dev.yaml` would override it for every `dev`-profile test context. The file says so.
  - Together with the `instance == this` guard, that keeps any tick off the shared budget while
    `SwpAuthIntegrationTest.refusalsBeforeTheHandshakeShareABoundedLogBudget` asserts its
    "(2 similar lines suppressed)" suffix.
- **Each claim is a mutation.** Each of these mutations must turn a test red:
  - drop the increment in `close()`;
  - replace the arrays instead of `sumThenReset`, with a concurrent test asserting that the sum over
    windows equals the number recorded;
  - write an empty window;
  - drop the final tick;
  - drop the suppressed-count flush;
  - map the unknown-`kid` case to `header_rejected`;
  - drop the refresh latch: **UNCOVERED, not passing.** Removed, the IT that sends two refusals in
    flight still sees one row, because Tomcat stops dispatching a closing socket's frames, and there is
    no `SwpEndpoint` unit harness. The site says so (`SwpEndpoint.refreshRejected`);
  - an initial delay of 0 (the ledger's unit test pins the delay it schedules with);
  - drop the `instance == this` guard on the drain, with a test of two ledgers sharing a budget in
    which only the live one takes it.

### Not in this decision

- **Source IP.** Doc 09 §Audit says audit events carry "source IP". No event written today does, and
  adding it means the container's remote address, a forwarded-header policy, a new `AuditEvent` column
  and a migration. That is
  [#268](https://gitlab.com/soliscode/soliscode-webui/-/issues/268), decided in
  [ADR-0053](adr-0053-audit-source-address.md).
- **The post-handshake lines listed in #266.** These are the WS_PUT id at DEBUG, `ResumableSession`'s
  `tableRef` at INFO, and a malformed frame after the handshake reaching `onError`'s WARN. They are
  another blast radius, so they go in their own issue:
  [#267](https://gitlab.com/soliscode/soliscode-webui/-/issues/267).

## Consequences

- A real auth failure can no longer be hidden by spending the log budget. It is counted the moment it
  happens, with its reason, and audited within one window.
- An attack costs the audit table one row per window **per server instance**, however many attempts
  it makes.
- The audit sink's shared buffer is never used per attempt.
- **Amended in the same change:**
  - repository-and-audit.md §Synchronous path (:109, :113);
  - doc 09 §Server-side hardening (#264's budget bullet) and §Audit (source IP absent; per-window
    HELLO failures);
  - doc 10's metric catalogue and audit actions;
  - the ADR index;
  - `LogBudget`'s javadoc.
