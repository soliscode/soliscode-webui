# How to configure sign-in

**Goal:** users sign in to the shell through your OpenID Connect identity provider, and the server accepts only their tokens and grants what their roles allow.

The shell signs the user in with the authorization code flow and PKCE, keeps the tokens, and presents the access token when it connects. The server checks each token against your provider's keys and reads the user's roles from it. [Doc 09](../../design/system/09-security.md) has the design. The reference provider is Keycloak; these steps were checked against Keycloak 26.

## Before you start

- SolisCode WebUI 0.1.3 or later: the UI server jar, and the shell's source ([Installation](../getting-started/installation.md), step 5)
- An OpenID Connect provider you can configure, serving its keys over `https` (or `http` on `localhost` only, for a trial)
- The address the shell is served from: these steps use `http://localhost:4174/shell.html`

## Steps

1. At the provider, create a **public client** for the shell (no client secret) that uses the authorization code flow with PKCE (`S256`). Allow:
   - the redirect URI `http://localhost:4174/shell.html`: the shell page itself, not a landing page;
   - the same URI as a post-logout redirect URI;
   - the shell's origin, `http://localhost:4174`, as a web origin, so the browser may call the token endpoint.

2. Make the provider put an **audience** for the server in the access token, such as `webui-api`. In Keycloak, add an *Audience* mapper to the client, with *Included Custom Audience* `webui-api` and *Add to access token* on.

3. Give users **realm roles**. The server reads roles from the token's `realm_access.roles` claim, where Keycloak puts them; the path is fixed in 0.1.3 (#391). Another provider must put the roles there. Roles are what `requiredRoles` in the application definition checks: a user passes if they hold any one of the listed roles, and an empty or absent list means any signed-in user.

4. Build the shell with the provider's endpoints. Sign-in is fixed when the shell is built, so changing it means building again. From the release's source:

   ```sh
   export VITE_SWP_URL=ws://localhost:8080/swp
   export VITE_OIDC_AUTH_ENDPOINT=https://idp.example.com/realms/webui/protocol/openid-connect/auth
   export VITE_OIDC_TOKEN_ENDPOINT=https://idp.example.com/realms/webui/protocol/openid-connect/token
   export VITE_OIDC_CLIENT_ID=webui-shell
   export VITE_OIDC_REDIRECT_URI=http://localhost:4174/shell.html
   export VITE_OIDC_END_SESSION_ENDPOINT=https://idp.example.com/realms/webui/protocol/openid-connect/logout
   export VITE_OIDC_POST_LOGOUT_REDIRECT_URI=http://localhost:4174/shell.html
   SC_CLIENT_VERSION=0.1.3 pnpm build
   ```

   Four are required: `VITE_OIDC_AUTH_ENDPOINT`, `VITE_OIDC_TOKEN_ENDPOINT`, `VITE_OIDC_CLIENT_ID` and `VITE_OIDC_REDIRECT_URI`. If any is missing, the shell is built **without sign-in**, with no warning, and presents a fixed development token, which only a server in development mode accepts. The last two are optional: with them, **Log out** also ends the session at the provider and returns to the shell; without them, it only discards the shell's tokens. The shell asks for the scopes `openid profile`.

   > **Note:** the Content-Security-Policy's `connect-src` must allow the provider's origin, or the browser blocks the token request. `pnpm preview` computes its policy from the same variables, so serve it with them still set (`pnpm --filter demo preview`). Your own web server sends its own policy: add the provider's origin to `connect-src` beside the gateway's ([doc 11](../../design/system/11-deployment-and-operations.md), §Security headers).

5. Start the server with the provider's issuer, the audience and the keys' address, and **without** the `dev` profile:

   ```sh
   java -jar webui-monolith-app-0.1.3.jar \
       --webui.oidc.issuer=https://idp.example.com/realms/webui \
       --webui.oidc.audience=webui-api \
       --webui.oidc.jwks-uri=https://idp.example.com/realms/webui/protocol/openid-connect/certs
   ```

   or set `WEBUI_OIDC_ISSUER`, `WEBUI_OIDC_AUDIENCE` and `WEBUI_OIDC_JWKSURI`.
   - `issuer` must equal the token's `iss` exactly, including the scheme, the port and any trailing slash.
   - `audience` must be set: the token's `aud` must include it, and a blank one rejects every token.
   - `jwks-uri` is not discovered from the issuer: give it. It must be `https`, unless its host is `localhost`, `127.0.0.1` or `[::1]`.

   The server accepts only RS256-signed tokens. The user's name is `preferred_username`, or `sub` when that is absent.

6. Optionally, from the release after 0.1.3, name the shell's origin, so that the server also refuses a socket opened by a page on any other site before the token is checked. Add to the command in step 5:

   ```sh
   --webui.swp.allowed-origins=http://localhost:4174
   ```

   or `WEBUI_SWP_ALLOWEDORIGINS`, comma-separated for more than one. The origin is the scheme, host and port the browser shows, without a path: `http://localhost:4174`, not `http://localhost:4174/shell.html`. Behind a proxy, it is the origin the browser sees, and the proxy must pass the `Origin` header on unchanged. A non-ASCII host is given in its punycode form. Unset, any origin may connect; the token is then the only check. An entry that is not an origin stops the server at start-up, naming it. [Doc 11](../../design/system/11-deployment-and-operations.md), §Browser origins allowed to open the socket, has the rules.

## Check that it worked

The server logs, when it starts:

```text
INFO c.s.webui.monolith.AuthService   : OIDC auth enabled: issuer=https://idp.example.com/realms/webui
```

Open the shell. Before you sign in, its status line says `connection: disconnected · auth: unauthenticated` and offers **Log in**. Sign in at the provider: you come back to the shell, and the status line says `connection: connected · auth: authenticated` and stays so, and your panels load. A command whose `requiredRoles` you do not hold answers `not permitted` ([How to add a command and its form](add-a-command-and-its-form.md)).

## Troubleshooting

| Symptom | Fix |
|---|---|
| The server logs `OIDC not configured (webui.oidc.issuer unset, dev-mode off) — denying all sessions (fail-closed).` | The issuer is not set. The server starts and passes its health check, but refuses every session. |
| The status line goes to `auth: expired` straight after sign-in, and the server logs `SWP closing before handshake (4401): unauthenticated: "token rejected: JWT aud claim rejected"` | The access token does not carry `webui.oidc.audience`: add the audience mapper (step 2), or set the audience the token carries. The quoted reason says why any token was rejected. |
| Sign-in returns to the shell, but it never reaches `authenticated` | The token request is blocked: `connect-src` does not allow the provider's origin (step 4's note). The token request runs in the shell's SharedWorker, so the violation is in that worker's console (`chrome://inspect/#workers`), not the page's. |
| The shell shows no **Log in** button | One of the four required `VITE_OIDC_*` (step 4) was missing at build time. Build again. |
| Signed in, but every resource with `requiredRoles` is refused | The roles are not at `realm_access.roles` in the access token. Decode the token and look. |
| Signed in, but the status line stays at `connection: disconnected`, and the server logs `SWP upgrade refused (403): origin not allowed: "https://…"` | The shell's origin is not in `webui.swp.allowed-origins` (step 6), exactly as the log quotes it. The browser reports only a failed connection, so the server's log is where the reason is. |
| The server refuses to start, naming `webui.swp.allowed-origins` | One entry is not an origin; the message says which and why. Write it as `https://host[:port]`, with no path. |
| The server refuses to start, naming `webui.oidc.dev-mode` | Development mode, which accepts every token, runs only under the `dev` profile and never under `prod`. Leave it to your own machine. |

## Known gaps

In 0.1.3, plan around these:

- The server does not check the WebSocket handshake's `Origin` header; the token is the only check. From the release after 0.1.3 the check is there, opt-in (step 6, #389).
- The server does not end a session when its access token expires; it checks the token again when the shell refreshes it or resumes (#390).
- The roles claim is fixed at `realm_access.roles` (#391).

## See also

- [Doc 09, security](../../design/system/09-security.md): sign-in, roles and entitlements
- [Authentication UX](../../design/features/authentication-ux.md): what the shell does at sign-in, refresh and sign-out
- [ADR-0011](../../design/decisions/adr-0011-oidc-keycloak-rbac.md): OIDC, Keycloak and role-based access
