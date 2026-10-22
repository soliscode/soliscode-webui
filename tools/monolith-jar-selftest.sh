#!/usr/bin/env bash
# Proves tools/monolith-jar.sh picks the monolith's runnable jar and nothing else (#250).
#
# Fixture jars, written with `jar --no-manifest` so each manifest is exactly the bytes given here —
# the jar tool would otherwise re-wrap it, and the wrapped Start-Class case is one of the points.
set -euo pipefail
cd "$(dirname "$0")/.."

PICK=tools/monolith-jar.sh
WORK="$(mktemp -d)"
trap 'rm -rf "${WORK}"' EXIT
APP="com.soliscode.webui.monolith.WebuiMonolithApplication"
failures=0

# jar_with DIR NAME MANIFEST-TEXT  — a jar holding only that manifest
jar_with() {
  local src="${WORK}/src-$2"
  mkdir -p "${src}/META-INF"
  printf '%s' "$3" > "${src}/META-INF/MANIFEST.MF"
  jar --create --no-manifest --file "$1/$2" -C "${src}" .
}
boot() { printf 'Manifest-Version: 1.0\r\nMain-Class: org.springframework.boot.loader.launch.JarLauncher\r\nStart-Class: %s\r\n\r\n' "$1"; }
plain() { printf 'Manifest-Version: 1.0\r\nCreated-By: Maven JAR Plugin\r\n\r\n'; }

check() { # check NAME EXPECTED-EXIT EXPECTED-STDOUT DIR
  local out status=0
  out="$(bash "${PICK}" "$4" 2>"${WORK}/err")" || status=$?
  if [ "${status}" = "$2" ] && [ "${out}" = "$3" ]; then
    echo "  ok    $1"
  else
    echo "  FAIL  $1: exit ${status} (want $2), stdout '${out}' (want '$3'); stderr: $(cat "${WORK}/err")"
    failures=$((failures + 1))
  fi
}

# 1. What `mvn -P consumer-artifacts install` leaves, plus the repackage backup. The javadoc jar sorts
#    FIRST, which is how the old `ls | grep -v sources | head -1` picked it.
d="${WORK}/installed"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar "$(boot "${APP}")"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT-javadoc.jar "$(plain)"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT-sources.jar "$(plain)"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar.original "$(plain)"
first="$(ls "$d"/webui-monolith-app-*.jar | head -1)"
case "${first}" in
  *-javadoc.jar) echo "  ok    (fixture) the javadoc jar is what a name sort puts first" ;;
  *) echo "  FAIL  (fixture) expected the javadoc jar to sort first, got ${first}"; failures=$((failures + 1)) ;;
esac
check "picks the runnable jar beside javadoc, sources and .original" 0 "$d/webui-monolith-app-0.1.0-SNAPSHOT.jar" "$d"

# 2. A classifier nobody listed: still not runnable, still not picked.
d="${WORK}/unlisted"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar "$(boot "${APP}")"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT-aaa.jar "$(plain)"
check "ignores a classifier no list names" 0 "$d/webui-monolith-app-0.1.0-SNAPSHOT.jar" "$d"

# 3. A Spring Boot jar of some OTHER application is runnable, and still not ours.
d="${WORK}/other-app"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar "$(boot "${APP}")"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT-tool.jar "$(boot com.example.Tool)"
check "ignores a boot jar whose Start-Class is not the monolith" 0 "$d/webui-monolith-app-0.1.0-SNAPSHOT.jar" "$d"

# 4. Start-Class wrapped at 72 bytes, as the manifest spec allows: the continuation is joined.
d="${WORK}/wrapped"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar \
  "$(printf 'Manifest-Version: 1.0\r\nStart-Class: com.soliscode.webui.monolith.Webui\r\n MonolithApplication\r\n\r\n')"
check "reads a Start-Class wrapped onto a continuation line" 0 "$d/webui-monolith-app-0.1.0-SNAPSHOT.jar" "$d"

# 5. Only a javadoc jar: nothing to run, and it says so rather than handing java the javadoc.
d="${WORK}/javadoc-only"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT-javadoc.jar "$(plain)"
check "fails, printing nothing, when no jar is runnable" 1 "" "$d"

# 6. Two runnable versions (a stale one a skipped build left): a question, not a guess.
d="${WORK}/two"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar "$(boot "${APP}")"
jar_with "$d" webui-monolith-app-0.1.1.jar "$(boot "${APP}")"
check "fails, printing nothing, when two jars are runnable" 1 "" "$d"
grep -q "webui-monolith-app-0.1.1.jar" "${WORK}/err" && echo "  ok    ...and names them" \
  || { echo "  FAIL  the two-jar refusal does not name them: $(cat "${WORK}/err")"; failures=$((failures + 1)); }

# 7. An empty directory.
d="${WORK}/empty"; mkdir -p "$d"
check "fails on an empty directory" 1 "" "$d"

if [ "${failures}" -ne 0 ]; then
  echo "monolith-jar selftest: ${failures} failure(s)"
  exit 1
fi
echo "monolith-jar selftest: all checks passed"
