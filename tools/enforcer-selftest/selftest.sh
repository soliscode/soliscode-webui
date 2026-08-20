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
# Run: tools/enforcer-selftest/selftest.sh
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$ROOT/target/enforcer-selftest"
FAILURES=0

note() { printf '%s\n' "$*"; }
fail() { printf '  FAIL  %s\n' "$*"; FAILURES=$((FAILURES + 1)); }
pass() { printf '  ok    %s\n' "$*"; }

mkdir -p "$WORK"
trap 'rm -rf "$WORK"' EXIT

# A scratch module inheriting the REAL root pom (relativePath stays inside the repo — see above).
write_pom() {
  local group="$1" artifact="$2" version="$3" scope_xml="$4"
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
      <version>${version}</version>${scope_xml}
    </dependency>
  </dependencies>
</project>
POMEOF
}

run_rule() { mvn -o -q enforcer:enforce@ban-native-deps -f "$WORK/pom.xml" > "$WORK/out.log" 2>&1; }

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
    write_pom "$g" "$a" "$v" "$scope_xml"
    if run_rule; then
      fail "${scope:-default}-scope $g:$a was ACCEPTED — the ban is not protecting shipped artifacts"
    else
      pass "${scope:-default}-scope $g:$a is banned"
    fi
  done
done

# --- 2. Test scope is allowed — the #129 narrowing, so the six Testcontainers modules build -------
for dep in "net.java.dev.jna:jna:5.13.0" "com.github.oshi:oshi-core:6.8.0"; do
  IFS=: read -r g a v <<< "$dep"
  write_pom "$g" "$a" "$v" '
      <scope>test</scope>'
  if run_rule; then
    pass "test-scope $g:$a is allowed"
  else
    fail "test-scope $g:$a was REJECTED — #129 has regressed and Testcontainers modules will not build"
  fi
done

# --- 3. TRANSITIVE reach, in both directions ------------------------------------------------------
# Everything above is a DIRECT dependency, and #129 was never about those — the JNA that broke six
# builds arrived three levels down. A rule with searchTransitive disabled, or an exception that
# somehow stopped applying transitively, would sail through section 1 and 2 while missing every case
# that actually occurs. So probe the real chain: testcontainers core -> zerodep -> jna.
TC_CORE="org.testcontainers:testcontainers:2.0.5"
IFS=: read -r g a v <<< "$TC_CORE"

write_pom "$g" "$a" "$v" ''
if run_rule; then
  fail "compile-scope $g:$a was ACCEPTED — transitive JNA is not being seen (searchTransitive off?)"
else
  pass "TRANSITIVE compile-scope JNA (via $a) is banned"
fi

write_pom "$g" "$a" "$v" '
      <scope>test</scope>'
if run_rule; then
  pass "TRANSITIVE test-scope JNA (via $a) is allowed — the exact #129 shape"
else
  fail "TRANSITIVE test-scope JNA (via $a) was REJECTED — this is #129 itself, unfixed"
fi

# --- 3. The skip property still exists as the documented escape hatch ------------------------------
if grep -qF '<ban-native-deps.skip>' "$ROOT/pom.xml"; then
  pass "ban-native-deps.skip is still the per-module escape hatch"
else
  fail "ban-native-deps.skip is gone — ADR-0024 documents it for webui-datasource-system"
fi

if [ "$FAILURES" -eq 0 ]; then
  note "ban-native-deps selftest: all checks passed"
  exit 0
fi
note "ban-native-deps selftest: $FAILURES check(s) failed"
exit 1
