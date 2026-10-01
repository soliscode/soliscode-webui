# 11 — Deployment, Scaling, Rolling Upgrades, Failure Recovery

## Packaging and portability (A3, ADR-0001)

Deliverables per release:

- OCI images: `webui-server` (UI-server role), `webui-adapter` (adapter role), `webui-monolith`
  (both roles, in-proc transport), `webui-web` (static client assets behind any web server/CDN).
- Reference deployments in `deploy/`: `compose/` (single-node, dev/small), `k8s/` (Helm chart —
  reference, not requirement), `systemd/` (plain-VM units + LB notes).
- Configuration: environment variables + mounted config files (Spring config tree); no
  platform-specific APIs in application code. Service discovery needs are minimal by design:
  UI servers need the bus and the database; adapters need the bus and their sources; clients
  need one LB hostname.

## Deployment topologies

| Topology | Use | Components |
|----------|-----|------------|
| **Monolith** | Dev, CI, small deployments | `webui-monolith` + H2/PostgreSQL; no bus |
| **Two-tier** | Production | N × `webui-server` behind LB (WebSocket-capable, session affinity), M × `webui-adapter` (grouped by `adapterGroup`), Kafka, PostgreSQL, IdP, observability stack |

Load balancer requirements: WebSocket upgrade support, session affinity (cookie or source-hash),
long idle timeout (> heartbeat interval), connection-drain support.

## Scaling (O2)

- **UI servers**: stateless except in-memory sessions/materialized tables → add instances behind
  the LB; no peer config (bus subscription is demand-driven). Scale signal: heavy-session count,
  writer queue saturation, view-engine CPU.
- **Adapters**: scale per `adapterGroup`; Kafka-consumer sources scale via consumer groups;
  singleton-by-nature sources (a REST poller) run active/standby within the group (leader via a
  bus lease with heartbeat TTL and fencing epoch — see
  `components/backend/plugin-host.md`).
- **Dynamic scalability**: scale-out is config-free; scale-in drains first (below). Autoscaling
  hooks = the metrics above; actual autoscaler is platform-specific (HPA in the K8s reference).
- **Client assets**: static, immutable, content-hashed → any CDN/web server scales trivially.

## Rolling upgrades (O1)

Server-side, per instance, orchestrated by the platform (the contract is platform-neutral):

1. Instance marked **draining**: readiness goes false (LB stops new connections); existing
   sessions keep working.
2. Instance sends `BYE{DRAINING, retry_after}` to its sessions in randomized waves (avoids
   thundering herd); clients reconnect through the LB to healthy instances and **resume** —
   different instance ⇒ per-subscription `GAP` ⇒ automatic re-snapshot (≤ L9 + snapshot time;
   data continuity is preserved visually via stale-marking, never silent loss).
3. After wave completion or drain timeout, instance stops; new version starts; readiness gates on
   warm state (bus connected, metadata loaded).

Compatibility contract that makes this safe (ADR-0015): N and N±1 minor versions interoperate —
protocol (client↔server), bus schema (server↔adapter), and database (Flyway migrations are
expand/contract: new version runs against old schema's contract phase).

**Client releases**: assets are content-hashed; `index.html` cut-over is the release. Running
clients are notified (`NOTIFICATION{event_class=client.update}`) and prompted to refresh at a
convenient moment; old asset versions remain served during the overlap window. Forced refresh
only for security fixes.

**Metadata releases** are independent of binaries (O4, doc 07).

## Failure recovery

| Failure | Behavior | Bound |
|---------|----------|-------|
| Client transient disconnect (≤ resume buffer) | Reconnect → `RESUMED{CONTINUOUS}` replay | < 1 s (L9) |
| UI-server crash | LB routes reconnects to peers; resume token unknown ⇒ `GAP` ⇒ re-subscribe + snapshot; commands in flight: client receives no ack → status `UNKNOWN`, surfaced to user (no silent retry of non-idempotent commands) | interactive < 5 s (O3) |
| Adapter crash | Group peer takes over (consumer group / lease); `TABLE_STATUS{STALE}` flows to clients during gap; sequence numbers let view engines detect missed records ⇒ re-snapshot affected tables | staleness visible < 1 s |
| Bus partition unavailable | Affected tables marked stale end-to-end; UI servers serve last-known data with stale flags; recover via snapshot-then-deltas on bus recovery | visible immediately |
| Database down | Sessions continue (auth, streaming, commands unaffected); workspace/settings/audit degrade: writes buffer (bounded) and surface "settings not saved" UX; audit overflow alarms (Q4) | streaming unaffected |
| IdP down | Existing sessions live until token expiry grace; new logins fail with clear status page | — |
| Full restart (disaster) | Order: DB → bus → adapters → UI servers → clients auto-reconnect; workspaces restore from DB (L7/L8) | RTO = infra restart time |

State inventory (what can be lost, and what owns it):

- **Durable (DB)**: metadata versions, workspaces, settings, user color themes (ADR-0017), audit. Backed up per standard
  PostgreSQL practice (operator-owned).
- **Replayable (bus)**: record streams; retention sized ≥ resume horizon + snapshot fallback.
- **Ephemeral (UI-server memory)**: sessions, resume buffers, materialized views — by design
  recoverable via reconnect + re-snapshot, never authoritative.

## Environments and config promotion

`dev` (monolith, H2, simulator sources) → `staging` (two-tier, scaled-down, full observability,
load tests run here) → `prod`. Same images everywhere; behavior differences are config only.
Application Definitions promote through the same pipeline as code (version-controlled JSON,
published via the Metadata Service API) with environment-specific source configs resolved by
placeholders (doc 07).

## Security headers (the reverse proxy's job)

doc 09 §Server-side hardening requires the app shell to be served with a strict CSP. **In the
two-tier topology nothing in this repo serves the shell**, so the reverse proxy / ingress in front
of it must emit the policy. Locally the Vite dev and preview servers do it, from the same builder,
so what you develop against is what production should carry.

**App-supplied assets must be served from the shell's origin.** Metadata asset refs — icon
`{asset}`, `sounds[].default`, a `soundRef` setting's `default` — are same-origin relative paths
(ADR-0026) and resolve against whatever origin served the page, which under `img-src 'self'` was
already the only origin they could load from. So publishing metadata that references
`icons/x.svg` has a second step: deploy `icons/x.svg` alongside the client bundle. If the bundle is
CDN-hosted, the assets belong on the CDN with it. A cross-origin ref is refused at publish rather
than failing silently in the browser.

Generate the exact header rather than transcribing it — the source of truth is
[`tools/csp/csp.mjs`](../../../tools/csp/csp.mjs), and the deployment-specific parts are the SWP
WebSocket origin(s) and the IdP origin(s):

```sh
node -e "import('./tools/csp/csp.mjs').then(m => console.log(m.buildCsp({
  wsOrigins: ['wss://swp.example.com'],
  idpOrigins: ['https://idp.example.com'],
})))"
```

### Client build-time configuration

The shell bakes these in at bundle time, so they are **build** inputs and not runtime settings — a
rebuild is required to change one, and that is deliberate for the first of them.

| variable | what | default |
|---|---|---|
| `VITE_SWP_URL` | the SWP gateway, e.g. `wss://swp.example.com/swp` | `ws://<page host>:8080/swp`, derived at runtime |
| `VITE_OIDC_*` | the IdP endpoints, client id and redirect URIs | unset ⇒ dev mode |

`VITE_SWP_URL` **must stay build-time.** The SharedWorker only honours a window-supplied URL whose
origin is on an allowlist baked into its own bundle, because the access token is sent in HELLO to
whatever URL connects — so a runtime source for the address, or for the allowlist, would let page or
injected code point the token elsewhere. It also drives the dev/preview server's `connect-src`, so one
value moves the socket, the allowlist and the policy together (ADR-0025 §4).

Changing it needs **every tab closed**, not a reload: a SharedWorker from the previous build keeps the
old allowlist and refuses the new URL with `connection endpoint not allowed`.

In production the proxy builds the policy itself with `buildCsp({ wsOrigins: [...] })` above, so the
gateway origin appears in two places — the bundle and the proxy config — and they must agree.

Which yields, for that example:

```
default-src 'none'; script-src 'self'; script-src-attr 'none'; style-src 'self' 'unsafe-inline';
img-src 'self'; font-src 'self'; media-src 'self';
connect-src 'self' wss://swp.example.com https://idp.example.com;
worker-src 'self'; manifest-src 'self'; frame-src 'none'; child-src 'none'; base-uri 'none';
object-src 'none'; form-action 'none'; frame-ancestors 'none'
```

Three things the proxy owns that the builder deliberately does not:

- **`upgrade-insecure-requests`** — add it in production. It is excluded from the shared policy
  because locally it rewrites the plain `ws://localhost:8080` SWP connection and breaks dev and e2e.
- **HSTS** — `Strict-Transport-Security` belongs wherever TLS terminates. The monolith emits it only
  when TLS terminates at the app itself (`request.isSecure()`); behind a proxy, the proxy emits it.
- **`report-to` / `report-uri`** — wire to your collector if you want violation telemetry.

Also set `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer` and
`X-Frame-Options: DENY` at the proxy. The monolith already sets these on its own responses
(`SecurityHeadersFilter`), but the proxy serves the shell.

**Load-balancer note**: `connect-src` names the *origin* the browser opens the socket to, so it must
match the public WebSocket URL clients actually use — not the backend address behind the LB.

When the `with-client` profile eventually packages the shell into the server (doc 12), the CSP moves
to whatever serves it and this section shrinks to the proxy-only directives above.
