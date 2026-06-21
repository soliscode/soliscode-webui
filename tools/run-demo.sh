#!/usr/bin/env bash
# Run the SolisCode demo: the monolith (demo profile) + the demo client dev server. Ctrl-C stops both.
#
#   pnpm demo          # from the repo root
#
# The monolith serves demo.json (webui.metadata.bundled) under the `demo` profile and the simulator
# data plane under `dev`. The demo app is at http://localhost:4174/ (landing) → Launch → shell.html.
set -euo pipefail
cd "$(dirname "$0")/.."

JAR="$(ls server/webui-monolith-app/target/webui-monolith-app-*.jar 2>/dev/null | grep -v sources | head -1 || true)"
if [ -z "$JAR" ]; then
  echo "› building the monolith jar (clean, to avoid IDE-clobbered classes)…"
  mvn -q -pl server/webui-monolith-app -am clean package -DskipTests
  JAR="$(ls server/webui-monolith-app/target/webui-monolith-app-*.jar | grep -v sources | head -1)"
fi

echo "› starting the monolith (profiles: dev,demo) on :8080…"
java -jar "$JAR" --spring.profiles.active=dev,demo &
SERVER_PID=$!
trap 'kill "$SERVER_PID" 2>/dev/null || true' EXIT INT TERM

echo "› starting the demo client on http://localhost:4174/ …"
pnpm --filter demo dev
