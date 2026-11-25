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

## Client addresses behind a proxy

Audit rows record the socket's source address (ADR-0053), which is the upgrade request's
`getRemoteAddr()`. The monolith ships `server.forward-headers-strategy: none`, set explicitly so that
Spring Boot does not switch to `native` by itself on Kubernetes: `X-Forwarded-For` is not trusted, and
behind a proxy every row records the proxy's address. Without an ingress, a Kubernetes Service with
`externalTrafficPolicy: Cluster` SNATs, so the address is a node's. A deployment behind a reverse proxy
or ingress sets (or `SERVER_FORWARDHEADERSSTRATEGY=native` and
`SERVER_TOMCAT_REMOTEIP_INTERNALPROXIES`):

```yaml
server:
  forward-headers-strategy: native
  tomcat:
    remoteip:
      internal-proxies: 10.0.0.5/32   # the proxy's addresses only: CIDR, or a regex if no '/'
```

`internal-proxies` defaults to every private, loopback, link-local and CGNAT range. Left at that, any
in-cluster peer can write the address it is recorded under, so narrow it to the proxy; the server
WARNs at boot when a valve is installed and `internal-proxies` was never set. Every hop of a chain (CDN → load balancer → ingress) must
match it. Trust is on whenever the valve is installed: `native`, **or** any
`server.tomcat.remoteip.*-header` property, whatever the strategy (setting `protocol-header` to get
`X-Forwarded-Proto` back turns on `X-Forwarded-For` too). The boot check inspects the installed valve,
not the property. `framework` (Spring's `ForwardedHeaderFilter`) is refused at boot: it takes the
leftmost `X-Forwarded-For` value from anyone. A proxy that
appends to a client-sent `X-Forwarded-For` is fine: the valve takes the rightmost address that is not a
trusted proxy, which is the one the proxy appended.

## Browser origins allowed to open the socket

A page on any site can open a WebSocket to `/swp`; the `HELLO` token is what authenticates it (doc
09). To refuse other sites' pages before the upgrade as well, list the origins the shell is served
from (or `WEBUI_SWP_ALLOWEDORIGINS`, comma-separated):

```yaml
webui:
  swp:
    allowed-origins:
      - https://app.example.com
      - https://app.example.com:8443
```

An origin is a scheme, a host and a port, as the browser's address bar shows it, without a path: the
shell at `https://app.example.com/shell.html` is the origin `https://app.example.com`. Empty, the
default, admits every origin. A request from an origin not listed is answered `403` and counted in
`swp.handshake.refused{reason=origin_not_allowed}`; a request with no `Origin` header (not a
browser) is admitted. An entry that is not an `http` or `https` origin in the form a browser sends
refuses start-up, naming it: a non-ASCII host must be given in its punycode form, a port without a
leading zero, and no path. Boot logs `SWP Origin check: on, N origins`, or `off` when the list is
empty.

- **Behind a proxy**, list the origin the browser sees, not the gateway's own, and forward `Origin`
  unchanged. A proxy that drops it turns the check off (a request without one is admitted). One that
  rewrites it to a fixed value, such as the gateway's own origin, turns it off too if that value is
  listed (as it would be when the shell and the gateway share an origin), since every browser then
  arrives with it, and refuses every browser if it is not.
- **A wrong list looks like an unreachable server.** The browser reports a refused upgrade only as a
  failed connection (close `1006`, no reason), so the shell keeps retrying and shows
  `connection: disconnected`. The server's log has the reason:
  `SWP upgrade refused (403): origin not allowed: "<Origin>"`, on the pre-authentication log budget,
  and every refusal is counted in `swp.handshake.refused{reason=origin_not_allowed}`.

The rules are in doc 09 (§Browser-side considerations).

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

## Panel packs: the `/packs` route (ADR-0045 D10, #275)

Every window of the shell fetches **`/packs/index.json` on its own origin** at startup, and imports
installed panel pack bundles from `/packs/<id>/<file>`. Every pack is installed this way, finance
included: none is compiled into the shell (ADR-0046). The proxy that serves the shell
**routes `/packs/` to the UI server** (the monolith), next to `/swp`:

```nginx
location /packs/ { proxy_pass http://webui-ui-server:8080; }
```

Same-origin is the point: the CSP keeps `script-src 'self'` with no exception for pack code.

- **Installing a pack.** Set `webui.packs.dir` (`WEBUI_PACKS_DIR`), blank by default, on the UI
  server. Each pack is a subdirectory named by its id, holding the build output of
  `@soliscode/panel-sdk/vite`: `pack.json`, `pack-index.json` and the bundle. A released pack is the
  zip `com.soliscode.webui:webui-pack-<id>:0.1.N:zip` (one folder named by its id), installed with
  `docs/user-guide/how-to/pack-install/pom.xml` as [How to install panel packs](../../user-guide/how-to/install-panel-packs.md) shows, or the npm package's `dist/`.
  Install the pack from the same release as the UI server (ADR-0046 D4). The server reads the
  declarations at boot (publish validates against them), so installing or upgrading a pack is a
  restart. These fail the boot: a declaration that does not parse, and a directory not named by its id
  (so two packs cannot share one). A missing or mismatched bundle
  does NOT fail the boot: the index reports it and the pack's panels show the reason.
- **Without the route.** Core panels keep working. Every pack panel, finance included, says "The panel
  pack index is unavailable (check the /packs route)", and each window logs it once. A deployment
  that uses any pack therefore needs the route. A static host that answers `/packs/index.json` with its `index.html` is
  detected the same way (not JSON).
- **Caching.** The index is served `no-cache`. Bundles are content-hashed, so a CDN may cache them;
  the index is what changes when a pack does.
- **Rolling upgrades.** A pack's declaration and its bundle come from one installed directory, so the
  server and the shell cannot disagree about a pack's version. A bundle built for another contract
  major is a problem in that pack's panels (`checkModule`).
- **Bundled documents name no pack type.** They are validated at boot, and a deployment may install
  no pack. An application that uses a pack ships as a `file:` document (`webui.metadata.bundled`).
- **Trust.** A pack is code in the page, vetted by whoever installs it, as a server plugin is
  (doc 09). It is not a sandbox.
