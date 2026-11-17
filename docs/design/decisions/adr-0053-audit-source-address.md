# ADR-0053: audit events record the socket's source address, resolved by the container's forwarded-header policy

**Status**: Accepted (design gate: 3 rounds, stand-in reviewer; Codex design review owed, #308).
Amended 2026-11-16 for #352: a `session.resume` row, and one address field on the session (see the
amendment at the end).
**Issue**: [#268](https://gitlab.com/soliscode/soliscode-webui/-/issues/268)
**Amends**: [ADR-0044](adr-0044-auth-failures-counted-and-audited-per-window.md) (D6 adds sources to
`auth.failure.window` and a second structure to the ledger); doc 09 §Audit (which says, since ADR-0044,
that source IP is not recorded yet);
[repository-and-audit.md §Audit pipeline](../components/backend/repository-and-audit.md) (the
`audit_event` columns); doc 10 §Audit (`auth.failure.window`'s detail); doc 11 (a deployment setting).

## Context

Doc 09 §Audit promised that security events reach the audit sink "with user, session, source IP, and
server timestamps". No event carries an address: `AuditEvent` has no field for one and `audit_event`
no column (`V1__audit_event.sql`). ADR-0044 amended doc 09 to say so, pending this.

### Facts the design rests on

| Fact | Established by |
|---|---|
| Tomcat 11's WebSocket implementation exposes **no** remote address: no class in `tomcat-embed-websocket-11.0.26` reads `getRemoteAddr` or names a remote-address user property, and `jakarta.websocket.server.HandshakeRequest` has no accessor for one. The issue's premise ("Tomcat exposes it in the session's user properties") is wrong. | `grep -rlaE "getRemoteAddr\|RemoteAddress\|remoteAddress"` over the unpacked jar: no match |
| Tomcat builds the `HandshakeRequest`'s headers from the `HttpServletRequest` that reaches `WsFilter`, and gives each upgrade its own `WsPerSessionServerEndpointConfig`, whose user properties become the `Session`'s. | `javap -c UpgradeUtil` (`new WsPerSessionServerEndpointConfig`, then `new WsHandshakeRequest(HttpServletRequest, …)`, then `modifyHandshake`); probe below |
| A Spring-registered servlet `Filter` runs before Tomcat's `WsFilter` (which Tomcat maps with `isMatchAfter=true`), so a wrapper it passes down is the request the handshake reads. | probe: a header added by the wrapper appeared in `modifyHandshake`'s `request.getHeaders()` and in `Session.getUserProperties()` at `@OnOpen` |
| With the default `server.forward-headers-strategy` (`none`), `X-Forwarded-For` is ignored: `getRemoteAddr()` is the TCP peer. With `native`, Tomcat's `RemoteIpValve` (run before any filter) replaces it: `X-Forwarded-For: 203.0.113.9` from 127.0.0.1 gave `203.0.113.9`; `203.0.113.9, 198.51.100.7` gave `198.51.100.7` (the rightmost hop not in `internal-proxies`). | probe, both strategies |
| Under `native`, the valve passes a junk value through **verbatim**: `X-Forwarded-For: <script>xxx…` (208 characters) became `getRemoteAddr()`. | probe |
| Spring Boot sets the strategy to `native` **by itself** on a detected cloud platform, Kubernetes included (`CloudPlatform.KUBERNETES`, from `KUBERNETES_SERVICE_HOST`): `CloudPlatform.isUsingForwardHeaders()` is `true` unless a platform overrides it. The valve's default `internal-proxies` trusts every RFC 1918, CGNAT, IPv4 and IPv6 loopback and link-local, and IPv6 ULA peer, which in a pod network is every peer. | `javap -c CloudPlatform` (spring-boot 4.1.1: `isUsingForwardHeaders` is `iconst_1; ireturn`); Tomcat `RemoteIpValve` docs |
| The server-originated, session-scoped audit writes are: `session.start` (`SwpEndpoint:527`), `session.end` (`:949`), `auth.refresh.rejected` (`:1040`), `subscription.revoked` (`SubscriptionRejects:65`, called from `ResumableSession` on a token refresh or a rebind), `subscription.refresh` (`ResumableSession:1659`) and `command.submit` (`CommandRouter:223, 255, 287`, from the `CommandContext` built at `SwpEndpoint:407`). Client `ACTION_LOG` rows are written at `SwpEndpoint:420`. `command.outcome` and `auth.failure.window` have no session. | `grep -rn "recordSession\|recordSubscriptionRevoked\|recordTokenRefreshRejected\|recordRefresh(\|recordActions(\|captureSubmission" server --include='*.java'` |
| A session outlives its socket: `ResumableSession.rebindAndReauthorize` binds a new socket on RESUME, and its revocation sweep runs after the new socket is bound. | `ResumableSession.java:370-420` |
| A revocation is DECIDED under `lifecycleLock` and AUDITED after it is released (`rejects.unauthorized`, `ResumableSession:413` on rebind, `:503` in `reauthorizeNow`), which is why the roles are handed in as `decidedUnder` rather than re-read (`SubscriptionRejects:56-61`). `reauthorizeNow` decides nothing while detached (`if (closed \|\| !bound) return`, `:498`). | `sed -n 370,415p;480,505p ResumableSession.java` |
| Spring Boot's third strategy, `framework`, installs Spring's `ForwardedHeaderFilter` at `HIGHEST_PRECEDENCE`, which takes the **leftmost** `X-Forwarded-For` value and has no trusted-proxy list. | `javap -c ForwardedHeaderUtils` (spring-web 7.0.9): `parseForwardedFor` → `getFirst("X-Forwarded-For")` → `getLeftMostValue` |
| Tomcat's handshake reads headers only through `getHeaderNames()` and `getHeaders(name)`, never `getHeader`. | `javap -c WsHandshakeRequest` (11.0.26) |
| Spring Boot installs `RemoteIpValve` whenever `server.tomcat.remoteip.protocol-header` or `remote-ip-header` has text, **or** the strategy is (or is deduced to be) `native`: under the shipped `none`, setting `protocol-header` alone (to get `isSecure()` back) installs a valve that reads `X-Forwarded-For` and trusts every private peer. | `javap -c TomcatWebServerFactoryCustomizer` (spring-boot-tomcat 4.1.1), `customizeRemoteIpValve`: `hasText(protocolHeader) \|\| hasText(remoteIpHeader) \|\| getOrDeduceUseForwardHeaders()` |
| `CloudPlatform.getActive` honours `spring.main.cloud-platform` before detecting, so a test can boot "as Kubernetes". | Spring Boot `CloudPlatform` |
| Migrations from `webui-audit` and `webui-repository-sql` share one Flyway location and version sequence (V1 audit, V2–V4 repository-sql). | `find server -name 'V*__*.sql'`; `FlywayMigrations.MIGRATION_LOCATION` |

## Decision

**D1. The address is the upgrade request's `getRemoteAddr()`, captured before the handshake.** A servlet
filter wraps every request so that one header carries `getRemoteAddr()`. Its name is a fixed prefix plus
a random suffix generated once per boot (`SecureRandom`) and shared by the filter and the endpoint's
`ServerEndpointConfig.Configurator`. The wrapper answers `getHeaders` and `getHeaderNames` for that name
itself, so a copy the client sent is dropped. A client cannot know the name, and a request the filter
did not wrap (mis-wiring, a pattern that misses `/swp`) therefore has no such header: the address is
`''`, never a client value. No code logs the header name or the handshake's header names, since a
leaked name loses that defence. The configurator copies the header, normalised and validated (D3), into the
per-session config's user properties. That is the only reader of the header, and the session's user
property is the only place the address is read from afterwards.

**D2. Whether `X-Forwarded-For` is trusted is the container's policy; it ships off, and the check is
on what is installed, not on a property.** The server does not parse forwarded headers itself.
`application.yaml` sets `server.forward-headers-strategy: none` explicitly, so Kubernetes' automatic
`native` does not silently turn on trust of a client-writable header. Trust is on exactly when Tomcat's
`RemoteIpValve` is in the engine's pipeline: under `native`, or under any strategy once a
`server.tomcat.remoteip.*-header` property is set (Facts). An operator behind a reverse proxy turns it on
and narrows `server.tomcat.remoteip.internal-proxies` to the proxy's addresses (doc 11). Before the
connector starts, the server inspects what is actually installed:

- a `ForwardedHeaderFilter` (the `framework` strategy, or one added by hand), as a bean or wrapped in a
  `FilterRegistrationBean`, which takes the leftmost value with no trusted-proxy list so any client
  could write its own address: **boot is refused**;
- a `RemoteIpValve` among the Tomcat factory's engine valves (read by a `WebServerFactoryCustomizer`
  ordered after Spring Boot's), while `server.tomcat.remoteip.internal-proxies` was never set: boot
  continues with a WARN naming doc 11. The check is whether the property was set, not a comparison
  with the default: Spring Boot always installs its own default list (it differs from Tomcat's as a
  string), and a CIDR list reads back in another form.

With no valve behind a proxy, the recorded address is the proxy's: wrong, but never forged.

**D3. The value is normalised, validated and bounded where it enters.** A value over 64 characters is
`invalid` before anything else. Then normalisation: a
`[v6]` or `[v6]:port` form loses its brackets and port, and an `a.b.c.d:port` form (one colon, dots
before it) loses its port. The result is recorded only if it is at most 64 characters of an IP literal's
alphabet (hex digits, `.` and `:`, with an optional `%` zone of `[A-Za-z0-9_.-]`) and contains a `.` or
`:`. Anything else is recorded as `invalid`, and an absent value as `''`. This is not a full parse, on
purpose: it has no DNS path, and it is enough that no value can carry markup, whitespace or a control
character, or exceed the column. A malformed bracket form or a non-digit port is not normalised and so
fails validation: `invalid`. `::ffff:a.b.c.d` and `a.b.c.d` stay distinct strings.

**D4. One nullable-free column.** Migration `V5__audit_event_source_ip.sql` adds `source_ip
VARCHAR(64) DEFAULT '' NOT NULL`. `AuditEvent` gains `sourceIp`, after `sessionId`; existing rows read
`''`, the same encoding as an absent user or session.

**D5. Which rows carry it.** Every row written for a session carries the address of the socket the
event belongs to:

- `session.start`, `session.resume` (since #352), `session.end`, `auth.refresh.rejected`,
  `command.submit` and client `ACTION_LOG` rows: the socket the frame arrived on (the endpoint's own
  socket).
- `subscription.revoked`: the socket the revocation was **decided** for: the new socket on a rebind
  (its sweep runs while `this.socket` is null), the bound one on a token refresh or `reauthorizeNow`. It
  is read from that socket's own user property under the deciding `lifecycleLock`, and handed out with
  `decidedUnder`, exactly as the roles are, so a rebind racing the audit cannot change it.
- `subscription.refresh`: the socket the outcome is written to. The socket is read once, written to,
  and the address taken from that same socket's user property, so it is exact by construction.

- `command.outcome` and `auth.failure.window` carry `''`: no one socket.

~~The session keeps no address field of its own: every read is `SourceAddress.of(socket)` on a socket
already in hand.~~ Amended for #352: the session keeps one, `lastBoundAddress`, read only for
`session.resume`'s `previousSourceIp`; see the amendment at the end.

**D6. `auth.failure.window` counts its sources, with a structure an attacker cannot blind.** Each failure
(both phases) is counted against its socket's address in a Space-Saving summary of 1024 counters: a new
address takes a free counter, or, when all are taken, the minimum counter's, inheriting its count plus
one. Any address with more than 1/1024 of a window's failures is guaranteed to be held, and its count is
over-estimated by at most the evicted minimum. So filling the table from many addresses does not hide a
heavy hitter. The summary is updated and drained under one short lock that `tick()` also takes; its
cost (an O(k) minimum scan on eviction) is small next to the upgrade and HELLO decode that precede every
failure, and a stream-summary can make it O(1) if measurement says so. ADR-0044's per-reason cells are
untouched and stay exact. The detail gains
`sources: {distinct, top: [{address, count}], saturated?}`: `distinct` counts the distinct addresses seen
until the summary first evicts, then `saturated: true` is set and `distinct` reports 1024. `top` is the
five largest counts, ties broken by address order. `''` and `invalid` are counted like any address.
Counts are exact while not saturated; after, each `top` entry also carries `error`, the count it
inherited, so `count - error` is its guaranteed floor.

## Alternatives considered

- **Read the address from Tomcat's session.** It is not there (Facts).
- **Parse `X-Forwarded-For` in the server.** This would duplicate the `RemoteIpValve` policy, and trust
  would then be configured in two places that can disagree. Rejected for the container's policy, set
  once.
- **Pass it on a `ThreadLocal` from the filter to `modifyHandshake`.** That works only while the
  handshake runs on the filter's thread, an ordering this design would then depend on. The header
  wrapper has no such dependency.
- **A fixed header name.** Safe only while the filter wraps every upgrade; mis-wired, the configurator
  would read a client-sent copy. Rejected for a per-boot name (D1).
- **Leave the cloud-platform default (`native` on Kubernetes).** Trust would then turn on with no
  operator decision, for every in-cluster peer. Rejected.
- **First-come tracking of N addresses.** Filled by N cheap addresses, it never sees the heavy hitter
  that follows. Rejected for Space-Saving (D6).
- **One address for `auth.failure.window`.** A window aggregates many sockets, so no single address is
  true. Rejected for the bounded summary.

## Left out on purpose

- **A `session.resume` row.** `session.start` is written only on create, so a RESUME from a new address
  shows only as later rows carrying a different `source_ip`. A resume is authenticated, so a sync row
  would not be the attacker's to multiply, but it is a new event, not an address on an existing one:
  [#352](https://gitlab.com/soliscode/soliscode-webui/-/issues/352). (Since added: see the amendment
  below.)
- **A full IP parse.** D3 bounds the value; it does not prove it routable.

## Verification

The tests, each paired with the mutation that should break it:

- A socket's `session.start` row records the client's address: drop the filter's wrapping and it is `''`.
- A client-sent copy of the header is not recorded: delegate the wrapper's `getHeaders(name)` to super
  for that name (or stop filtering it from `getHeaderNames`) and, with the name made known to the test,
  it is.
- A request the filter did not wrap records `''`, never a client value: the configurator test hands it
  a handshake whose headers carry a guessed name.
- Under `native`, `X-Forwarded-For` from a trusted peer is recorded. Under the shipped default with
  `spring.main.cloud-platform=kubernetes` it is not: remove the `application.yaml` line and that test
  fails.
- A registered `ForwardedHeaderFilter` refuses boot: drop the check and the context starts.
- `none` plus `server.tomcat.remoteip.protocol-header`, and `native`, each with the default proxies, WARN;
  with `internal-proxies` narrowed, no WARN: remove the check, or key it on the strategy property, and
  the `none` + `protocol-header` case does not WARN.
- A junk forwarded value records `invalid`, and `ip:port` / `[v6]:port` record the bare address: weaken
  the alphabet check or the normalisation and they do not.
- The window's `sources`: the eviction keeps a heavy hitter that arrives after 1024 others, the top-five
  order and tie-break, and `saturated`, in the ledger's unit test; first-come tracking fails it.
- A rebind's revocation records the NEW socket's address: read it from the old socket and the test
  that resumes from a second address records the first. (Each socket gets its own address through
  `X-Forwarded-For` under `native` from the trusted 127.0.0.1, since macOS loopback has one address.) The race between decision and audit is not
  placeable by a socket test; it is closed structurally (the read is under the deciding lock) and the
  site says UNCOVERED.
- The migration runs on H2 and PostgreSQL (the sink contract test).

## Consequences

- Every session-scoped security row says where it came from, as far as the deployment's proxy policy
  can tell.
- Behind a proxy, a deployment that does not configure the strategy records the proxy's address. Doc 11
  says how to configure it.
- On Kubernetes, `request.isSecure()` no longer follows `X-Forwarded-Proto` by default, so the
  monolith does not emit HSTS behind a TLS-terminating proxy. Doc 11 already makes that the proxy's
  job.
- An IP address is personal data. It is held for the audit table's existing retention (doc 10).
- `audit_event` gains a column, `AuditEvent` a field, and `CommandContext` and `CommandAudit.Submission`
  a `sourceIp`.

## Amendment 2026-11-16: a successful RESUME writes `session.resume` (#352)

A RESUME rebinds a retained session to a new socket, perhaps from a new address (a stolen resume token,
say). It now writes its own row, so the move is explicit rather than inferred from later rows.

| Fact | Established by |
|---|---|
| The only successful-resume site is `SwpEndpoint.onHello`'s resume branch (`resumeSession`, since #358): `SessionManager.resume` returns non-null only after `ResumableSession.rebindAndReauthorize` succeeded, and that is its only caller. A foreign, expired or torn-down token falls through to `create`, which writes `session.start`. | `grep -rn "rebindAndReauthorize(\|sessions().resume(" server --include='*.java'` |
| A resume normally arrives after the old socket closed: `detach` nulls `this.socket`, so the previous socket's address cannot be read from a socket in hand. A resume can also race a stale close, finding the old socket still bound (`rebindAndReauthorize`'s own comment). | `ResumableSession.detach`, `rebindAndReauthorize` |

- **The row.** `session.resume`, INFO, on the sync (durable) path through the same `recordSecurityEvent`
  as `session.start`, so a sink failure degrades to async and counts `audit.session.fallback`. It carries
  the session's id, the resuming subject, the trusted app id, and as `source_ip` the NEW socket's address
  (D5: the socket the frame arrived on). `detail: {previousSourceIp}` is the address of the binding the
  resume replaced. Best effort, like `session.start`: an audit failure does not refuse the resume.
- **Where it is written: after the replay, not before.** `session.start` is written before the WELCOME,
  where nothing can stream, since a new session has no subscriptions. A resumed session has: once
  `rebindAndReauthorize` binds the new socket, a conflation flush can write a DELTA to it, and flushes
  are held off only inside `resume()` (`conflation.excludingFlushes`). A DELTA sent in between goes out
  ahead of RESUMED and is replayed again after it, and deltas are rank-based. That window exists today
  for microseconds; a sync JDBC insert in it would stretch it to the audit sink's latency, seconds in a
  pool stall. So the row is written once `resume()` has returned or thrown, in a `finally`, from the
  values already in hand. Thrown matters: a replay write throws `UncheckedIOException` when the peer
  drops mid-replay, after the rebind has happened, and the holder of a stolen token could otherwise
  read the replay and drop the connection to avoid the row. `recordSecurityEvent` catches its own
  failures, so the write masks no exception. Being best effort, the row gates nothing, so writing it
  earlier would buy no durability.
- **The previous address, and D5's "no address field".** The old socket has normally closed by the time
  a resume arrives (`detach` nulls `this.socket`), so its address cannot be read from a socket in hand.
  The session keeps one field, `lastBoundAddress`: the address of the socket last bound, set with the
  socket under `lifecycleLock` by `bind` and `rebindAndReauthorize`, and NOT cleared by `detach`, since
  the detached case is the common one. `rebindAndReauthorize` reads the old value and writes the new one
  in the same critical section that swaps the socket. It is distinct from the existing `boundAddress()`
  method, which reads `this.socket` and is `""` while detached; that method and its two callers (the
  refresh and `reauthorizeNow` sweeps, both run while bound) are unchanged.
- **The return shape.** `rebindAndReauthorize` returns `@Nullable String`: the replaced binding's
  address, or `null` when the session was torn down concurrently (where it returned `false`). `""` is a
  valid previous address (a socket the filter did not wrap), never the failure signal.
  `SessionManager.resume` returns `@Nullable SessionManager.Resumed`, a record of the session and that
  address; `null` still means fall back to `create`.
- **Racing resumes (#237).** Because the read-and-replace is in the socket swap's critical section, the
  rebinds form a chain: each one's `previousSourceIp` is the address the rebind before it bound. The
  order is rebind order. Row order may differ: each row's timestamp is taken after the lock, so two
  racing rows can carry timestamps the other way round, while the links stay correct. The atomicity is
  structural: no socket test can place two rebinds inside one another, so the site says UNCOVERED; the
  sequential chain is tested (below).
- **Not a client action.** `session.resume` is not in `AuditGateway.CLIENT_ACTIONS` nor in
  `metadata/vectors/audit/action-ids-v1.json`, so a client that sends it in `ACTION_LOG` is recorded under
  `action.unknown`, like a forged `session.start`.
- **Volume.** One row per successful resume, each needing a valid access token and the session's
  unguessable resume token for the same subject: no more than a client can already cause with fresh
  HELLOs, each of which writes `session.start`.

Verification, each with the mutation that breaks it:

- The resume-from-a-second-address test records one `session.resume` row with `source_ip` the second
  address and `previousSourceIp` the first: return the new address as the previous one, or skip the
  write, and it fails.
- A second resume, from a third address, names the first resume's address as its previous one, not the
  session's first: leave `rebindAndReauthorize` without updating `lastBoundAddress` and it fails.
- UNCOVERED, said at the site: that the write follows `resume()`, and that a replay which throws still
  writes it. Placing a DELTA inside the window would need a held sync write and a flush timed into it,
  and failing a replay write after RESUMED would need a socket that fails on cue; the endpoint has no
  seam for either. The site is a `try`/`finally` of two statements, with the reason beside it.
- A forged `session.resume` in `ACTION_LOG` is bucketed under `action.unknown`: add it to
  `CLIENT_ACTIONS` and it fails.
- A failed resume (an unknown token) writes no `session.resume`, only `session.start`: write the row
  on the fall-through to `create` as well and it fails.
