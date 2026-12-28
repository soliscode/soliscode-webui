#!/usr/bin/env bash
# Builds `tools/plugin-template` against the WORKING TREE's SPI and TCK, and asserts the build
# actually exercised them (#238).
#
# Why this exists: nothing else builds the template. It is in no reactor (`grep plugin-template
# pom.xml` finds nothing), it has no `<parent>` by design — "for a project outside this repo, which
# inherits nothing" — and no other gate names it. So a change to the PUBLISHED `webui-datasource-spi` or
# `webui-datasource-tck` can break the one consumer shaped like an external author's project while
# `mvn verify` at the root stays green. Three MRs in a row (#210, #239, #241) changed those jars and
# needed a hand-run build that no gate would have performed.
#
# TWO WAYS THIS COULD REPORT A FALSE GREEN, both closed below:
#
#   1. STALE RESOLUTION. The template asks for `${webui.version}` = 0.1.0-SNAPSHOT, which Maven takes
#      from ~/.m2 — i.e. whatever was last installed, possibly months old. A plain
#      `mvn -f tools/plugin-template/pom.xml verify` can therefore pass against code that no longer
#      exists. The same trap `tools/enforcer-selftest/selftest.sh` was written around, where a
#      `<relativePath>` outside the repo silently resolved a months-old parent. Closed by INSTALLING
#      every in-repo artifact the template resolves directly (see TEMPLATE_DEPS), so what it resolves
#      is what this script just built — freshness by construction rather than by assertion. Getting
#      that SET right is the whole of the property: the first version installed the SPI and TCK and
#      trusted `-am` for the rest, which silently omitted webui-plugin-host.
#
#   2. A BUILD THAT EXERCISES NOTHING. Most TCK cases are capability-gated, so a green template build
#      whose suites all SKIPPED would look identical to one that conformed (#215's shape, and
#      `verify-a-gate-not-just-its-config`'s). Closed by asserting an executed-test floor per suite,
#      and by name on the one case that makes the template unique: `FixMarketDataPluginTckTest` is one
#      of only three suites in the monorepo with a non-empty `scopeParams()`, so it is the only place
#      outside `server/` where the scoped-row conformance cases run at all.
#
# Run: tools/plugin-template/verify.sh
# After: any change to webui-datasource-spi's or webui-datasource-tck's MAIN sources.
# Precondition: a warmed ~/.m2 (it runs Maven with -o). Run it after at least one `mvn verify`.
#
# RELEASED MODE (ADR-0043 D7.3): tools/plugin-template/verify.sh --released 0.1.N --repo <url>
#   Builds the template against a RELEASED coordinate instead of the working tree: no install, the
#   template's `webui-release` profile (the one consumers copy) adds <url>, and Maven runs ONLINE —
#   offline Maven refuses a file:// repository. The same exact counts and by-name check apply. It
#   refuses to run while ~/.m2 already holds com.soliscode.webui:*:0.1.N, because the build would then
#   resolve the cache and prove nothing about the repository; tools/release/release.sh purges first.
#   Afterwards every com.soliscode.webui:*:0.1.N in ~/.m2 must name the template's repository id
#   (`webui-plugin-release`) in `_remote.repositories`. That is what proves <url> was asked: a
#   ~/.m2/settings.xml repository with the SAME id replaces a POM's, and the documented one
#   (the user guide's Installation page, `webui-release`) did exactly that, so <url> was ignored (#292). Its own id is not
#   the whole answer: measured, a settings repository is asked BEFORE the POM's, so one that already held
#   0.1.N would supply it. A release cannot meet that (release.sh refuses a V the final repository has),
#   and this check fails rather than passes if it ever does, or if a settings mirror takes the request.
set -uo pipefail

RELEASED=""
REPO=""
while [ $# -gt 0 ]; do
    case "$1" in
        --released) RELEASED="$2"; shift 2 ;;
        --repo) REPO="$2"; shift 2 ;;
        *) printf 'usage: %s [--released <version> --repo <url>]\n' "$0" >&2; exit 2 ;;
    esac
done
if [ -n "$RELEASED" ] && [ -z "$REPO" ]; then
    printf '%s: --released needs --repo\n' "$0" >&2; exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEMPLATE="$ROOT/tools/plugin-template"
FAILURES=0

note() { printf '%s\n' "$*"; }
fail() { printf '  FAIL  %s\n' "$*"; FAILURES=$((FAILURES + 1)); }
pass() { printf '  ok    %s\n' "$*"; }

# EVERY in-repo artifact the template resolves DIRECTLY, derived from its POM rather than guessed:
#   webui-datasource-spi (provided), webui-common (provided), webui-datasource-tck + webui-plugin-host
#   (test). `-am` is not enough on its own — it builds a module's UPSTREAM dependencies, and
#   webui-plugin-host is a downstream SIBLING of the SPI, so an earlier version of this script installed
#   only the SPI and TCK and left `PluginPackagingIT` resolving a possibly-stale host jar. That is the
#   jar whose `PluginDiscovery`/`PluginRegistry` the IT exercises, i.e. exactly the packaging contract
#   this gate claims to verify — and #241 changed `webui-plugin-host`, so the hole was live on the first
#   branch the gate was pointed at. Listed explicitly so adding a direct dependency to the template
#   without adding it here is the kind of omission a reader can see.
TEMPLATE_DEPS="server/webui-datasource-spi,server/webui-common,server/webui-datasource-tck,server/webui-plugin-host"

mkdir -p "$ROOT/target"   # the log redirections below are what fail first if it is absent

if [ -z "$RELEASED" ]; then
    # `clean`: a non-clean install can jar classes an IDE compiled into target/ (ADR-0043 D4).
    note "== 1. installing the template's in-repo dependencies from the working tree"
    if ! mvn -o -q -f "$ROOT/pom.xml" clean install -DskipTests -Djacoco.skip=true \
            -pl "$TEMPLATE_DEPS" -am > "$ROOT/target/template-install.log" 2>&1; then
        note "  the install FAILED — the template cannot be tested against this tree:"
        tail -25 "$ROOT/target/template-install.log" | sed 's/^/    /'
        exit 1
    fi
    pass "installed from $ROOT: $TEMPLATE_DEPS"
    MVN_ARGS=(-o)
    LOG="$ROOT/target/template-verify.log"
else
    note "== 1. released mode: com.soliscode.webui:*:$RELEASED from $REPO only"
    CACHED="$(ls -d "${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"/com/soliscode/webui/*/"$RELEASED" 2>/dev/null | head -3)"
    if [ -n "$CACHED" ]; then
        note "  ~/.m2 already holds $RELEASED, so the build would resolve the cache, not $REPO:"
        printf '    %s\n' $CACHED
        exit 1
    fi
    pass "~/.m2 holds no $RELEASED; every webui coordinate must come from $REPO"
    MVN_ARGS=(-P webui-release -Dwebui.version="$RELEASED" -Dwebui.release.repo="$REPO")
    LOG="$ROOT/target/template-verify-$RELEASED.log"
fi

note "== 2. building the template"
# Reports from an EARLIER build would otherwise satisfy step 3 when this one fails before its tests run
# (it did, on an unresolvable dependency: three "ok" lines under a red build).
rm -rf "$TEMPLATE/target"
BUILD_OK=1
mvn "${MVN_ARGS[@]}" -f "$TEMPLATE/pom.xml" clean verify > "$LOG" 2>&1 || BUILD_OK=0
if [ "$BUILD_OK" -eq 1 ]; then
    pass "mvn verify (see $LOG)"
else
    fail "mvn verify — the template no longer builds against ${RELEASED:-this tree}"
    grep -E "^\[ERROR\]" "$LOG" | head -15 | sed 's/^/    /'
fi

# A floor per suite AND by name, because a capability-gated kit skips most of itself by design: a
# suite reporting "17 total, 17 skipped" is green and proves nothing.
note "== 3. asserting the build exercised the kit, rather than skipping it"
assert_ran() {
    local suite="$1" min="$2"
    local report
    report="$(ls "$TEMPLATE"/target/*-reports/*"$suite".xml 2>/dev/null | head -1)"
    if [ -z "$report" ]; then
        fail "$suite — no surefire/failsafe report; the suite did not run at all"
        return
    fi
    local ran
    ran="$(python3 - "$report" <<'PY'
import sys, xml.etree.ElementTree as ET
r = ET.parse(sys.argv[1]).getroot()
print(int(r.get('tests', '0')) - int(r.get('skipped', '0')))
PY
)"
    if [ "${ran:-0}" -ne "$min" ]; then
        fail "$suite ran $ran case(s), expected exactly $min — if that is a deliberate kit change,"
        fail "  update the number here after checking WHICH case stopped running"
    else
        pass "$suite ran $ran case(s)"
    fi
}

# EXACT counts, not comfortable floors, and M2 is why: with the floor at 8 the scoped case stopped
# running, the count fell 9 -> 8, and the gate stayed green on this check alone. A loose floor hides
# exactly the regression the gate exists for. If a legitimate kit change moves a number, moving it
# here should be a deliberate edit — that is the moment to look at what stopped running.
assert_ran "FixMarketDataPluginTckTest" 9
assert_ran "AdminServicePluginTckTest" 3
assert_ran "PluginPackagingIT" 3

# BY NAME, not just by count: this is the case the template exists to cover from outside `server/`.
SCOPED_REPORT="$(ls "$TEMPLATE"/target/surefire-reports/*FixMarketDataPluginTckTest.xml 2>/dev/null | head -1)"
if [ -z "$SCOPED_REPORT" ]; then
    fail "subscribedRowsBelongToTheScopeAskedFor — no report to read"
elif python3 - "$SCOPED_REPORT" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
for case in root.iter('testcase'):
    if case.get('name') == 'subscribedRowsBelongToTheScopeAskedFor':
        sys.exit(0 if case.find('skipped') is None else 1)
sys.exit(2)
PY
then
    pass "subscribedRowsBelongToTheScopeAskedFor RAN (the scoped-conformance case, outside server/)"
else
    fail "subscribedRowsBelongToTheScopeAskedFor did not run — the template is one of only three"
    fail "  suites with a non-empty scopeParams(), so skipping it leaves scoped conformance"
    fail "  unexercised for every out-of-repo author"
fi

if [ -n "$RELEASED" ]; then
    note "== 4. every webui $RELEASED artifact came from $REPO (the template's repository id)"
    if python3 -I "$ROOT/tools/release/release_lib.py" resolved-from \
            "${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}" "$RELEASED" webui-plugin-release "$REPO"
    then
        pass "each one records the repository webui-plugin-release, i.e. $REPO"
    else
        fail "some webui $RELEASED artifact came from another repository (listed above), so the"
        fail "  build did not prove $REPO; a ~/.m2/settings.xml repository or mirror may shadow it"
    fi
fi

note ""
if [ "$FAILURES" -eq 0 ]; then
    note "plugin-template gate: OK"
    exit 0
fi
note "plugin-template gate: $FAILURES failure(s)"
exit 1
