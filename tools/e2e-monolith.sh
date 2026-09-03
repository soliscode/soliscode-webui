#!/usr/bin/env bash
# Start the monolith for a Playwright e2e suite — BUILDING IT FROM THE REACTOR first.
#
#   tools/e2e-monolith.sh dev                                        # dev-harness (:8080)
#   tools/e2e-monolith.sh dev,demo                                   # demo
#   tools/e2e-monolith.sh dev,demo-system --enable-native-access=ALL-UNNAMED
#
# The build lives here because the alternative — a documented "package it first" step — is exactly
# what failed (#164). `mvn -pl server/webui-monolith-app package` resolves every sibling module from
# ~/.m2, so a module changed since its last `install` is bundled STALE into the boot jar, silently,
# behind a green build. The e2e jar carried a `webui-datasource-simulator` predating #152 for a week:
# `dropdown-options.spec` failed deterministically against source that was correct, and the failure
# looked exactly like a product bug. `-am` builds the siblings in THIS reactor, so the jar can only
# contain what the working tree says. `tools/run-demo.sh` has done the same since the demo profile
# landed, for the same reason.
#
# Incremental, not `clean`: a clean reactor build is ~2 minutes against ~20 seconds, which is a tax on
# every suite run. `run-demo.sh` cleans because it is a one-shot launch, not an inner loop.
#
# SC_E2E_SKIP_BUILD=1 skips the build — for iterating against a jar you just built yourself.
#
# CI skips it too, and not as an optimisation: `integration:monolith` consumes the jar from
# `build:server`, which is a whole-reactor `mvn verify`, so nothing there can be stale in the way
# this guards against — and that job's image is fed the buf gencode as an artifact rather than
# having `buf` on PATH, so re-running the build inside it would fail on codegen.
set -euo pipefail
cd "$(dirname "$0")/.."

PROFILES="${1:?usage: e2e-monolith.sh <spring-profiles> [java args…]}"
shift

if [ "${SC_E2E_SKIP_BUILD:-0}" = "1" ] || [ -n "${CI:-}" ]; then
  echo "› skipping the monolith build (SC_E2E_SKIP_BUILD / CI)"
else
  echo "› building the monolith jar (-am: siblings from the reactor, never a stale ~/.m2 copy)…"
  # DELETE FIRST. `package` decides whether to rebuild a jar by comparing it against the module's own
  # `target/classes` — and the boot jar's most interesting content is not there, it is the dependency
  # jars nested under BOOT-INF/lib. So a sibling can be rebuilt while the monolith's own classes are
  # untouched, and Maven correctly concludes there is nothing to do: `-am` compiles the fresh sibling,
  # the reactor holds the fresh artifact, and the jar on disk keeps the old copy inside it. Measured:
  # the e2e suite failed exactly as it did before this script existed, with the script reporting a
  # successful build. Removing the artifact is what makes "package" mean package.
  rm -f server/webui-monolith-app/target/webui-monolith-app-*.jar \
        server/webui-monolith-app/target/webui-monolith-app-*.jar.original
  mvn -q -pl server/webui-monolith-app -am package -DskipTests
fi

JAR="$(ls server/webui-monolith-app/target/webui-monolith-app-*.jar | grep -v sources | head -1)"
echo "› starting the monolith (profiles: ${PROFILES}) on :8080…"
# exec, so the JVM inherits this PID: Playwright stops a webServer by signalling the process it
# started, and a wrapper shell in between would leave the monolith holding :8080 after the run.
exec java "$@" -jar "${JAR}" --spring.profiles.active="${PROFILES}"
