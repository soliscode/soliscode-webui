# ADR-0011 — OIDC Authentication (Keycloak Default) with Resource-Level RBAC

**Status**: Accepted
**Date**: 2026-06-12

## Context

Target organizations already operate identity providers; assumption A6 commits the framework to
never implementing its own credential storage. Authentication must work for a browser client with
multiple top-level windows sharing one connection (ADR-0005), over a WebSocket where standard
HTTP auth headers don't apply post-upgrade. Authorization needs are resource-level — applications,
Views, Tables, and commands declare required roles in metadata — with server-side enforcement on
every subscribe/query/command regardless of what the client hides
([09-security](../system/09-security.md)). XSS-driven token exfiltration is the primary client
threat. Future adopters will need row/field entitlements, but MVP must not pay for them (Phase 3).

## Decision

- **OIDC Authorization Code + PKCE** is the authentication flow (no client secret in the
  browser). **Keycloak is the development/test IdP default**; production supports **any
  OIDC-compliant provider** — claim paths (e.g. Keycloak's `realm_access.roles`) are configurable
  per provider, and nothing depends on Keycloak specifics.
- **Token custody lives in the SharedWorker**: access + refresh tokens are held only in the
  worker (or the Electron/OpenFin `ConnectionHost`), never in `localStorage`/cookies readable by
  page JS; windows obtain auth state via MessagePort. The worker refreshes before expiry and
  sends `TOKEN_REFRESH`; the server re-validates and extends the session.
- **The access token travels in the `HELLO` frame, not the URL**: the gateway validates
  signature (cached JWKS with rotation), `iss`, `aud`, `exp`, and required claims before the
  session exists; failure closes with `4401`. Tokens never appear in access logs or LB logs.
- **Resource-level RBAC from token claims**: the session caches the role set (re-evaluated on
  every `TOKEN_REFRESH`); resources declare `requiredRoles` in metadata; check = non-empty
  intersection. Enforcement points: metadata delivery (filtered), `SUBSCRIBE`/`QUERY`,
  `COMMAND`, and workspace/settings ownership.
- **EntitlementFilter hook**: the View Engine's membership stage accepts an optional per-session
  `EntitlementFilter` SPI. MVP installs a pass-through; the interface exists from day one so
  row-level entitlements (Phase 3) need no re-architecture.

## Alternatives considered

- **Framework-native credentials (username/password store).** Rejected outright by A6: the
  framework must never hold credentials; enterprises mandate their IdP, MFA, and session policy.
- **SAML.** Rejected: poor fit for a SPA + WebSocket architecture (browser-POST bindings, XML
  processing); OIDC is the current standard all target IdPs expose.
- **Cookie-based session auth on the WebSocket.** Rejected: reintroduces ambient-credential CSRF
  surface the token-in-frame design eliminates, and couples session lifetime to cookie semantics
  across multiple windows; `Origin` checking remains as defense in depth only (opt-in,
  `webui.swp.allowed-origins`, #389).
- **Token in the WebSocket URL query string.** Rejected: tokens land in server/LB access logs and
  browser history — the precise leak `HELLO`-frame delivery avoids.
- **Row-level entitlements in MVP.** Rejected: no MVP requirement demands it, and it taxes the
  hot membership path (L1 budget); the pass-through SPI hook preserves the option at zero
  ongoing cost.

## Consequences

**Positive**: provider-agnostic identity with zero credential liability; XSS token exposure is
reduced to worker compromise; every authorization decision is server-side and metadata-driven;
rolling token refresh keeps long-lived streaming sessions alive without reconnects.

**Negative**: the IdP is a runtime dependency for new logins (existing sessions survive IdP
outages until token-expiry grace — doc 11); per-provider claim-path configuration must be
maintained and tested; the pass-through EntitlementFilter is a standing temptation to ship
half-designed row security — Phase 3 design must precede any real implementation.

**Follow-up obligations**: Keycloak in Testcontainers for CI integration tests; decide which
additional providers to certify (OQ7: Entra ID, Okta, Auth0) before the first external adopter;
Phase 2 backchannel-logout subscription; audit all security-relevant events per doc 10.
