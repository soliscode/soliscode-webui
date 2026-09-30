# ADR-0025: Content-Security-Policy — one builder, strict everywhere, owned by whoever serves the shell

- **Status**: Accepted (Codex design gate 2026-08-17: revise → approve-with-changes; the
  three required changes — two dev deltas, the fourth style injector, and `img-src` without `data:` —
  are folded in below)
- **Issue**: #140
- **Implements**: doc 09 §Server-side hardening ("Headers/CSP"), which has specified a strict CSP
  since it was written and has never been implemented
- **Relates**: #141 (metadata icon `asset` URL — `img-src` is the systemic fix), #139 (the two
  static gates a CSP backstops), ADR-0005 (leader fallback), doc 11 §Deployment topologies
- **Date**: 2026-08-17

## Context

doc 09 §Server-side hardening states:

> **Headers/CSP**: app shell served with strict CSP (no `unsafe-inline` scripts; `connect-src`
> pinned to the UI server + IdP), `frame-ancestors` policy, HSTS. Subresource integrity for any
> CDN-hosted assets (default: self-hosted only).

None of it exists. Verified: no `Content-Security-Policy` (or HSTS, `frame-ancestors`,
`X-Content-Type-Options`) is emitted anywhere under `server/*/src/main` — there is no Spring
Security on the classpath and no `HttpSecurity.headers()` config at all — and neither app shell
carries a `<meta http-equiv>` fallback.

This matters more after #139 than before. The two static gates that landed there catch dangerous
constructs *written the ordinary way*; they are exact-shape matchers, not taint analysis, and say so.
CSP is the layer that bounds what a **missed** sink can do. #141 is a live instance already in the
tree: a metadata-supplied `asset` URL reaching `<img src>`, which `img-src` neutralises outright.

### The complication: nothing in this repo serves the app shell

`webui-monolith-app` ships `resources/static/index.html`, but it is a readiness page whose own
comment says *"the application UI is served separately"*. The `with-client` Maven profile that would
package the client into the server is an empty placeholder (`pom.xml:499`, "Wired in M0 step 2+").
Today the shell is served by:

| Surface | Serves | Notes |
|---|---|---|
| Vite **dev** server | `pnpm dev`, **and `pnpm demo`** (`tools/run-demo.sh:22` runs `--filter demo dev`) | |
| Vite **preview** | `pnpm e2e` (Playwright `webServer`) | what the tests exercise |
| monolith `static/` | the readiness page; the shell only once `with-client` lands | |
| production reverse proxy / ingress | two-tier topology (doc 11) | outside this repo |

So "add the header to the server" is not a complete answer, and waiting for `with-client` (an M8
packaging task) leaves the control unimplemented for another milestone.

### Empirical constraints (measured, not assumed)

Built both apps and read the output; traced the runtime paths.

1. **Scripts are already strict-ready.** `shell.html` loads exactly one external module script.
   There are **no inline `<script>` blocks** in any built HTML, and neither app registers a Vite
   React plugin (no refresh preamble). `script-src 'self'` needs no escape hatch — precisely the
   directive doc 09 cares about.
2. **Styles are not, in four places.** `shell.html` has an inline `<style>` block *and* an inline
   `style="..."` attribute; and **four** runtime injectors append `<style>` to `document.head`:
   AntD v6 via `@ant-design/cssinjs`, `app-shell/src/dialog-host.tsx:424` (reduced-motion),
   `layout/src/dock-theme.ts:158` (dock theme), and `components/src/grid.ts:483` (grid).
   Separately, React renders many runtime `style={{…}}` props (e.g. `app-shell.tsx:3398`).
3. **The SharedWorker is a real same-origin file** (`assets/swp.worker-*.js`), not a `blob:`.
   `worker-src 'self'` is required and sufficient. Load-bearing: the whole connection layer lives
   there, so a wrong `worker-src` kills the app outright.
4. **The WebSocket is cross-origin by port.** Shell on 4173/4174, SWP on `ws://<host>:8080/swp` by
   default. Since #219 the address comes from build-time `VITE_SWP_URL`, and the policy's
   `connect-src` derives its origin from that **same** variable — one value moves the app, its origin
   allowlist and this policy together, because two knobs meant a moved gateway the browser then
   blocked. `SWP_WS_ORIGINS` still overrides both, and still wins. With nothing configured the origin
   is computed per request from the Host header, which is what keeps `vite --host`, `127.0.0.1` and a
   LAN IP working — that derivation matters precisely when nothing is set, since a configured gateway
   is dialled verbatim however the page was reached.
   `connect-src 'self'` is **not** sufficient; the WS origins must be named. The client already
   models this (`allowedWsOrigins`).
5. **Sound assets need two directives.** `new Audio(ref).play()`
   (`settings/src/widgets.tsx:159`) is governed by `media-src`; the WebAudio path
   `fetch(assetRef)` (`components/src/audio-context-player.ts:73`) is governed by
   `connect-src`. Missing either breaks notification sounds. *This was absent from the first draft
   of this ADR and would have shipped a broken policy.*
6. **OIDC login/logout are navigations, not fetches.** `client.ts:705` does
   `browserLocation().assign(buildAuthorizeUrl(...))`. CSP does not restrict top-level navigation
   (`navigate-to` was never shipped), so `form-action 'none'` does not break Authorization Code +
   PKCE. What *is* governed is discovery/exchange/refresh, which are `fetch()` from the worker
   (`auth.ts:152+`, `worker-core.ts:621`) — those need `connect-src <idp>`. Under leader fallback
   (ADR-0005) the same worker core runs inside a window, so the requirement is identical.
7. **Nothing frames the app.** No `<iframe>`/`srcdoc` in `client/`. Multi-window uses
   `window.open`, which `frame-ancestors` does not govern.
8. **ECharts renders to canvas** — no `eval`, no worker implications.

## Decision

### 1. The directive set

Built from a `default-src 'none'` base so anything not enumerated fails closed:

| Directive | Value | Why |
|---|---|---|
| `default-src` | `'none'` | fail closed; every fetch type below is explicit |
| `script-src` | `'self'` | no inline scripts exist; this is doc 09's actual requirement |
| `script-src-attr` | `'none'` | no inline event handlers; free win |
| `style-src` | `'self' 'unsafe-inline'` | §2 |
| `img-src` | `'self'` | bounds #141. **No `data:`** — verified no `toDataURL`/`data:image` path exists, and canvas export does not need it |
| `font-src` | `'self'` | no external fonts (verified) |
| `media-src` | `'self'` | notification sound assets (§Constraints 5) |
| `connect-src` | `'self' <ws-origins> <idp-origins>` | SWP socket, OIDC discovery/token/refresh, WebAudio asset fetch |
| `worker-src` | `'self'` | the SharedWorker (§Constraints 3) |
| `manifest-src` | `'self'` | free win |
| `frame-src`, `child-src` | `'none'` | nothing framed |
| `base-uri` | `'none'` | blocks `<base>` hijacking of every relative URL |
| `object-src` | `'none'` | no plugins |
| `form-action` | `'none'` | no forms navigate; OIDC is a navigation, not a submission (§Constraints 6) |
| `frame-ancestors` | `'none'` | nothing embeds this app; relaxable by an operator who does |

Deliberately **excluded**, each with cause:

- **`upgrade-insecure-requests`** — production-HTTPS only. Setting it locally rewrites the plain
  `ws://localhost:8080` SWP connection and breaks dev and e2e. Belongs in the proxy config
  (doc 11), not in the shared builder.
- **`sandbox`** — a strict sandbox breaks scripts, same-origin storage, the SharedWorker/token
  flow and `window.open`; the allowances needed to make it work defeat the point.
- **`require-trusted-types-for 'script'`** — *not* a free win despite the source having no HTML
  sinks: AntD, dockview and ECharts each need a compatibility pass. **Out of scope for #140**;
  filed separately, to start report-only.
- **`navigate-to`** — never shipped, and would break the IdP login/logout redirect if it were.

### 2. `style-src` gets `'unsafe-inline'`; `script-src` does not

doc 09 scopes its prohibition precisely — "no `unsafe-inline` **scripts**" — and that is the line
this ADR holds. Scripts are strict with no exceptions.

Styles get `'unsafe-inline'`, and the first draft dismissed the alternatives too broadly. Stating
them properly:

- **Hashing the static `<style>` blocks is viable** and would be worth doing on its own. It is not
  sufficient, because of the four *runtime* injectors (§Constraints 2).
- **AntD/cssinjs runtime injection cannot be hash-whitelisted** in practice — the emitted CSS varies
  with theme tokens, mounted components and portals.
- **Nonces require a per-response nonce.** A statically-served shell cannot generate one, and a
  nonce baked into a static file at build time is a constant — i.e. `'unsafe-inline'` with extra
  steps and a false sense of rigour. (Runtime-injected `<style>` elements *can* carry
  `style.nonce`, but only if a real per-response nonce exists to give them.)
- **`extractStyle`/SSR extraction is a possible future design**, but would need proof that every
  theme, portal, dialog and mounted variant is covered. Not #140.

Accepted consequence, stated plainly: a CSS-injection sink would not be blocked. That is a far
smaller class than script injection, and no CSS sink here takes untrusted input.

**In scope as cleanup only**: move the static inline `style="..."` attributes in the shell HTML to
classes. To be explicit about what that is and is not — it is hygiene, **not** a step toward
dropping `'unsafe-inline'`. Four runtime injectors and React's `style={{…}}` props would remain, so
the directive is load-bearing regardless. Anyone reading this later should not mistake the cleanup
for progress on the underlying constraint.

### 3. One builder; the monolith owns only what it serves

**Option (b) from the first draft.** The CSP is built by a single `buildCsp({ wsOrigins,
idpOrigins, mode })` function in `tools/csp`, emitted by a small Vite plugin (`cspPlugin`) that both
apps install.

**Per request, not via static `headers` config** — a correction made during implementation. The app
builds its socket URL at runtime from `location.hostname`, so a policy baked at config time would
name `localhost` and then block the socket for anyone using `vite --host`, `127.0.0.1`, or a LAN
address. Deriving the SWP origin from the request's `Host` header makes the policy track exactly what
the app will dial — and is *tighter* than the alternative, since it names one host rather than every
host someone might use. `SWP_WS_ORIGINS` overrides for deployments where the socket is elsewhere.

A checked-in JSON plus a Java cross-language fixture is ceremony for behaviour Java does not own:
the monolith does not serve the shell.

**The `Host` header is client-controlled, so it is parsed, not trusted.** Taking request input into
a security header is the part of this design that has to be total, and two review rounds went into
getting it there. `parseAuthority` requires the *whole* value to be an authority — anchored at both
ends, so `evil.com:bad:4444` and an unbracketed `2001:db8::1` are rejected rather than read as their
first token — range-checks the port, caps the length, and then puts the host through the *same
parser* that will later build the origin, falling back to `localhost` if it will not take it. That
last step is the one worth keeping: a character class is not a validator, and values made entirely
of legal hostname characters (`4294967296`, `256.256.256.256`) are the ones that threw a 500 from
inside the middleware. The property — no `Host` can throw, and every `connect-src` source is
`'self'` or a bare `ws`/`wss` origin — is asserted over a generated corpus rather than a list of
hostile strings, because the list only ever proves itself.

Reflecting a *legitimate* foreign host stays deliberate: the response reaches only the client that
asked for it, and browsers set `Host` from the URL they were given.

The monolith emits only headers it genuinely owns today — `X-Content-Type-Options: nosniff`,
`Referrer-Policy`, and HSTS **only when TLS-terminated at the app** — via a plain servlet `Filter`
(no Spring Security dependency added). Production CSP is a documented proxy requirement in doc 11.

Revisit the shared-definition question when `with-client` actually serves the shell; that is the
point at which two implementations would exist and the #138 drift risk becomes real.

### 4. Dev and preview run the same policy

The first draft proposed a relaxed dev policy on the assumption that Vite dev needs
`'unsafe-inline'` scripts. That assumption is unverified and probably wrong — neither app uses a
React refresh plugin, and Vite's dev client is an external module script.

**Decision: dev gets the same policy plus exactly TWO deltas**, generated from the same builder
rather than hand-written:

1. the HMR websocket origin in `connect-src`;
2. **`blob:` in `worker-src`** — Vite's dev client creates a `blob:` `SharedWorker` for its
   server-restart ping (`vite/dist/client/client.mjs`, `new SharedWorker(URL.createObjectURL(blob))`).
   Without this, `worker-src 'self'` blocks Vite's restart-recovery path.

No script delta is needed: **no `'unsafe-inline'`, no `'unsafe-eval'` in dev either.** The first
draft assumed otherwise and was wrong. The builder's unit tests assert the dev delta is exactly
these two and nothing more, so a future widening has to be deliberate.

This matters because `pnpm demo` runs **dev**, not preview: a loosely-relaxed dev policy would mean
the demo — the thing people actually look at — exercises a policy nothing tests.

### 5. The gate: unit first, e2e for what only e2e can see

**Unit** (`buildCsp` tests, per the repo's test-altitude rule): directives parse; no wildcards; no
`'unsafe-inline'`/`'unsafe-eval'` in `script-src` ever; `default-src` is `'none'`;
env-specific `connect-src` contains exactly the expected origins; and the dev delta is exactly
`connect-src`+HMR and `worker-src`+`blob:` — nothing else, and never a script relaxation.

The `Host` parsing is pinned twice over, because a list of hostile strings is what let a broken
validator pass review once already: named cases for each *reason* the previous check was wrong, and
a **property test over a generated corpus** (hostnames × ports × modes) asserting that no `Host` can
throw and that every `connect-src` source is `'self'` or a bare `ws`/`wss` origin. The property test
was mutation-checked against the previous implementation, which it fails on 156 cases.

**E2E** (Playwright): parse the actual response header; attach the `securitypolicyviolation`
listener **before** navigation; and assert **functional** state (connected, authenticated, rows
flowing) rather than trusting the violation stream — violation events can miss parse-time failures
and anything happening in the worker realm.

**As implemented**, the e2e covers: the shell booting connected under the policy, `?fallback` (leader
mode — the same `connect-src` has to hold in the window realm), a second window, every served
document carrying the header, and a runtime-injected `<style>` sentinel proving `style-src` allows
what the four injectors do. It does **not** cover `#swpDialog`, live rows, or an icon/sound asset —
those paths were reviewed as compatible (same-origin code, already-allowed styles, the existing
socket) but are not exercised by a test. Adding them is worthwhile; claiming them is not.

## Consequences

- A missed XSS sink can no longer load or exfiltrate to an arbitrary origin, which is the point.
- #141 is bounded by `img-src 'self'` regardless of how #141 itself is resolved.
- Deployments behind a proxy must be told the policy; doc 11 carries it.
- Trusted Types remains unimplemented and is now explicitly tracked rather than implied.
