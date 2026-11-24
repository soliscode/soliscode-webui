#!/usr/bin/env bash

# The gateway port, same variable the e2e harness and the client build use (#219): the dev loop
# must be able to follow a monolith moved off 8080 like everything else.
SWP_PORT="${SC_E2E_SWP_PORT:-8080}"
# Run the SolisCode demo: the monolith (demo profile) + the demo client dev server. Ctrl-C stops both.
#
#   pnpm demo          # from the repo root
#
# The monolith serves demo.json (webui.metadata.bundled) under the `demo` profile and the simulator
# data plane under `dev`. The demo app is at http://localhost:4174/ (landing) → Launch → shell.html.
set -euo pipefail
cd "$(dirname "$0")/.."

# Always rebuild (clean, to avoid IDE-clobbered classes) so the run can't launch a stale jar that
# predates the demo profile / active-app server fixes.
echo "› building the monolith jar…"
mvn -q -pl server/webui-monolith-app -am clean package -DskipTests
# The runnable jar by its manifest, not by name: a `-javadoc.jar` sorts first (#250).
JAR="$(tools/monolith-jar.sh)"
# The packages the shell imports, from their dist/: a fresh clone has none (#387). Through the root
# `build`, so tools/client-version stamps a release checkout's version (ADR-0043).
echo "› building the demo client's packages…"
pnpm --silent build --filter='demo^...'

echo "› starting the monolith (profiles: dev,demo) on :${SWP_PORT}…"
java -jar "$JAR" --server.port="${SWP_PORT}" --spring.profiles.active=dev,demo &
SERVER_PID=$!
trap 'kill "$SERVER_PID" 2>/dev/null || true' EXIT INT TERM

echo "› starting the demo client on http://localhost:4174/ …"
pnpm --filter demo dev
