#!/usr/bin/env bash
# Proves tools/monolith-jar.sh picks the monolith's runnable jar and nothing else (#250).
#
# Fixture jars, written with `jar --no-manifest` so each manifest is exactly the bytes given here —
# the jar tool would otherwise re-wrap it, and the wrapped Start-Class case is one of the points.
# Manifests are passed as printf FORMATS and written by printf itself: passed through `$(…)` they lost
# their trailing newlines, every fixture ended on Start-Class, and a reader that only ever saw the LAST
# header passed here while rejecting every real Boot jar (review of !465).
set -euo pipefail
cd "$(dirname "$0")/.."

PICK=tools/monolith-jar.sh
WORK="$(mktemp -d)"
trap 'rm -rf "${WORK}"' EXIT
APP="com.soliscode.webui.monolith.WebuiMonolithApplication"
failures=0

# jar_with DIR NAME MANIFEST-FORMAT  — a jar holding only that manifest, written by printf from the format
jar_with() {
  local src="${WORK}/src-$2"
  mkdir -p "${src}/META-INF"
  # shellcheck disable=SC2059 -- the argument IS the format: that is what keeps its trailing bytes
  printf "$3" > "${src}/META-INF/MANIFEST.MF"
  jar --create --no-manifest --file "$1/$2" -C "${src}" .
}
# Formats, echoed unexpanded. Boot's real order: Start-Class is followed by more headers and a blank line.
boot() {
  echo 'Manifest-Version: 1.0\r\nMain-Class: org.springframework.boot.loader.launch.JarLauncher\r\n'"Start-Class: $1"'\r\nSpring-Boot-Version: 4.1.0\r\nSpring-Boot-Classes: BOOT-INF/classes/\r\n\r\n'
}
plain() { echo 'Manifest-Version: 1.0\r\nCreated-By: Maven JAR Plugin\r\n\r\n'; }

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
first="$(LC_ALL=C ls "$d"/webui-monolith-app-*.jar | head -1)"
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
  'Manifest-Version: 1.0\r\nStart-Class: com.soliscode.webui.monolith.Webui\r\n MonolithApplication\r\nSpring-Boot-Version: 4.1.0\r\n\r\n'
check "reads a Start-Class wrapped onto a continuation line" 0 "$d/webui-monolith-app-0.1.0-SNAPSHOT.jar" "$d"

# 4b. Start-Class as the LAST line with no newline after it: the reader's end-of-input path. With 4 and
#     every boot() fixture (headers after it), both of the reader's paths are pinned on purpose.
d="${WORK}/last-line"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar "Manifest-Version: 1.0\r\nStart-Class: ${APP}"
check "reads a Start-Class on the final line with no newline" 0 "$d/webui-monolith-app-0.1.0-SNAPSHOT.jar" "$d"

# 4c. A per-entry section naming Start-Class does not count: only the main section does.
d="${WORK}/entry-section"; mkdir -p "$d"
jar_with "$d" webui-monolith-app-0.1.0-SNAPSHOT.jar \
  "Manifest-Version: 1.0\r\n\r\nName: x/\r\nStart-Class: ${APP}\r\n\r\n"
check "ignores a Start-Class outside the main section" 1 "" "$d"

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
