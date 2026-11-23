#!/usr/bin/env bash
# The panel packs of a release install by the documented recipe, and the release's UI server serves them
# (ADR-0046 D9).
#
#   tools/release/pack-install-check.sh <version> <repository-url> <webui-monolith-app jar>
#
# 1. Installs every pack with docs/user-guide/how-to/pack-install/pom.xml and EXACTLY the command
#    docs/user-guide/how-to/install-panel-packs.md shows, from <repository-url> (staging, during a release). The pom resolves
#    each pack through the BOM, so a BOM entry with the wrong type or version fails here. It runs TWICE,
#    `rm -rf` first each time, as an upgrade would: the second run must reinstall despite the plugin's
#    markers (`-DoverWriteReleases=true`), or an operator re-running it gets an empty directory.
#    Then every com.soliscode.webui:*:<version> in ~/.m2 must record the install pom's repository id
#    (`webui-pack-install`) in `_remote.repositories`: "it installed" does not say from WHERE, and a
#    ~/.m2/settings.xml repository or mirror is asked before the POM's (#292). So it refuses to start
#    while ~/.m2 already holds <version>, which would be resolved from the cache instead
#    (tools/release/release.sh purges immediately before calling it). ~/.m2 means $MAVEN_REPO_LOCAL or
#    ~/.m2/repository, release.sh's convention; Maven itself does not read that variable, and a mismatch
#    fails safe here ("nothing was resolved").
# 2. Starts the jar with NO profile (what a consumer runs; its bundled document names no pack) on a free
#    port, with that packs directory, and waits up to 120 s for /packs/index.json.
# 3. Checks the index lists every pack with its bundle and no problem, and that each bundle is served as
#    a module that must not be sniffed.
#
# The JVM is stopped and the scratch directory removed on EVERY exit: the trap is armed before either
# exists (the latch-ordering rule).
set -euo pipefail

[[ $# -eq 3 ]] || { echo "usage: $0 <version> <repository-url> <webui-monolith-app jar>" >&2; exit 2; }
VERSION="$1" REPO="$2" JAR="$3"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

WORK="" PID=""
cleanup() {
  if [[ -n "$PID" ]]; then kill "$PID" 2>/dev/null || true; wait "$PID" 2>/dev/null || true; fi
  [[ -n "$WORK" ]] && rm -rf "$WORK" || true
}
trap cleanup EXIT
WORK="$(mktemp -d "${TMPDIR:-/tmp}/webui-pack-install.XXXXXX")"
fail() { echo "pack-install-check: $*" >&2; exit 1; }

[[ -f "$JAR" ]] || fail "no UI server jar at $JAR"
M2="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"
cached="$(ls -d "$M2"/com/soliscode/webui/*/"$VERSION" 2>/dev/null | head -3 || true)"
[[ -z "$cached" ]] || fail "~/.m2 already holds $VERSION, so the install would resolve the cache, not $REPO: $cached"
PACKS="$WORK/packs"
mkdir -p "$PACKS"
# A copy of the documented pom, so the plugin's markers land in the scratch directory, not the checkout.
cp "$root/docs/user-guide/how-to/pack-install/pom.xml" "$WORK/pom.xml"
ids=()
for d in "$root"/client/packs/*/; do [[ -f "$d/pack.json" ]] && ids+=("$(basename "$d")"); done
[[ ${#ids[@]} -gt 0 ]] || fail "no packs under client/packs"

# The command below must BE the documented one: its goal and every -D flag name must appear in the
# README's command, and vice versa (values differ: paths, the version, the repository). Otherwise an edit
# to the README would leave this check passing on a recipe nobody is told to run.
INSTALL_FLAGS="dependency:unpack-dependencies -Dwebui.version -DincludeTypes -DoutputDirectory -DoverWriteReleases"
python3 -I - "$root/docs/user-guide/how-to/install-panel-packs.md" $INSTALL_FLAGS <<'PY' || fail "the documented install command is not the one this check runs"
import re, sys
text = open(sys.argv[1], encoding="utf-8").read()
# A backslash-newline continues the command; tried FIRST, or `[^\n]` eats the backslash and stops there.
m = re.search(r"mvn -f pack-install/pom\.xml((?:\\\n|[^\n])*)", text)
if not m:
    sys.exit("install-panel-packs.md shows no `mvn -f pack-install/pom.xml` command")
words = m.group(1).replace("\\\n", " ").split()
documented = sorted(w.split("=")[0] for w in words if w.startswith("-D") or ":" in w)
expected = sorted(sys.argv[2:])
if documented != expected:
    sys.exit(f"documented {documented}, this check runs {expected}")
PY

install() {
  for id in "${ids[@]}"; do rm -rf "${PACKS:?}/$id"; done
  # docs/user-guide/how-to/install-panel-packs.md, verbatim but for the paths and -Dwebui.release.repo.
  mvn -B -q -f "$WORK/pom.xml" -Dwebui.version="$VERSION" -Dwebui.release.repo="$REPO" \
      dependency:unpack-dependencies -DincludeTypes=zip -DoutputDirectory="$PACKS" -DoverWriteReleases=true \
      > "$WORK/install-$1.log" 2>&1 || { tail -20 "$WORK/install-$1.log" >&2; fail "install run $1 failed"; }
  for id in "${ids[@]}"; do
    [[ -f "$PACKS/$id/pack.json" && -f "$PACKS/$id/pack-index.json" ]] \
      || fail "install run $1 left $PACKS/$id incomplete: $(ls -A "$PACKS/$id" 2>/dev/null | tr '\n' ' ')"
  done
}
install 1
install 2   # a reinstall of the same version, as an upgrade's re-run would be
echo "  ok    ${ids[*]} installed by the documented recipe, twice"
python3 -I "$root/tools/release/release_lib.py" resolved-from "$M2" "$VERSION" webui-pack-install "$REPO" \
  || fail "a webui $VERSION artifact came from another repository (listed above), not $REPO"
echo "  ok    every webui $VERSION artifact came from $REPO (the install pom's repository)"

PORT="$(python3 -I -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
java -jar "$JAR" --server.port="$PORT" --webui.packs.dir="$PACKS" > "$WORK/server.log" 2>&1 &
PID=$!
BASE="http://127.0.0.1:$PORT"
for _ in $(seq 1 120); do
  kill -0 "$PID" 2>/dev/null || { tail -30 "$WORK/server.log" >&2; fail "the UI server exited during startup"; }
  curl -fsS --max-time 5 -o "$WORK/index.json" "$BASE/packs/index.json" 2>/dev/null && break
  sleep 1
done
[[ -s "$WORK/index.json" ]] || { tail -30 "$WORK/server.log" >&2; fail "no /packs/index.json within 120 s"; }

bundles="$(python3 -I - "$WORK/index.json" "${ids[@]}" <<'PY'
import json, sys
index = json.load(open(sys.argv[1]))
by_id = {e["declaration"]["id"]: e for e in index.get("operator", [])}
problems = []
for pid in sys.argv[2:]:
    e = by_id.get(pid)
    if e is None:
        problems.append(f"{pid} is not in the index")
    elif e.get("bundle") is None or e.get("problem") is not None:
        problems.append(f"{pid}: bundle {e.get('bundle')!r}, problem {e.get('problem')!r}")
    else:
        print(e["bundle"])
if problems:
    sys.exit("; ".join(problems))
PY
)" || fail "the index does not serve every pack"
while read -r bundle; do
  headers="$(curl -fsS --max-time 10 -D - -o /dev/null "$BASE$bundle")" || fail "GET $bundle failed"
  grep -qi '^content-type: text/javascript' <<<"$headers" || fail "$bundle is not served as text/javascript"
  grep -qi '^x-content-type-options: nosniff' <<<"$headers" || fail "$bundle is served without nosniff"
done <<<"$bundles"
echo "  ok    the UI server lists ${ids[*]} with a bundle each, served as modules with nosniff"
