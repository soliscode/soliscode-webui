#!/usr/bin/env bash
# Produces release 0.1.N of the framework (ADR-0043): every Maven artifact and every @soliscode/* npm
# package at one version, proven as a consumer would see it BEFORE anything is published, then
# published, tagged on the gated commit, and recorded in RELEASES.md.
#
#   tools/release/release.sh --caller-visible <file> [--push]   a new release from main's HEAD
#   tools/release/release.sh --resume 0.1.N [--push]             finish one that published part-way
#   tools/release/release.sh --abandon 0.1.N                     drop one that published NOTHING
#
#   --caller-visible <file>  Markdown for "Caller-visible changes": what a consumer sees differently.
#                            Write "None." when nothing is.
#   --push                   push the Release commit, then the tag.
#
# TWO PHASES, split at the first byte written to a registry (D7):
#   before it, any failure ABANDONS automatically: staging and state are deleted, ~/.m2 is purged,
#     and 0.1.N may be reused — nothing left this machine, so no consumer can have seen it;
#   from it on, the release is RESUME-ONLY, from the kept staging and the recorded commit, whatever
#     main's HEAD is by then. It never rebuilds, so one version cannot mix bytes from two builds.
# `publishing` is written to the state file and fsynced BEFORE the first registry write, so a crash
# between the two errs toward resume-only, never toward reuse.
set -euo pipefail

# ---- armed FIRST (D7): the purge exists before the state it guards does ------------------------------
VERSION=""
DIR=""
M2="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"
purge_m2() { [[ -n "$VERSION" ]] && rm -rf "$M2"/com/soliscode/webui/*/"$VERSION" || true; }
published() { [[ -n "$DIR" && -f "$DIR/state" ]] && grep -qx 'step=publishing' "$DIR/state"; }
on_exit() {
  local code=$?
  purge_m2
  if [[ $code -ne 0 && -n "$DIR" && -d "$DIR" ]]; then
    if published; then
      echo "release: $VERSION is published part-way; finish it with: $0 --resume $VERSION" >&2
    else
      abandon_dir
      echo "release: nothing was published; $VERSION was abandoned and may be reused" >&2
    fi
  fi
}
trap on_exit EXIT

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"
# shellcheck source=registries.env
source tools/release/registries.env
lib=(python3 -I "$root/tools/release/release_lib.py")
RHOME="${WEBUI_RELEASE_HOME:-$HOME/.soliscode}/release"
die() { echo "release: $*" >&2; exit 1; }
say() { echo "release: $*"; }

abandon_dir() {
  [[ -d "$DIR/src" ]] && git -C "$root" worktree remove --force "$DIR/src" 2>/dev/null || true
  git -C "$root" worktree prune
  rm -rf "$DIR"
}
record() { echo "step=$1" >> "$DIR/state"; python3 -I -c "import os,sys; f=open(sys.argv[1]); os.fsync(f.fileno())" "$DIR/state"; }
done_step() { grep -qx "step=$1" "$DIR/state"; }
state_get() { sed -n "s/^$1=//p" "$DIR/state" | head -1; }

npm_names() { for p in client/packages/*/package.json; do python3 -I -c 'import json,sys;print(json.load(open(sys.argv[1]))["name"])' "$p"; done; }
npm_has() { [[ -n "$(npm view "$1@$VERSION" version --registry "$WEBUI_NPM_REGISTRY" 2>/dev/null)" ]]; }
maven_has_any() { [[ "$WEBUI_MAVEN_REPO" == file://* ]] && ls -d "${WEBUI_MAVEN_REPO#file://}"/com/soliscode/webui/*/"$VERSION" >/dev/null 2>&1; }

# ---- arguments ---------------------------------------------------------------------------------------
caller_visible="" push=false mode=new
while [[ $# -gt 0 ]]; do
  case "$1" in
    --caller-visible) caller_visible="$2"; shift 2 ;;
    --resume) mode=resume; VERSION="$2"; shift 2 ;;
    --abandon) mode=abandon; VERSION="$2"; shift 2 ;;
    --push) push=true; shift ;;
    *) echo "release: unknown argument $1" >&2; exit 2 ;;
  esac
done

[[ "$WEBUI_MAVEN_REPO" == file://* ]] \
  || die "WEBUI_MAVEN_REPO=$WEBUI_MAVEN_REPO: only the local file:// repository is built (the GitLab path is ADR-0043 D10)"

if [[ $mode == abandon ]]; then
  DIR="$RHOME/$VERSION"
  [[ -d "$DIR" ]] || die "no release $VERSION in progress"
  published && { DIR=""; die "$VERSION has published bytes; it can only be resumed (--resume $VERSION)"; }
  abandon_dir; purge_m2; DIR=""
  say "$VERSION abandoned; nothing had been published"; exit 0
fi

# ---- preconditions (D8) ------------------------------------------------------------------------------
preflight_registries() {
  bash tools/release/registry.sh status >/dev/null || die "the npm registry is down: tools/release/registry.sh start"
  bash tools/release/registry.sh selftest >/dev/null || die "registry selftest failed: releases would not be immutable"
}

if [[ $mode == new ]]; then
  [[ -n "$caller_visible" && -f "$caller_visible" ]] \
    || die "--caller-visible <file> is required (write \"None.\" in it if nothing is)"
  [[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || die "on $(git rev-parse --abbrev-ref HEAD); a release is made from main"
  "${lib[@]}" clean >/dev/null || { "${lib[@]}" clean; die "the working copy is not clean (above)"; }
  "${lib[@]}" revision-check >/dev/null
  bash tools/release/gates.sh --status >/dev/null || { bash tools/release/gates.sh --status; die "gates missing for this tree (above): tools/release/gates.sh"; }
  # An unpublished leftover (a crash before publishing) is abandoned; a published one blocks.
  for st in "$RHOME"/*/state; do
    [[ -f "$st" ]] || continue
    v="$(basename "$(dirname "$st")")"
    if grep -qx 'step=publishing' "$st" && ! grep -qx 'step=done' "$st"; then
      die "release $v is published but incomplete; finish it first: $0 --resume $v"
    elif ! grep -qx 'step=publishing' "$st"; then
      say "abandoning $v, left unpublished by an earlier run"
      (DIR="$(dirname "$st")"; VERSION="$v"; abandon_dir; purge_m2)
    fi
  done
  last="$(git tag -l 'v0.1.*' | sed 's/^v0\.1\.//' | { grep -E '^[0-9]+$' || true; } | sort -n | tail -1)"
  VERSION="0.1.$(( ${last:-0} + 1 ))"
  PREVIOUS="${last:+v0.1.$last}"
  DIR="$RHOME/$VERSION"
  git rev-parse -q --verify "refs/tags/v$VERSION" >/dev/null && die "tag v$VERSION already exists"
  maven_has_any && die "$VERSION already exists in $WEBUI_MAVEN_REPO"
  preflight_registries
  for n in $(npm_names); do npm_has "$n" && die "$n@$VERSION already exists in $WEBUI_NPM_REGISTRY"; done
  purge_m2
  mkdir -p "$DIR"
  cp "$caller_visible" "$DIR/caller-visible.md"
  { echo "version=$VERSION"; echo "commit=$(git rev-parse HEAD)"; echo "tree=$(git rev-parse 'HEAD^{tree}')";
    echo "previous=$PREVIOUS"; echo "step=started"; } > "$DIR/state"
else
  DIR="$RHOME/$VERSION"
  [[ -f "$DIR/state" ]] || die "no release $VERSION in progress"
  published || { DIR=""; die "$VERSION published nothing; there is nothing to resume (it is abandoned on the next run)"; }
  done_step done && { DIR=""; say "$VERSION is already complete"; exit 0; }
  PREVIOUS="$(state_get previous)"
  preflight_registries
fi
C="$(state_get commit)"
TREE="$(state_get tree)"
say "$VERSION from ${C:0:10} (tree ${TREE:0:10})${PREVIOUS:+, after $PREVIOUS}"

# ---- D3: build once, from C, in a fresh worktree -----------------------------------------------------
if ! done_step built; then
  git worktree add -q --detach "$DIR/src" "$C"
  (
    cd "$DIR/src"
    pnpm install --frozen-lockfile --silent
    for p in client/packages/*/package.json; do
      python3 -I -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d["version"]=sys.argv[2]; open(p,"w").write(json.dumps(d,indent=2)+"\n")' "$p" "$VERSION"
    done
    pnpm build > "$DIR/build-client.log" 2>&1 || { tail -30 "$DIR/build-client.log"; exit 1; }
    mkdir -p "$DIR/npm"
    for p in client/packages/*/; do (cd "$p" && pnpm pack --pack-destination "$DIR/npm" >/dev/null); done
    mvn -B -Drevision="$VERSION" -P consumer-artifacts -DskipTests -Djacoco.skip=true deploy \
      -DaltDeploymentRepository="webui-release-staging-$VERSION::file://$DIR/maven" > "$DIR/build-maven.log" 2>&1 \
      || { grep -E '^\[ERROR\]' "$DIR/build-maven.log" | head -20; exit 1; }
  ) || die "the release build failed (logs in $DIR)"
  record built
fi
STAGING_URL="file://$DIR/maven"

# ---- D7: prove it from staging, as each consumer will see it -----------------------------------------
if ! done_step checked; then
  purge_m2
  "${lib[@]}" npm-check-staging "$DIR/npm" "$VERSION"

  mc="$DIR/check-maven"; rm -rf "$mc"
  "${lib[@]}" consumer-pom "$VERSION" "$STAGING_URL" "$mc"
  mvn -B -q -f "$mc/pom.xml" dependency:list -DoutputFile="$mc/deps.txt" > "$mc/list.log" 2>&1 \
    || { tail -30 "$mc/list.log"; die "the staged release does not resolve as a consumer's dependency graph"; }
  "${lib[@]}" check-deps "$mc/deps.txt" "$VERSION"
  for a in "webui-plugin-kafka:$VERSION:jar:plugin" "webui-monolith-app:$VERSION:jar"; do
    mvn -B -q -f "$mc/pom.xml" dependency:copy -Dartifact="com.soliscode.webui:$a" -DoutputDirectory="$mc/files" \
      >> "$mc/copy.log" 2>&1 || { tail -20 "$mc/copy.log"; die "could not fetch com.soliscode.webui:$a from staging"; }
  done
  "${lib[@]}" check-files "$mc/files" "$VERSION"

  purge_m2
  bash tools/plugin-template/verify.sh --released "$VERSION" --repo "$STAGING_URL" \
    || die "the plugin template does not build against the staged $VERSION"

  purge_m2
  nc="$DIR/check-npm"; rm -rf "$nc"
  "${lib[@]}" npm-consumer "$DIR/npm" "$VERSION" "$nc"
  (cd "$nc" && pnpm install --silent > "$nc/install.log" 2>&1) \
    || { tail -20 "$nc/install.log"; die "the staged npm packages do not install as a consumer's dependencies"; }
  "${lib[@]}" npm-check-installed "$nc" "$VERSION"
  # Errors are judged by WHERE they are (release_lib.py tsc-check), so tsc's own exit status is not.
  (cd "$nc" && ./node_modules/.bin/tsc -p tsconfig.json --pretty false > "$nc/tsc.txt" 2>&1) || true
  grep -q "error TS" "$nc/tsc.txt" || [[ ! -s "$nc/tsc.txt" ]] \
    || { cat "$nc/tsc.txt"; die "tsc failed without reporting a type error"; }
  "${lib[@]}" tsc-check "$nc/tsc.txt"
  record checked
fi

# ---- publish: the boundary. `publishing` is durable BEFORE the first registry write ------------------
if ! done_step published; then
  done_step publishing || record publishing
  if ! done_step maven; then
    "${lib[@]}" maven-publish "$DIR/maven" "$WEBUI_MAVEN_REPO" "$VERSION"
    record maven
  fi
  npmrc="$DIR/npmrc"
  printf '//%s:_authToken=local-anonymous\n' "${WEBUI_NPM_REGISTRY#http://}" > "$npmrc"
  for tgz in $("${lib[@]}" npm-order "$DIR/npm"); do
    done_step "npm:$tgz" && continue
    npm publish "$DIR/npm/$tgz" --registry "$WEBUI_NPM_REGISTRY" --userconfig "$npmrc" >/dev/null
    record "npm:$tgz"
  done
  for n in $("${lib[@]}" npm-names "$DIR/npm"); do
    npm_has "$n" || die "$n@$VERSION does not resolve from $WEBUI_NPM_REGISTRY after publishing"
  done
  record published
fi

# ---- D8: tag C, then record --------------------------------------------------------------------------
notes="$DIR/notes.md"
if ! done_step recorded; then
  ev="$(git rev-parse --git-common-dir)/release-evidence/$TREE"
  {
    echo
    echo "## $VERSION — $(date -u +%Y-%m-%d)"
    echo
    echo "Commit \`${C:0:10}\`, tagged \`v$VERSION\`."
    echo
    echo "- Maven: \`com.soliscode.webui:<module>:$VERSION\` (BOM \`webui-bom:$VERSION\`); the UI server is"
    echo "  \`webui-monolith-app:$VERSION\`, a plugin bundle is \`<plugin>:$VERSION:jar:plugin\`."
    echo "- npm: \`@soliscode/<package>@$VERSION\` (all nine, lockstep)."
    echo "- Shell source: \`git worktree add --detach <dir> v$VERSION\` (docs/consuming/README.md)."
    echo
    echo "### Caller-visible changes"
    echo
    cat "$DIR/caller-visible.md"
    echo
    echo "### Issues"
    echo
    if [[ -n "$PREVIOUS" ]]; then "${lib[@]}" issues "$PREVIOUS" "$C"; else echo "- The first release: the issues before it are in the git log."; fi
    echo
    echo "### Gates (each passed on tree \`${TREE:0:10}\`)"
    echo
    for f in "$ev"/*; do [[ -f "$f" ]] && echo "- $(sed -n 's/^gate=//p' "$f"): $(sed -n 's/^summary=//p' "$f")"; done
  } > "$notes"
fi
if ! done_step tagged; then
  if git rev-parse -q --verify "refs/tags/v$VERSION" >/dev/null; then
    [[ "$(git rev-parse "v$VERSION^{commit}")" == "$C" ]] || die "tag v$VERSION exists and is not on $C"
  else
    git tag -a "v$VERSION" -F "$notes" "$C"
  fi
  record tagged
fi
if ! done_step recorded; then
  [[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || die "recording $VERSION needs main checked out"
  git diff --quiet && git diff --cached --quiet || die "recording $VERSION needs a clean working copy"
  if [[ ! -f RELEASES.md ]]; then
    printf '# Releases\n\nEach release is `0.1.N` for every Maven artifact and every `@soliscode/*` package, tagged `v0.1.N` on\nthe commit its gates passed on. How to depend on one: [docs/consuming/README.md](docs/consuming/README.md).\nHow one is made: [tools/release/README.md](tools/release/README.md) and ADR-0043.\n' > RELEASES.md
  fi
  python3 -I - "$notes" <<'PY'
import sys
notes = open(sys.argv[1]).read()
text = open("RELEASES.md").read()
head, sep, rest = text.partition("\n## ")
open("RELEASES.md", "w").write(head.rstrip("\n") + "\n" + notes + ("\n## " + rest if sep else ""))
PY
  git add RELEASES.md
  git commit -q -m "Release $VERSION"
  record recorded
fi

if $push; then
  if ! done_step pushed-commit; then
    git fetch -q origin main
    git rebase -q origin/main
    git push -q origin HEAD:main
    record pushed-commit
  fi
  if ! done_step pushed-tag; then git push -q origin "v$VERSION"; record pushed-tag; fi
fi

git worktree remove --force "$DIR/src" 2>/dev/null || true
rm -rf "$DIR/maven" "$DIR/npm" "$DIR/check-maven" "$DIR/check-npm"
record done
say "$VERSION released: $WEBUI_MAVEN_REPO, $WEBUI_NPM_REGISTRY, tag v$VERSION$($push && echo ' (pushed)' || echo ' (not pushed: --push)')"
