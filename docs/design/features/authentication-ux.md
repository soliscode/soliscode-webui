# Authentication UX

**Phase:** MVP (multi-provider CI certification: per OQ7; backchannel logout: Phase 2)

## Summary

User-facing behavior of login, session maintenance, and logout over the OIDC + SWP design in
[../system/09-security.md](../system/09-security.md). Identity is delegated to an OIDC provider
(Keycloak default for testing; any compliant IdP); tokens live only in the SharedWorker; all
windows share one authenticated session.

## User stories

- As a user, I hit the app URL, authenticate at my company's IdP, and land in my workspace.
- As a user, my session quietly renews all day; I never see a login screen mid-trading unless
  SSO itself has ended.
- As a user, logging out in one window logs out every window.
- As a user, a server upgrade costs me at most a brief "reconnecting" indicator.

## Functional behavior

### Login

- T1. An unauthenticated visit runs OIDC Authorization Code + PKCE: full-page redirect to the
  IdP, then back to the app shell; no credential UI is ever rendered by the framework and no
  client secret exists in the browser.
- T2. On return, the shell passes the authorization code — together with the PKCE verifier,
  which lives in `sessionStorage` only for the IdP round-trip (single-use, deleted on return;
  the SharedWorker cannot hold it because it may be reaped during the full-page redirect) — to
  the SharedWorker, which performs the code-for-token exchange directly with the IdP. Tokens
  therefore exist only in worker memory (never `localStorage`/page-readable cookies, doc 09);
  the worker connects and authenticates via `HELLO{token}`. The shell then loads metadata and
  restores the workspace ([workspaces.md](workspaces.md) T5).
- T3. A second window joining an authenticated session skips the IdP entirely — it attaches to
  the worker's session. If no session exists, the new window initiates login and other pending
  windows wait on its outcome.
- T4. Login failure at the IdP (denied, misconfigured client) shows a framework error page with
  the IdP error code and a retry action; nothing app-specific loads pre-auth.

### Session maintenance and expiry

- T5. The worker refreshes the access token ahead of expiry and sends `TOKEN_REFRESH`; this is
  invisible to the user. Roles are re-evaluated server-side on each refresh; entitlement changes
  may close subscriptions, surfacing as per-panel authorization errors, not session loss.
- T6. If refresh fails but the IdP SSO session may still be alive, the client attempts **silent
  re-auth** (hidden iframe / `prompt=none`); success is invisible. On `BYE{AUTH_EXPIRED}` the
  client gets a short grace to complete this.
- T7. If silent re-auth fails (SSO ended), all windows show a blocking re-login overlay
  preserving layout underneath; panels mark stale. Completing login resumes the session and
  re-hydrates; the workspace is never lost.
- T8. Idle timeout (server policy) follows the same path as T7, with an "session ended due to
  inactivity" reason shown.

### Logout

- T9. Explicit logout (window menu): client sends `BYE`, the worker discards tokens, RP-initiated
  logout runs at the IdP, and **all** top-level windows redirect to the logged-out screen.
  Unsaved autosave-pending state is flushed first (bounded wait). Logout is audited.

### Reconnect, stale session, DRAINING

- T10. Transient disconnects auto-reconnect with backoff and `RESUME`; within 500 ms of detection
  every panel shows stale state and a global non-blocking "reconnecting" banner appears — no
  modal. On `RESUMED{CONTINUOUS}` the banner clears silently; on `GAP`, affected panels show a
  brief snapshot-refresh transition (L9 semantics, no silent staleness).
- T11. **Stale session** (resume token expired / server lost session state): the client
  transparently establishes a fresh session with its still-valid auth token and resubscribes
  everything; the user sees panels refresh, not a login.
- T12. `BYE{DRAINING}` (rolling upgrade, doc 11): the client immediately reconnects (which lands
  on another instance) and resumes; target user experience is one reconnect cycle ≤ L9 with no
  banner beyond the standard reconnect indicator (O1).
- T13. **IdP down**: if the WebSocket is healthy but token refresh fails with IdP connectivity
  errors, the session continues until token expiry while a warning banner shows "authentication
  service unreachable — session ends at HH:MM" with countdown; commands remain available until
  expiry. At expiry, T7 applies. Pre-login IdP outage shows a clear "sign-in service unavailable,
  retry" page with automatic retry.
- T14. In-flight commands during any disconnect follow R12 rules: unknown outcomes are surfaced
  explicitly via the CommandTracker ([forms.md](forms.md) T10); the client never silently
  retries a command.

## Non-functional notes

- L9 (reconnect/resume < 1 s with explicit gap/stale signaling — T10/T12), O1/O3 (rolling
  upgrade, failover ≤ 5 s), L7/L8 (post-re-login rehydration follows workspace restore SLOs),
  Q4 (login/logout/auth failures audited per doc 09/10), Q5 (login/error pages keyboard
  accessible).

## Metadata/config surface

Authentication is deployment configuration, not Application Definition content: IdP issuer,
client id, claim path for roles (doc 09). Metadata contributes only `requiredRoles` on
apps/views/tables/commands, which drive what the authenticated user sees. Logout and settings
entries appear via `menus[]` `builtin` actions.

## Out of scope

- Credential storage, user management, MFA UX (all IdP-side).
- IdP backchannel logout subscription (Phase 2); certified providers beyond Keycloak (OQ7).
- Electron/OpenFin token handling specifics (Phase 3 container design).
