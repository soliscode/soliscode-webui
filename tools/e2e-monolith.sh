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
# SC_E2E_SWP_PORT moves the SWP gateway off 8080 (#219). An application whose own services use 8080
# has to run the monolith elsewhere, and the suite has to be able to follow it. The Playwright configs
# read the same variable and pass VITE_SWP_URL to the client BUILD — Vite substitutes it at bundle
# time, so exporting it at preview time would be too late.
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
  # Regenerate the protobuf gencode only when a `.proto` (or the plugin pinning in buf.gen.yaml) is
  # newer than what was generated from it. `buf generate` runs its plugins REMOTELY, so Maven's
  # unconditional codegen step turns every suite run into a network round trip — and a burst of runs
  # hits the BSR's rate limit ("resource_exhausted: too many requests"), which fails the build, which
  # (having deleted the jar above) leaves the harness with nothing to start. Turbo already applies
  # exactly this rule to the client half through the codegen task's inputs/outputs; this is the same
  # rule for the Maven half — a freshness CHECK, not a blanket skip.
  #
  # The stamp is written by THIS script, after a build that actually generated, and only if that build
  # succeeded. The output directory's own mtime cannot say that: `clean: true` recreates the tree at
  # the START of a generate, so a generate that then fails leaves a directory newer than every proto
  # and emptier than the compiler needs — and the next run would skip codegen and package a stale
  # `target/classes`, which is the exact staleness this script exists to make impossible.
  GENERATED=server/webui-protocol/target/generated-sources/protobuf
  STAMP=server/webui-protocol/target/.buf-generate-ok
  BUF_ARGS=""
  if [ -f "${STAMP}" ] && [ -d "${GENERATED}" ] &&
     [ -z "$(find protocol/swp buf.gen.yaml -newer "${STAMP}" -print -quit 2>/dev/null)" ]; then
    BUF_ARGS="-Dbuf.generate.skip=true"
  fi
  rm -f server/webui-monolith-app/target/webui-monolith-app-*.jar \
        server/webui-monolith-app/target/webui-monolith-app-*.jar.original
  # shellcheck disable=SC2086 -- BUF_ARGS is one optional flag, and must word-split when empty
  mvn -q -pl server/webui-monolith-app -am package -DskipTests ${BUF_ARGS}
  if [ -z "${BUF_ARGS}" ]; then
    # Reached only when codegen ran AND the build succeeded — `set -e` exits above otherwise.
    touch "${STAMP}"
  fi
fi

# The RUNNABLE jar, by its manifest, not by name (#250): a `-javadoc.jar` from a consumer-artifacts
# install sorts first and was the one a name pattern picked. `|| true` so the message below is
# reachable: the helper says what it found on stderr, and this says what to do about it.
JAR="$(tools/monolith-jar.sh || true)"
if [ -z "${JAR}" ]; then
  echo "no monolith jar in server/webui-monolith-app/target — run this script without" >&2
  echo "SC_E2E_SKIP_BUILD (a previous build may have failed and removed it)." >&2
  exit 1
fi
# Panel packs (ADR-0045 D10, #275; ADR-0046), for the dev-harness suite only (profiles exactly `dev`):
# the probe and the finance pack, both BUILT HERE with the SDK's preset as a third party's pack would be
# (no pack is compiled into the shell, so finance renders only if installed), plus the static fixtures.
# Built before the JVM starts and before Playwright's next web server (the preview, whose root build
# would otherwise race this one): Playwright starts web servers one at a time, each awaited.
# Installed into a FRESH temporary directory, so a pack from an earlier run cannot linger.
# SC_E2E_SKIP_BUILD / CI use the probe's existing dist, the same stated trade as the jar above, and
# refuse to start without one. (When CI returns, its integration job needs both dists as artifacts.)
PACKS_ARGS=()
if [ "${PROFILES}" = "dev" ]; then
  PROBE=client/fixtures/packs/probe
  FINANCE=client/packs/finance
  if [ "${SC_E2E_SKIP_BUILD:-0}" != "1" ] && [ -z "${CI:-}" ]; then
    echo "› building the probe and finance panel packs…"
    pnpm --silent turbo run build --filter=@soliscode/fixture-pack-probe --filter=@soliscode/pack-finance \
      --output-logs=errors-only
  fi
  for built in "${PROBE}" "${FINANCE}"; do
    if [ ! -f "${built}/dist/pack-index.json" ]; then
      echo "no built pack in ${built}/dist — run this script without SC_E2E_SKIP_BUILD." >&2
      exit 1
    fi
  done
  # `exec` below leaves no cleanup hook, so the previous runs' directories go here instead.
  rm -rf "${TMPDIR:-/tmp}"/webui-e2e-packs.*
  PACKS_DIR="$(mktemp -d "${TMPDIR:-/tmp}/webui-e2e-packs.XXXXXX")"
  mkdir -p "${PACKS_DIR}/probe"
  cp "${PROBE}"/dist/* "${PACKS_DIR}/probe/"
  mkdir -p "${PACKS_DIR}/finance"
  cp "${FINANCE}"/dist/* "${PACKS_DIR}/finance/"
  cp -R client/fixtures/static-packs/stale "${PACKS_DIR}/stale"
  rm -f "${PACKS_DIR}/stale/README.md"
  echo "› panel packs → ${PACKS_DIR}"
  PACKS_ARGS=(--webui.packs.dir="${PACKS_DIR}")
fi

SWP_PORT="${SC_E2E_SWP_PORT:-8080}"
echo "› starting the monolith (profiles: ${PROFILES}) on :${SWP_PORT}…"
# exec, so the JVM inherits this PID: Playwright stops a webServer by signalling the process it
# started, and a wrapper shell in between would leave the monolith holding :8080 after the run.
#
# SC_E2E_SERVER_LOG captures the server's own output, which is otherwise thrown away: Playwright
# pipes a webServer's stderr and IGNORES its stdout, so Spring's log — every WARNING, every DEBUG
# line a diagnosis needs — never reaches the run's output. Diagnosing anything server-side otherwise
# means starting the monolith by hand, which the reuse rules deliberately make awkward.
if [ -n "${SC_E2E_SERVER_LOG:-}" ]; then
  echo "› server log → ${SC_E2E_SERVER_LOG}"
  exec java "$@" -jar "${JAR}" --spring.profiles.active="${PROFILES}" \
      --server.port="${SWP_PORT}" ${PACKS_ARGS[@]+"${PACKS_ARGS[@]}"} > "${SC_E2E_SERVER_LOG}" 2>&1
fi
exec java "$@" -jar "${JAR}" --spring.profiles.active="${PROFILES}" --server.port="${SWP_PORT}" \
  ${PACKS_ARGS[@]+"${PACKS_ARGS[@]}"}
