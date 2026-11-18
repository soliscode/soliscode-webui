#!/usr/bin/env bash
# Builds and tests `tools/pack-template` as an OUT-OF-REPO panel pack (ADR-0045 D11, §S6; #276), and
# asserts the build exercised the kit rather than skipping it.
#
# Why this exists: nothing else builds the template — it is in no pnpm workspace on purpose, because an
# author's pack is in none either. So a change to the PUBLISHED `@soliscode/panel-sdk` (its contract,
# its build preset, its kit) can break the one consumer shaped like a third party's pack while every
# workspace gate stays green. The Maven plugin template had that hole for three MRs running (#238).
#
# Where the @soliscode packages come from, and the false greens each mode closes:
#
#   default            the WORKING TREE: builds panel-sdk and its workspace dependencies, `pnpm pack`s
#                      each (as release.sh stages them), and installs from those tarballs through
#                      `overrides`. Freshness by construction, then CHECKED: the installed kit must be
#                      byte-identical to the tarball just packed, and must not be a link into the repo.
#   --tarballs DIR     a release's STAGED tarballs (release.sh runs this in its D7 checks).
#   --released V --registry URL
#                      a PUBLISHED release, with no overrides: what an author gets.
#
# The project is copied to a scratch directory OUTSIDE the repo: inside it, pnpm would find the repo's
# pnpm-workspace.yaml above it, and vitest would treat the SDK as workspace source. Out here the kit is
# under node_modules, so vitest EXTERNALIZES it — the case the SDK's own tests (which inline it) cannot
# see. verify/ (copied in by this script only, never part of what an author copies) holds a deliberately
# broken pack per failure class the kit claims to catch.
#
# What it asserts, each because the obvious green could lie:
#   - typecheck: the published types of every entry the template uses;
#   - the tests ran: EXACT names, all passed (a vitest run that collected nothing is green too);
#   - the kit ran: EXACT cases and steps for example.list (a kit loop that ran nothing is green too);
#   - the kit is live in an installed copy: every selftest case, and the kit run WITHOUT panelPackTest()
#     failing rather than passing;
#   - the build went through the preset: one bundle reading __SC_SHARED_MODULES__ with no React of its
#     own, pack.json, and a pack-index.json naming that bundle at pack.json's version;
#   - the template's shared-module ranges are the shell's (react, react-dom, antd), so it builds against
#     what it will run on.
#
# Run: tools/pack-template/verify.sh            After: any change to panel-sdk's MAIN sources (#238 rule).
set -uo pipefail

TARBALLS=""
RELEASED=""
REGISTRY=""
usage() { printf 'usage: %s [--tarballs <dir> | --released <version> --registry <url>]\n' "$0" >&2; exit 2; }
while [ $# -gt 0 ]; do
    case "$1" in --tarballs|--released|--registry) [ $# -ge 2 ] || usage ;; esac
    case "$1" in
        --tarballs) TARBALLS="$2"; shift 2 ;;
        --released) RELEASED="$2"; shift 2 ;;
        --registry) REGISTRY="$2"; shift 2 ;;
        *) usage ;;
    esac
done
if [ -n "$RELEASED" ] && { [ -z "$REGISTRY" ] || [ -n "$TARBALLS" ]; }; then
    printf '%s: --released needs --registry, and not --tarballs\n' "$0" >&2; exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEMPLATE="$ROOT/tools/pack-template"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/sc-pack-template.XXXXXX")"
# The scratch copy holds a whole node_modules: removed however the script ends (finish copies the logs
# out first; an interrupt or an abort under set -u still cleans up).
trap 'rm -rf "$WORK"' EXIT
PACK="$WORK/pack"
LOGS="$ROOT/target/pack-template"
FAILURES=0

note() { printf '%s\n' "$*"; }
fail() { printf '  FAIL  %s\n' "$*"; FAILURES=$((FAILURES + 1)); }
pass() { printf '  ok    %s\n' "$*"; }
die() { printf '  FAIL  %s\n' "$*"; finish 1; }
finish() {
    # Keep the evidence of WHY in the repo's target/; the scratch copy goes either way.
    mkdir -p "$LOGS" && cp "$WORK"/*.log "$WORK"/*.json "$LOGS"/ 2>/dev/null
    rm -rf "$WORK"
    note ""
    if [ "$1" -eq 0 ] && [ "$FAILURES" -eq 0 ]; then note "pack-template gate: OK"; exit 0; fi
    note "pack-template gate: FAILED (${FAILURES} failure(s); logs in $LOGS)"; exit 1
}
rm -rf "$LOGS"

# ---- 1. the @soliscode packages ----------------------------------------------------------------------
if [ -n "$RELEASED" ]; then
    note "== 1. released mode: @soliscode/*@$RELEASED from $REGISTRY"
elif [ -n "$TARBALLS" ]; then
    note "== 1. staged tarballs from $TARBALLS"
    ls "$TARBALLS"/*.tgz > /dev/null 2>&1 || die "no tarballs in $TARBALLS"
else
    note "== 1. packing panel-sdk, app-schema and their workspace dependencies from the working tree"
    TARBALLS="$WORK/tarballs"
    mkdir -p "$TARBALLS"
    DIRS="$(python3 -I - "$ROOT" <<'PY'
import json, os, sys
root = sys.argv[1]
dirs = {}
for base in ("client/packages", "client/packs"):
    for d in sorted(os.listdir(os.path.join(root, base))):
        p = os.path.join(root, base, d, "package.json")
        if os.path.isfile(p):
            dirs[json.load(open(p))["name"]] = os.path.join(base, d)
seen, todo = set(), ["@soliscode/panel-sdk", "@soliscode/app-schema"]
while todo:
    n = todo.pop()
    if n in seen:
        continue
    seen.add(n)
    m = json.load(open(os.path.join(root, dirs[n], "package.json")))
    todo += [d for d in (m.get("dependencies") or {}) if d.startswith("@soliscode/")]
print("\n".join(dirs[n] for n in sorted(seen)))
PY
)" || die "could not compute panel-sdk's workspace dependencies"
    FILTERS=()
    while read -r d; do FILTERS+=(--filter "./$d"); done <<<"$DIRS"
    (cd "$ROOT" && pnpm turbo run build "${FILTERS[@]}" > "$WORK/build.log" 2>&1) \
        || { tail -30 "$WORK/build.log"; die "building the packages failed"; }
    while read -r d; do
        (cd "$ROOT/$d" && pnpm pack --pack-destination "$TARBALLS" >> "$WORK/pack.log" 2>&1) \
            || die "pnpm pack failed in $d"
    done <<<"$DIRS"
    pass "packed $(wc -l <<<"$DIRS" | tr -d ' ') packages: $(tr '\n' ' ' <<<"$DIRS")"
fi

# ---- 2. the scratch project ---------------------------------------------------------------------------
note "== 2. the template, copied out of the repo to $PACK"
mkdir -p "$PACK"
(cd "$TEMPLATE" && tar --exclude node_modules --exclude dist --exclude verify --exclude verify.sh \
    --exclude README.md -cf - .) | (cd "$PACK" && tar -xf -) || die "copying the template failed"
cp "$TEMPLATE/verify/kit-selftest.test.tsx" "$PACK/src/"
mkdir -p "$PACK/verify" && cp "$TEMPLATE/verify/no-guard.config.mjs" "$TEMPLATE/verify/no-guard.test.ts" "$PACK/verify/"
python3 -I - "$PACK" "$ROOT" "$TARBALLS" "$RELEASED" "$REGISTRY" <<'PY' || die "could not write the scratch project's config"
import json, os, subprocess, sys
pack, root, tarballs, released, registry = sys.argv[1:]
lines = ["# Written by verify.sh: this scratch copy is its own workspace root.",
         "minimumReleaseAgeExclude:", "  - '@soliscode/*'"]
if tarballs:
    lines.append("overrides:")
    for tgz in sorted(f for f in os.listdir(tarballs) if f.endswith(".tgz")):
        path = os.path.join(os.path.abspath(tarballs), tgz)
        name = json.loads(subprocess.run(["tar", "-xzOf", path, "package/package.json"],
                                         check=True, capture_output=True).stdout)["name"]
        lines.append(f"  {json.dumps(name)}: {json.dumps('file:' + path)}")
open(os.path.join(pack, "pnpm-workspace.yaml"), "w").write("\n".join(lines) + "\n")
if released:
    p = os.path.join(pack, "package.json")
    m = json.load(open(p))
    # Every @soliscode package the template names, at the release (app-schema first ships with the
    # SDK's first release, so an older release lacks both and the install fails, naming them).
    for name in [n for n in m["devDependencies"] if n.startswith("@soliscode/")]:
        m["devDependencies"][name] = released
    open(p, "w").write(json.dumps(m, indent=2) + "\n")
    open(os.path.join(pack, ".npmrc"), "w").write(f"@soliscode:registry={registry}\n")
PY

# The template builds against what it will run on: its shared-module ranges are the shell's.
python3 -I - "$PACK/package.json" "$ROOT/client/packages/app-shell/package.json" <<'PY' && pass "react, react-dom, antd ranges equal the shell's" || fail "the template's shared-module ranges differ from the shell's (client/packages/app-shell devDependencies)"
import json, sys
t = json.load(open(sys.argv[1]))["devDependencies"]
s = json.load(open(sys.argv[2]))["devDependencies"]
bad = [f"{n}: template {t.get(n)}, shell {s.get(n)}" for n in ("react", "react-dom", "antd") if t.get(n) != s.get(n)]
for b in bad:
    print("    " + b)
sys.exit(1 if bad else 0)
PY

# ---- 3. install -----------------------------------------------------------------------------------------
note "== 3. installing (no lockfile: a fresh author's resolution)"
(cd "$PACK" && pnpm install --prefer-offline > "$WORK/install.log" 2>&1) \
    || { tail -30 "$WORK/install.log"; die "pnpm install failed"; }
SDK="$PACK/node_modules/@soliscode/panel-sdk"
REAL="$(cd "$SDK" 2>/dev/null && pwd -P)"
case "$REAL" in
    "$(cd "$PACK" && pwd -P)"/node_modules/*) pass "the SDK is installed under node_modules ($REAL)" ;;
    *) fail "the SDK resolves to $REAL, not an install under the scratch node_modules" ;;
esac
if [ -n "$TARBALLS" ]; then
    SDK_TGZ="$(for f in "$TARBALLS"/*.tgz; do tar -xzOf "$f" package/package.json | grep -q '"name": "@soliscode/panel-sdk"' && echo "$f"; done | head -1)"
    if [ -n "$SDK_TGZ" ] && tar -xzOf "$SDK_TGZ" package/dist/testing.js | cmp -s - "$SDK/dist/testing.js"; then
        pass "the installed kit is the packed one ($(basename "$SDK_TGZ"))"
    else
        fail "the installed kit differs from the tarball ${SDK_TGZ:-<none found>}: a stale or cached install"
    fi
fi

# ---- 4. typecheck, tests, the kit ------------------------------------------------------------------------
note "== 4. typecheck and tests"
(cd "$PACK" && ./node_modules/.bin/tsc --noEmit > "$WORK/tsc.log" 2>&1) && pass "tsc --noEmit" \
    || { fail "tsc --noEmit"; head -20 "$WORK/tsc.log" | sed 's/^/    /'; }
# The EXIT CODE as well as the report: an error thrown outside any test (a timer callback, say) makes
# vitest exit 1 while its JSON report still says every test passed (measured, vitest 4.1).
vitest_run() {
    local name="$1"; shift
    if (cd "$PACK" && ./node_modules/.bin/vitest run "$@" --reporter=json --outputFile="$WORK/$name.json" \
            > "$WORK/$name.log" 2>&1); then
        pass "vitest $* exited 0"
    else
        fail "vitest $* exited non-zero (an unhandled error outside any test?)"
        grep -iE "unhandled|error" "$WORK/$name.log" | head -8 | sed 's/^/    /'
    fi
}
vitest_run vitest src
vitest_run vitest-no-guard --config verify/no-guard.config.mjs verify
python3 -I - "$WORK" <<'PY' || FAILURES=$((FAILURES + $?))
import json, os, sys
work = sys.argv[1]
bad = 0
meta = {}
def check(report, expected):
    global bad
    try:
        results = json.load(open(os.path.join(work, report)))["testResults"]
    except (OSError, ValueError) as e:
        print(f"  FAIL  {report}: no vitest report ({e})"); bad += 1; return
    got = {a["fullName"]: a["status"] for r in results for a in r["assertionResults"]}
    meta.update({a["fullName"]: a.get("meta") or {} for r in results for a in r["assertionResults"]})
    for name in expected:
        status = got.get(name)
        if status == "passed":
            print(f"  ok    {name}")
        else:
            print(f"  FAIL  {name}: {status or 'did not run'}"); bad += 1
    for name in sorted(set(got) - set(expected)):
        print(f"  FAIL  unexpected test {name!r} ({got[name]}): add it to verify.sh deliberately"); bad += 1
SELF = "kit selftest (installed kit) "
check("vitest.json", [
    "the example pack passes the panel pack kit",
    "the example pack lists each row by its label",
    SELF + "the template passes with no failures and nothing to note; what ran is recorded",
    SELF + "not the default export", SELF + "another version", SELF + "another contract",
    SELF + "a declared type with no mount", SELF + "a misspelt mount", SELF + "a mount that throws",
    SELF + "a mount that returns nothing", SELF + "a dispose that throws",
    SELF + "a data listener that throws",
    SELF + "a component that throws while rendering (the kit and the pack share ONE React)",
    SELF + "a throw from a frame callback", SELF + "createRoot", SELF + "hydrateRoot",
    SELF + "a problem reported with valid data", SELF + "a throw on an absent value",
    SELF + "a subscription left after dispose is noted, not failed",
    SELF + "a pack.json that does not parse",
    SELF + "a theme listener that throws", SELF + "a visibility listener that throws",
    SELF + "a region-label listener that throws", SELF + "a settings watcher that throws",
    SELF + "a createRoot outside any mount (at import, say) is reported by the next check",
])
check("vitest-no-guard.json", ["without panelPackTest() the kit fails, naming it"])
# EXACT cases and steps: a kit whose loop ran nothing would pass every test above.
steps = ("mounting, rendering, updating its data, changing theme, hidden, shown again, "
         "its region label changed, its settings changed, disposing")
want = [f"example.list / {c}: {steps}" for c in
        ("every slot bound", "only the required slots bound", "every value absent")]
got = meta.get(SELF + "the template passes with no failures and nothing to note; what ran is recorded", {}).get("kitRan")
if got == want:
    print(f"  ok    the kit ran example.list x {len(want)} cases, every step")
else:
    print(f"  FAIL  the kit ran {got!r}, expected {want!r}"); bad += 1
sys.exit(min(bad, 100))
PY

# ---- 5. the build ------------------------------------------------------------------------------------------
note "== 5. building with the preset"
if (cd "$PACK" && ./node_modules/.bin/vite build > "$WORK/vite.log" 2>&1); then
    python3 -I - "$PACK" <<'PY' || FAILURES=$((FAILURES + $?))
import json, os, re, sys
pack = sys.argv[1]
dist = os.path.join(pack, "dist")
files = sorted(os.listdir(dist))
declared = json.load(open(os.path.join(pack, "pack.json")))
bundles = [f for f in files if re.fullmatch(r"example-[A-Za-z0-9_-]+\.js", f)]
others = [f for f in files if f not in bundles and f not in ("pack.json", "pack-index.json")
          and not f.endswith(".js.map")]
failed = 0
def check(cond, good, bad):
    global failed
    print(f"  ok    {good}" if cond else f"  FAIL  {bad}")
    failed += 0 if cond else 1
check(len(bundles) == 1 and not others, f"dist holds one bundle ({bundles[0] if bundles else '-'}) and the declarations",
      f"dist holds {files}")
index = json.load(open(os.path.join(dist, "pack-index.json"))) if "pack-index.json" in files else {}
check(index == {"bundle": bundles[0] if bundles else None, "version": declared["version"]},
      "pack-index.json names the bundle at pack.json's version", f"pack-index.json is {index}")
if bundles:
    code = open(os.path.join(dist, bundles[0])).read()
    check("__SC_SHARED_MODULES__" in code, "the bundle reads the shell's shared modules",
          "the bundle never reads __SC_SHARED_MODULES__: the preset did not run")
    check("react.transitional.element" not in code, "the bundle carries no React of its own",
          "the bundle contains React itself (a second copy beside the shell's)")
sys.exit(failed)
PY
else
    fail "vite build"; tail -20 "$WORK/vite.log" | sed 's/^/    /'
fi

# ---- 6. the schema CLI, as installed ------------------------------------------------------------------
note "== 6. the installed soliscode-app-schema on the built pack"
# Run with React, react-dom and antd made UNRESOLVABLE: the CLI runs in an application author's
# project, which has none of them (the template has all three, so a plain run proves nothing about that).
cat > "$WORK/no-react.mjs" <<'JS'
import { registerHooks } from 'node:module';
registerHooks({
  resolve(specifier, context, next) {
    if (/^(react|react-dom|antd)(\/|$)/.test(specifier)) {
      throw new Error(`the schema CLI loaded ${specifier}`);
    }
    return next(specifier, context);
  },
});
JS
if (cd "$PACK" && node --import "$WORK/no-react.mjs" node_modules/@soliscode/app-schema/bin/soliscode-app-schema.mjs \
        --pack dist --out "$WORK/schema.json" > "$WORK/schema.log" 2>&1); then
    python3 -I - "$WORK/schema.json" <<'PY' || FAILURES=$((FAILURES + $?))
import json, sys
schema = json.load(open(sys.argv[1]))
rules = schema["$defs"]["viewRules"].get("allOf", [])
rule = next((r for r in rules if r.get("if", {}).get("properties", {}).get("type", {}).get("const") == "example.list"), None)
bind = (rule or {}).get("then", {}).get("properties", {}).get("bind", {})
ok = rule is not None and bind.get("additionalProperties") is False and bind.get("required") == ["label"]
examples = schema["$defs"]["view"]["properties"]["type"].get("examples", [])
# Exactly the core types (the declared core types kpi and markdown included, ADR-0052) plus this pack: no pack is built
# in, finance included (ADR-0046 D8).
ok = ok and examples == ["table", "chart", "form", "record", "kpi", "markdown", "example.list"]
print("  ok    the CLI ran with no React or antd resolvable; the schema names the core types and example.list (no built-in pack), its bind closed with label required" if ok
      else f"  FAIL  the schema's example.list rule is {rule!r}; view types {examples!r}")
sys.exit(0 if ok else 1)
PY
else
    fail "soliscode-app-schema exited non-zero"; tail -5 "$WORK/schema.log" | sed 's/^/    /'
fi

finish 0
