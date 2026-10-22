#!/usr/bin/env bash
# Prints the path of the monolith's RUNNABLE jar: the one Spring Boot repackaged with
# Start-Class: com.soliscode.webui.monolith.WebuiMonolithApplication (#250).
#
#   JAR="$(tools/monolith-jar.sh)"            # server/webui-monolith-app/target
#   JAR="$(tools/monolith-jar.sh some/dir)"   # any directory (the selftest uses this)
#
# Chosen by what the jar IS, not by what its name excludes. The scripts used to take
# `ls …-*.jar | grep -v sources | head -1`, and `mvn -P consumer-artifacts install` also leaves
# `…-SNAPSHOT-javadoc.jar` there — which sorts FIRST (`-` before `.`), so it was the one picked. Adding
# `javadoc` to the exclusions would fix that classifier and leave the next one to do it again.
#
# Exactly one or it fails, naming what it found: two runnable jars (a stale version left by a skipped
# build) is a question for the person running it, not a guess for this script. Exits 1 with nothing on
# stdout, so `JAR="$(…)"` under `set -e` stops the caller.
set -euo pipefail

DIR="${1:-$(cd "$(dirname "$0")/.." && pwd)/server/webui-monolith-app/target}"
START_CLASS="com.soliscode.webui.monolith.WebuiMonolithApplication"

if ! command -v unzip >/dev/null 2>&1; then
  echo "monolith-jar: unzip is required to read jar manifests" >&2
  exit 1
fi

# The MAIN section's Start-Class (it ends at the first blank line), with continuation lines (a leading
# space, after the 72-byte wrap) joined.
start_class_of() {
  unzip -p "$1" META-INF/MANIFEST.MF 2>/dev/null | tr -d '\r' \
    | awk 'NR > 1 && /^ / { line = line substr($0, 2); next } { if (NR > 1) print line; line = $0 } END { print line }' \
    | sed -n '/^$/q; s/^Start-Class: //p'
}

found=()
shopt -s nullglob
for jar in "${DIR}"/webui-monolith-app-*.jar; do
  if [ "$(start_class_of "${jar}")" = "${START_CLASS}" ]; then
    found+=("${jar}")
  fi
done

if [ "${#found[@]}" -eq 1 ]; then
  printf '%s\n' "${found[0]}"
  exit 0
fi
if [ "${#found[@]}" -eq 0 ]; then
  echo "monolith-jar: no runnable webui-monolith-app jar in ${DIR}" >&2
else
  echo "monolith-jar: ${#found[@]} runnable webui-monolith-app jars in ${DIR} — remove the stale one(s):" >&2
  printf '  %s\n' "${found[@]}" >&2
fi
exit 1
