# SolisCode WebUI — Demo

A standalone showcase of the implemented framework, driven entirely by one Application Definition
(`server/.../metadata/demo.json`) — no per-screen code. It reuses the same `@soliscode/app-shell`,
`@soliscode/connection`, and grid that the product uses; only the metadata differs from the
`dev-harness` test app, so the e2e suite is untouched.

## Run

From the repo root:

```sh
pnpm demo
```

That builds the monolith jar and the packages the client imports, starts the jar with
`--spring.profiles.active=dev,demo` (the `demo` profile sets `webui.metadata.bundled=/metadata/demo.json`;
`dev` enables accept-all auth + the simulator data plane), and starts the demo client on <http://localhost:4174/>. Ctrl-C stops both.

Or run the two halves yourself:

```sh
# 1. the server (serves demo.json + the simulator)
mvn -pl server/webui-monolith-app -am clean package -DskipTests
java -jar "$(tools/monolith-jar.sh)" --spring.profiles.active=dev,demo   # the runnable jar, by its manifest (#250)

# 2. the client, after building the packages it imports
pnpm turbo run build --filter='demo^...'
pnpm --filter demo dev      # or: pnpm --filter demo build && pnpm --filter demo preview
```

Open <http://localhost:4174/> for the landing page, then **Launch the demo**. On a fresh session it
opens the Prices grid, the Hierarchy tree, and the Order form (`AppShell defaultViews`); use the
**Market** menu for more (incl. the Watchlist), and right-click a grid header for the column chooser.

## What it shows

Streaming grid (~10k symbols, flashing cells) · server sort/filter, full-text search, and client
column reorder/resize/hide/pin + header groups · keyboard navigation +
multi-row selection + copy-as-TSV · hierarchy expand/collapse · inline editing → command + an
order-entry form with validation and toasts · auto-persisted workspaces · SharedWorker connection with
kill-and-resume.

## Deploying behind TLS / a real IdP

The client derives `ws://` vs `wss://` from the page protocol. For OIDC, set the build-time
`VITE_OIDC_*` env (see `src/oidc-env.ts`); `VITE_OIDC_REDIRECT_URI` must point at `shell.html`.
Production also needs a CSP with `worker-src 'self'` and the WebSocket origin in `connect-src`.
