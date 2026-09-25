#!/usr/bin/env bash
# Asserts that the ADR-0024 native-code ban (`ban-native-deps`) is actually LIVE and correctly
# SCOPED — the server-side counterpart of `pnpm lint:selftest`.
#
# Why this exists: #129 narrowed the rule so it bans OSHI/JNA in compile/runtime scope but allows
# them in TEST scope, because Testcontainers pulls JNA at every version and a test-scope ban made
# six modules unbuildable while protecting nothing. A narrowed gate fails silently in two ways:
#
#   1. TOO WIDE again — someone drops the <includes> exceptions and every Testcontainers module
#      stops building. Loud, self-correcting; not the dangerous one.
#   2. TOO NARROW — someone "fixes" a build break by widening the exception to all scopes, or by
#      setting ban-native-deps.skip=true, and native code walks into a shipped artifact while
#      `mvn verify` stays green. That is the failure this script exists to catch.
#
# Method: build a scratch module whose parent is the REAL root pom and run the real rule against it,
# once per (dependency, scope) combination, asserting the verdict.
#
# The trap this script had to be written around: with `<relativePath>` pointing outside the repo,
# Maven silently resolved a MONTHS-OLD webui-parent from ~/.m2 instead, so the probe tested a rule
# that no longer exists. The freshness check below is the guard — it asserts the rule's own message
# matches the one in the working tree's pom.xml, so a stale-parent resolution fails loudly rather
# than producing a confident verdict about the wrong config.
#
# Precondition: a warmed local repository. The script runs Maven with `-o`, and uses
# `help:effective-pom` and `dependency:list`, whose plugins are not guaranteed to be cached on a
# COLD ~/.m2 — so run it after at least one `mvn verify`, which is the normal case for a gate. If
# the local repo is cold it fails loudly ("could not resolve the effective pom" / "the transitive
# probe no longer brings JNA") rather than reporting a false green, which is the property that
# matters for a script guarding a security rule.
#
# Run: tools/enforcer-selftest/selftest.sh
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$ROOT/target/enforcer-selftest"
FAILURES=0

note() { printf '%s\n' "$*"; }
fail() { printf '  FAIL  %s\n' "$*"; FAILURES=$((FAILURES + 1)); }
pass() { printf '  ok    %s\n' "$*"; }

# Strips JNA from a probe dependency so an OSHI assertion cannot be satisfied by the JNA exclude.
# The artifactId wildcard is load-bearing: oshi-core pulls `jna` AND `jna-platform`, so excluding
# only `jna` left `jna-platform` matching `net.java.dev.jna:*` — the OSHI probe was still being
# rejected by the JNA rule and still proved nothing. Caught by mutation, not by reading.
JNA_EXCLUSION='
      <exclusions>
        <exclusion>
          <groupId>net.java.dev.jna</groupId>
          <artifactId>*</artifactId>
        </exclusion>
      </exclusions>'

mkdir -p "$WORK"
trap 'rm -rf "$WORK"' EXIT

# A scratch module inheriting the REAL root pom (relativePath stays inside the repo — see above).
write_pom() {
  local group="$1" artifact="$2" version="$3" scope_xml="$4" exclusions_xml="${5:-}"
  cat > "$WORK/pom.xml" <<POMEOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>com.soliscode.webui</groupId>
    <artifactId>webui-parent</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <relativePath>../../pom.xml</relativePath>
  </parent>
  <artifactId>enforcer-selftest</artifactId>
  <dependencies>
    <dependency>
      <groupId>${group}</groupId>
      <artifactId>${artifact}</artifactId>
${version:+      <version>${version}</version>}${scope_xml}${exclusions_xml}
    </dependency>
  </dependencies>
</project>
POMEOF
}

# Returns: 0 = the rule ACCEPTED the module, 1 = the rule REJECTED it, 2 = Maven failed for some
# other reason. That third case matters more than it looks: a non-zero exit read as "the ban worked"
# means an unresolvable dependency — an empty ~/.m2 under `-o`, a network-less CI box — makes every
# "is banned" assertion pass without the rule doing anything at all. The verdict is therefore taken
# from the rule's own output, not from the exit code alone.
# The execution to probe. Parameterised because this script grew a second rule (#213) and the first
# version ran every new probe against `ban-native-deps` — which accepts JUnit, so the JUnit checks
# reported confidently about a rule they never invoked. A probe that names the wrong target looks
# exactly like a rule that does not work.
RULE_EXEC="${RULE_EXEC:-ban-native-deps}"

run_rule() {
  # shellcheck disable=SC2086  # EXTRA_ARGS is a deliberate word-split of -D flags
  if mvn -o -q "enforcer:enforce@${RULE_EXEC}" ${EXTRA_ARGS:-} -f "$WORK/pom.xml" > "$WORK/out.log" 2>&1; then
    return 0
  fi
  if grep -qF 'BannedDependencies failed' "$WORK/out.log"; then
    return 1
  fi
  return 2
}

# Assert a verdict, treating "Maven broke" as a hard error rather than as evidence either way.
expect() {
  local want="$1" label="$2"
  run_rule
  case "$?:$want" in
    2:*)       fail "$label — MAVEN FAILED, so this proves nothing"; sed -n '1,15p' "$WORK/out.log" ;;
    1:banned)  pass "$label is banned" ;;
    0:allowed) pass "$label is allowed" ;;
    0:banned)  fail "$label was ACCEPTED — the ban is not protecting shipped artifacts" ;;
    1:allowed) fail "$label was REJECTED — #129 has regressed and Testcontainers modules will not build" ;;
  esac
}

# --- 0. Freshness: are we even testing the rule in the working tree? -----------------------------
# Resolved from the EFFECTIVE POM, not from a rule failure message. An earlier version of this
# script read the marker out of the enforcer's error output, which only exists when the rule FAILS —
# so widening the rule made every case pass, the marker vanished, and the script blamed a stale
# parent for what was actually the regression it was built to catch. A freshness check must not
# depend on the outcome it is trying to qualify.
MARKER='TEST-scope JNA is allowed'
note "ban-native-deps selftest (ADR-0024, #129)"

if ! grep -qF "$MARKER" "$ROOT/pom.xml"; then
  fail "the marker phrase is missing from pom.xml — update MARKER in this script alongside the rule"
  exit 1
fi

write_pom net.java.dev.jna jna 5.13.0 ''
if ! mvn -o -q help:effective-pom -f "$WORK/pom.xml" -Doutput="$WORK/effective.xml" > "$WORK/out.log" 2>&1; then
  fail "could not resolve the effective pom for the scratch module"
  cat "$WORK/out.log"
  exit 1
fi
if ! grep -qF "$MARKER" "$WORK/effective.xml"; then
  fail "STALE PARENT: the resolved rule is not the one in pom.xml (check <relativePath> and ~/.m2)"
  exit 1
fi
pass "the rule under test is the one in the working tree"

# --- 1. Every SHIPPING scope is banned — the property that protects the product -------------------
# Not just the default scope: the exception is written `:test`, and the way this gets loosened by
# accident is someone adding `:runtime` (or dropping the scope segment) to fix a build break. Each
# shipping scope is asserted separately so the failure names which one opened up.
for scope in "" "compile" "runtime" "provided"; do
  scope_xml=""
  [ -n "$scope" ] && scope_xml="
      <scope>$scope</scope>"
  for dep in "net.java.dev.jna:jna:5.13.0" "com.github.oshi:oshi-core:6.8.0"; do
    IFS=: read -r g a v <<< "$dep"
    # oshi-core pulls JNA itself, so an OSHI probe would still be rejected by the JNA exclude even if
    # the `com.github.oshi:*` exclude were deleted — the assertion would pass while proving nothing
    # about the exclude it names. Excluding JNA from the probe leaves only OSHI to trip the rule, so
    # each exclude is proven on its own.
    excl=""
    [ "$g" = "com.github.oshi" ] && excl="$JNA_EXCLUSION"
    write_pom "$g" "$a" "$v" "$scope_xml" "$excl"
    expect banned "${scope:-default}-scope $g:$a"
  done
done

# --- 2. Test scope is allowed — the #129 narrowing, so the six Testcontainers modules build -------
for dep in "net.java.dev.jna:jna:5.13.0" "com.github.oshi:oshi-core:6.8.0"; do
  IFS=: read -r g a v <<< "$dep"
  excl=""
  [ "$g" = "com.github.oshi" ] && excl="$JNA_EXCLUSION"
  write_pom "$g" "$a" "$v" '
      <scope>test</scope>' "$excl"
  expect allowed "test-scope $g:$a"
done

# --- 3. TRANSITIVE reach, in both directions ------------------------------------------------------
# Everything above is a DIRECT dependency, and #129 was never about those — the JNA that broke six
# builds arrived three levels down. A rule with searchTransitive disabled, or an exception that
# somehow stopped applying transitively, would sail through section 1 and 2 while missing every case
# that actually occurs. So probe the real chain: testcontainers core -> zerodep -> jna.
# No version: whatever the parent's dependencyManagement resolves is what every module in the repo
# resolves, so it is guaranteed to be in the local repository after any build — which a hard-coded
# 2.0.5 is not, on a clean checkout running `mvn -o`.
g="org.testcontainers" a="testcontainers" v=""

write_pom "$g" "$a" "$v" ''

# The probe has a PREMISE — that this artifact still drags JNA in transitively — and a probe whose
# premise has quietly stopped holding tests nothing while looking healthy. Two ways it can rot: the
# artifact fails to resolve (empty ~/.m2 under `-o`), or Testcontainers changes its Docker transport
# in some future version and stops pulling JNA at all. Both would leave the assertions below passing
# for no reason, so the premise is checked rather than assumed.
if ! mvn -o -q dependency:list -f "$WORK/pom.xml" -DoutputFile="$WORK/deps.txt" > "$WORK/out.log" 2>&1 \
   || ! grep -qF 'net.java.dev.jna:jna' "$WORK/deps.txt"; then
  fail "the transitive probe ($a) no longer brings JNA — resolve it, or pick a chain that does"
  sed -n '1,10p' "$WORK/out.log"
else
  pass "the transitive probe still reaches JNA (premise holds)"
fi

expect banned "TRANSITIVE compile-scope JNA (via $a; searchTransitive off?)"

write_pom "$g" "$a" "$v" '
      <scope>test</scope>'
expect allowed "TRANSITIVE test-scope JNA (via $a) — the exact #129 shape"

# --- 2b. JUnit is confined to test scope (#213) ---------------------------------------------------
# The sibling ban, and it exists for the same reason: two modules published a reusable suite as a
# test-jar and raised JUnit to COMPILE scope so that jar's consumers would get it, which handed JUnit
# to every consumer of the MAIN artifact as well. Nothing in this repo failed when that was wrong --
# every in-repo consumer declares its own JUnit and Maven's nearest-wins then suppresses the
# transitive edge -- so the mistake lived in two modules at once and was only visible from outside.
#
# Same failure modes as the ban above. TOO NARROW is the dangerous one: someone "fixes" a build break
# by widening the include to all scopes, and a test framework walks back into a shipped artifact while
# `mvn verify` stays green.
JUNIT_MARKER='JUnit belongs in TEST scope only'
note "ban-test-frameworks-outside-test-scope selftest (#213)"

if ! grep -qF "$JUNIT_MARKER" "$ROOT/pom.xml"; then
  fail "the JUnit marker phrase is missing from pom.xml — update JUNIT_MARKER alongside the rule"
else
  RULE_EXEC=ban-test-frameworks-outside-test-scope
  write_pom org.junit.jupiter junit-jupiter 6.0.3 ''
  expect banned "COMPILE-scope JUnit (the #213 shape: a test-jar's JUnit reaching the main artifact)"

  write_pom org.junit.jupiter junit-jupiter 6.0.3 '<scope>test</scope>'
  expect allowed "TEST-scope JUnit"

  write_pom org.junit.jupiter junit-jupiter 6.0.3 '<scope>provided</scope>'
  expect banned "PROVIDED-scope JUnit (provided can still land on a runtime classpath)"

  write_pom org.junit.platform junit-platform-commons 6.0.3 ''
  expect banned "COMPILE-scope junit-platform (the ban covers the platform, not just jupiter)"

  # And the OTHER rule must not have started banning JUnit — the two are independent.
  RULE_EXEC=ban-native-deps
  write_pom org.junit.jupiter junit-jupiter 6.0.3 ''
  expect allowed "COMPILE-scope JUnit under ban-native-deps (the two rules stay independent)"
  RULE_EXEC=ban-test-frameworks-outside-test-scope

  # The exemption (ADR-0037) is exercised, not grepped. An earlier version of this block asserted the
  # property's TEXT in pom.xml, which stays green if someone moves <skip> up to the plugin-level
  # <configuration> -- at which point one flag disables BOTH rules. That is the "correctly SCOPED"
  # failure this script's header says it exists to catch, so it has to be a probe.
  RULE_EXEC=ban-test-frameworks-outside-test-scope
  EXTRA_ARGS=-Dban-test-frameworks.skip=true
  write_pom org.junit.jupiter junit-jupiter 6.0.3 ''
  expect allowed "COMPILE-scope JUnit WITH the ADR-0037 exemption on"

  # ...and the exemption must not reach the other rule.
  RULE_EXEC=ban-native-deps
  write_pom net.java.dev.jna jna 5.13.0 ''
  expect banned "JNA with ban-test-frameworks.skip=true (the skip is per-EXECUTION, not global)"
  EXTRA_ARGS=

  if grep -qE '<ban-test-frameworks.skip>false</ban-test-frameworks.skip>' "$ROOT/pom.xml"; then
    pass "the default is still false, so the exemption stays opt-in per module"
  else
    fail "the DEFAULT of ban-test-frameworks.skip is not false -- the ban is exempt everywhere"
  fi
fi

# --- 2c. The in-reactor proof of the ADR-0037 hand-off is still in place --------------------------
# webui-datasource-filesystem declares NO junit-jupiter on purpose: it is the only module in the
# reactor whose TCK subclass proves the kit hands JUnit across. Re-adding a declaration there is an
# entirely reasonable-looking tidy-up ("declare what you use"), every gate stays green, and the proof
# is gone. A comment in that pom says so; this is what enforces it.
if grep -qE '<artifactId>junit-jupiter</artifactId>' "$ROOT/server/webui-datasource-filesystem/pom.xml"; then
  fail "webui-datasource-filesystem declares JUnit again -- the in-reactor proof of the hand-off is gone"
else
  pass "webui-datasource-filesystem still takes JUnit only through webui-datasource-tck (the hand-off proof)"
fi

# --- 3. The skip property still exists as the documented escape hatch ------------------------------
if grep -qF '<ban-native-deps.skip>' "$ROOT/pom.xml"; then
  pass "ban-native-deps.skip is still the per-module escape hatch"
else
  fail "ban-native-deps.skip is gone — ADR-0024 documents it for webui-datasource-system"
fi

if [ "$FAILURES" -eq 0 ]; then
  note "enforcer selftest: all checks passed"
  exit 0
fi
note "enforcer selftest: $FAILURES check(s) failed"
exit 1
