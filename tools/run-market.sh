#!/usr/bin/env bash
# Run the example MARKET app (#300/#301, doc 16 G5): one document, examples/market/metadata/market.json,
# served by the stock shell (client/apps/demo) with the finance pack installed the way an operator
# would install it (ADR-0046: the pack's built dist/ copied into a packs directory). No app code.
#
#   pnpm market                     from the repo root
#   SC_E2E_SWP_PORT=…   moves the server off 8080, as for pnpm demo
#
#   SC_MARKET_SKIP_BUILD=1 pnpm market   reuse the last jar and client build (a fast restart)
#
# Ctrl-C stops both halves and removes the scratch packs directory.
set -euo pipefail
SWP_PORT=${SC_E2E_SWP_PORT:-8080}
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
APP_JSON="$ROOT/examples/market/metadata/market.json"

if [[ "${SC_MARKET_SKIP_BUILD:-}" != "1" ]]; then
  echo "Building the monolith jar…"
  mvn -q -pl server/webui-monolith-app -am clean package -DskipTests
  # The shell's packages too: the demo imports them from their dist/, and a fresh clone has none (#387).
  # Through the root `build`, so tools/client-version stamps a release checkout's version (ADR-0043).
  echo "Building the finance pack and the shell's packages…"
  pnpm --silent build --filter=@soliscode/pack-finance --filter='demo^...'
fi
JAR="$(tools/monolith-jar.sh)"
[[ -f client/packs/finance/dist/pack-index.json ]] || {
  echo "the finance pack did not build (no dist/pack-index.json)" >&2
  exit 1
}
[[ -f client/packages/app-shell/dist/index.js ]] || {
  echo "the shell's packages are not built (no app-shell dist/); run without SC_MARKET_SKIP_BUILD" >&2
  exit 1
}

# The operator's install: the pack's dist/ as <packs dir>/<pack id>/ (ADR-0046). A fresh directory each
# run, so a stale bundle from an earlier build can never be served.
PACKS_DIR="$(mktemp -d "${TMPDIR:-/tmp}/webui-market-packs.XXXXXX")"
SERVER_PID=
# One cleanup, on every way out. INT and TERM become an exit so the EXIT trap runs exactly once; bash
# defers a trap while a foreground child runs, and Ctrl-C reaches that child too (one process group).
cleanup() {
  if [[ -n "$SERVER_PID" ]]; then
    kill "$SERVER_PID" 2>/dev/null || true
  fi
  rm -rf "$PACKS_DIR"
}
trap cleanup EXIT
trap 'exit 130' INT TERM
mkdir "$PACKS_DIR/finance"
cp client/packs/finance/dist/* "$PACKS_DIR/finance/"

# `dev` gives the accept-all dev login (application-dev.yaml); the document and the packs come from the
# two operator properties, exactly as a deployment would set them.
java -jar "$JAR" \
  --server.port="$SWP_PORT" \
  --spring.profiles.active=dev \
  --webui.metadata.bundled="file:$APP_JSON" \
  --webui.packs.dir="$PACKS_DIR" &
SERVER_PID=$!

echo "Market app: http://localhost:4174/shell.html (server :$SWP_PORT, packs $PACKS_DIR)"
# A moved server needs the dev client pointed at it too (as the market Playwright config does).
if [[ -n "${SC_E2E_SWP_PORT:-}" ]]; then
  VITE_SWP_URL="ws://localhost:${SWP_PORT}/swp" pnpm --filter demo dev
else
  pnpm --filter demo dev
fi
