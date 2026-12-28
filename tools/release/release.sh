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
#   before it, a failure ABANDONS what this run created: staging and state are deleted, ~/.m2 is purged,
#     and 0.1.N may be reused — nothing left this machine, so no consumer can have seen it;
#   from it on, the release is RESUME-ONLY, from the kept staging and the recorded commit, whatever
#     main's HEAD is by then. It never rebuilds, and every publish step is idempotent: what is already
#     in a registry is accepted only if it is byte-identical to staging, so an interrupt anywhere —
#     including between a registry write and the record of it — can be resumed.
# `publishing` is written to the state file and fsynced BEFORE the first registry write, so a crash
# between the two errs toward resume-only, never toward reuse. (macOS fsync is not F_FULLFSYNC, and the
# directory is not synced; a `publishing` line lost to power failure leaves the registries' own
# existence checks to refuse reuse — loudly, stranding N rather than reusing it.)
#
# One run at a time: an exclusive lock in the release home, released on exit.
set -euo pipefail

# ---- armed FIRST (D7): the purge and the lock release exist before the state they guard ------------
VERSION=""
DIR=""
CREATED=0
LOCK=""
TAKEOVER=""   # set only while THIS run holds $RHOME/.lock.takeover (#255)
STALE=""      # the stale lock this run moved aside, until it is removed
M2="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}"
# Guarded HERE as well as at parse time: this runs from the EXIT trap, so it must never see a string
# that failed validation (`--resume ../../x` would otherwise reach outside ~/.m2).
# Only webui's own V: the parent POM (ADR-0051 D6) is NOT purged. Its ~/.m2 copy, from Maven Central, is the file
# the build used and staging is deployed from; no check resolves it into ~/.m2 (the consumer check uses
# its own empty local repository), and the parent is a release of its own, not this one's to remove.
purge_m2() { [[ "$VERSION" =~ ^0\.1\.[1-9][0-9]*$ ]] && rm -rf "$M2"/com/soliscode/webui/*/"$VERSION" || true; }
published() { [[ -n "$DIR" && -f "$DIR/state" ]] && grep -qx 'step=publishing' "$DIR/state"; }
on_exit() {
  local code=$?
  # BEFORE the LOCK early return (#255): a crash inside the takeover has no LOCK yet, and a stranded
  # .lock.takeover would make the next genuinely stale lock read as "another run is taking over".
  # Both are set only for paths this run created, so this never removes another run's.
  [[ -n "$STALE" ]] && rm -rf "$STALE" || true
  [[ -n "$TAKEOVER" ]] && rmdir "$TAKEOVER" 2>/dev/null || true
  # A run that never took the lock touches nothing: another run may be live, using ~/.m2 and $DIR.
  [[ -n "$LOCK" ]] || return 0
  purge_m2
  if [[ $code -ne 0 && -n "$DIR" && -d "$DIR" ]]; then
    if published; then
      echo "release: $VERSION is published part-way; finish it with: $0 --resume $VERSION" >&2
    elif [[ $CREATED -eq 1 ]]; then
      abandon_dir
      echo "release: nothing was published; $VERSION was abandoned and may be reused (logs kept in $RHOME/failed-$VERSION-*)" >&2
    fi
  fi
  [[ -n "$LOCK" ]] && rm -rf "$LOCK" || true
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
valid_version() { [[ "$1" =~ ^0\.1\.[1-9][0-9]*$ ]] || die "not a release version: '$1' (expected 0.1.N)"; }

abandon_dir() {
  [[ -n "$DIR" && "$DIR" == "$RHOME"/0.1.* ]] || die "refusing to remove $DIR"
  # Keep the evidence of WHY: the logs (and state) outlive the abandon; staging does not.
  local keep="$RHOME/failed-$(basename "$DIR")-$(date -u +%Y%m%dT%H%M%SZ)"
  mkdir -p "$keep" && cp "$DIR"/*.log "$DIR/state" "$keep/" 2>/dev/null || true
  [[ -d "$DIR/check-maven" ]] && cp "$DIR"/check-maven/*.log "$keep/" 2>/dev/null || true
  [[ -d "$DIR/check-npm" ]] && cp "$DIR"/check-npm/*.log "$DIR"/check-npm/tsc.txt "$keep/" 2>/dev/null || true
  [[ -d "$DIR/src" ]] && git -C "$root" worktree remove --force "$DIR/src" 2>/dev/null || true
  git -C "$root" worktree prune || true
  rm -rf "$DIR"
}
record() { echo "step=$1" >> "$DIR/state"; python3 -I -c "import os,sys; f=open(sys.argv[1]); os.fsync(f.fileno())" "$DIR/state"; }
done_step() { grep -qx "step=$1" "$DIR/state"; }
state_get() { sed -n "s/^$1=//p" "$DIR/state" | head -1; }

npm_names() { for p in client/packages/*/package.json client/packs/*/package.json; do python3 -I -c 'import json,sys;print(json.load(open(sys.argv[1]))["name"])' "$p"; done; }
npm_has() { [[ -n "$(npm view "$1@$VERSION" version --registry "$WEBUI_NPM_REGISTRY" 2>/dev/null)" ]]; }
maven_has_any() { ls -d "${WEBUI_MAVEN_REPO#file://}"/com/soliscode/webui/*/"$VERSION" >/dev/null 2>&1; }

# ---- arguments ---------------------------------------------------------------------------------------
caller_visible="" push=false mode=new arg_version=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --caller-visible) caller_visible="$2"; shift 2 ;;
    --resume) mode=resume; arg_version="$2"; shift 2 ;;
    --abandon) mode=abandon; arg_version="$2"; shift 2 ;;
    --push) push=true; shift ;;
    *) echo "release: unknown argument $1" >&2; exit 2 ;;
  esac
done
# VERSION is assigned only once valid: everything that deletes is keyed on it.
if [[ $mode != new ]]; then valid_version "$arg_version"; VERSION="$arg_version"; fi

[[ "$WEBUI_MAVEN_REPO" == file://* ]] \
  || die "WEBUI_MAVEN_REPO=$WEBUI_MAVEN_REPO: only the local file:// repository is built (a public registry is ADR-0056 D8, #284)"

# ---- one run at a time -------------------------------------------------------------------------------
# mkdir is atomic. The pid is written into a temp file and renamed in, so a reader sees no pid only in
# the instant between mkdir and rename — which is treated as HELD, never as stale.
mkdir -p "$RHOME"
# LOCK is armed the moment the mkdir succeeds (#255): armed after the pid was renamed in, a signal in
# between left a pid-less .lock that every later run reads as held, until removed by hand.
take_lock() {
  mkdir "$RHOME/.lock" 2>/dev/null || return 1
  LOCK="$RHOME/.lock"
  echo $$ > "$RHOME/.lock/pid.$$"
  mv "$RHOME/.lock/pid.$$" "$RHOME/.lock/pid"
}
# A holder is live only if its pid runs THIS script; a pid reused by an unrelated process is stale.
# Stale needs EVIDENCE (#255). `ps` is asked FIRST: it describes another user's process too, where
# `kill -0` answers EPERM. Only when `ps` cannot answer (a stripped PATH, a sandbox, or the pid is gone)
# does `kill -0` decide, and then a pid that exists is LIVE — taking over a live lock is the unsafe
# direction.
holder_live() {
  [[ -n "$1" ]] || return 1
  local cmd
  if cmd="$(ps -p "$1" -o command= 2>/dev/null)"; then [[ "$cmd" == *release.sh* ]]; return; fi
  kill -0 "$1" 2>/dev/null
}
# Clear the variable BEFORE the rmdir: a crash between the two then strands our own directory (named
# in the next run's message), rather than letting on_exit remove one another run has since created.
end_takeover() { local t="$TAKEOVER"; TAKEOVER=""; rmdir "$t"; }
if ! take_lock; then
  holder="$(cat "$RHOME/.lock/pid" 2>/dev/null || true)"
  [[ -n "$holder" ]] || die "$RHOME/.lock is held (no pid yet, or a run is starting); if no release is running, remove it by hand"
  holder_live "$holder" && die "another release run (pid $holder) holds $RHOME/.lock"
  # Stale. The TAKEOVER itself is serialised: checking the pid and renaming the lock away are two steps,
  # and without this a run that took over in between would have its LIVE lock renamed away by us.
  mkdir "$RHOME/.lock.takeover" 2>/dev/null \
    || die "another run is taking over $RHOME/.lock (if none is, remove $RHOME/.lock.takeover by hand)"
  TAKEOVER="$RHOME/.lock.takeover"                                 # from here on_exit releases it
  holder="$(cat "$RHOME/.lock/pid" 2>/dev/null || true)"           # re-read under the takeover
  if [[ -z "$holder" ]] || holder_live "$holder"; then end_takeover; die "$RHOME/.lock is held"; fi
  mv "$RHOME/.lock" "$RHOME/.lock.stale.$$" 2>/dev/null || { end_takeover; die "could not move the stale $RHOME/.lock"; }
  # Belt and braces: what we moved must be the lock we judged stale. Reachable only if holder_live
  # misjudged a live run (which could then exit, and a new run take .lock, before our mv). Put a live
  # lock back only where nothing has replaced it: `mv` onto an existing .lock would NEST it inside.
  if [[ "$(cat "$RHOME/.lock.stale.$$/pid" 2>/dev/null)" != "$holder" ]]; then
    [[ -e "$RHOME/.lock" ]] || mv "$RHOME/.lock.stale.$$" "$RHOME/.lock" 2>/dev/null || true
    end_takeover
    [[ -e "$RHOME/.lock.stale.$$" ]] && die "the lock changed hands during takeover; a live run's lock was left at $RHOME/.lock.stale.$$"
    die "the lock changed hands during takeover"
  fi
  STALE="$RHOME/.lock.stale.$$"
  rm -rf "$STALE"
  STALE=""
  take_lock || { end_takeover; die "lost the race to take $RHOME/.lock"; }
  end_takeover
fi

if [[ $mode == abandon ]]; then
  DIR="$RHOME/$VERSION"
  [[ -d "$DIR" ]] || { DIR=""; die "no release $VERSION in progress"; }
  published && { DIR=""; die "$VERSION has published bytes; it can only be resumed (--resume $VERSION)"; }
  abandon_dir; purge_m2; DIR=""
  say "$VERSION abandoned; nothing had been published"; exit 0
fi

# ---- preconditions (D8) ------------------------------------------------------------------------------
preflight_registries() {
  bash tools/release/registry.sh status >/dev/null \
    || die "the npm registry is down, or runs a stale config: tools/release/registry.sh stop && tools/release/registry.sh start"
  bash tools/release/registry.sh selftest >/dev/null || die "registry selftest failed: releases would not be immutable"
}

if [[ $mode == new ]]; then
  [[ -n "$caller_visible" && -f "$caller_visible" ]] \
    || die "--caller-visible <file> is required (write \"None.\" in it if nothing is)"
  [[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || die "on $(git rev-parse --abbrev-ref HEAD); a release is made from main"
  "${lib[@]}" clean >/dev/null || { "${lib[@]}" clean || true; die "the working copy is not clean (above)"; }
  "${lib[@]}" revision-check >/dev/null
  git fetch -q origin main
  git merge-base --is-ancestor HEAD origin/main \
    || die "HEAD is not on origin/main: a release is made only from a commit that has been pushed to origin/main"
  bash tools/release/gates.sh --status >/dev/null || { bash tools/release/gates.sh --status || true; die "gates missing for this tree (above): tools/release/gates.sh"; }
  # An unpublished leftover (a crash before publishing; the lock says no run is live) is abandoned;
  # a published one blocks.
  for st in "$RHOME"/0.1.*/state; do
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
  git rev-parse -q --verify "refs/tags/v$VERSION" >/dev/null && die "tag v$VERSION already exists"
  # One release per commit (#251). The client version reads the release tag on HEAD for a consumer
  # building from it, and a commit carrying two cannot say which it is. NEW mode only: on --resume, C
  # legitimately carries this release's own tag once the `tagged` step has run.
  already="$(git tag --points-at HEAD --list 'v0.1.*')"
  [[ -z "$already" ]] || die "HEAD is already released as $(echo $already); make a new commit to release again"
  maven_has_any && die "$VERSION already exists in $WEBUI_MAVEN_REPO"
  preflight_registries
  for n in $(npm_names); do npm_has "$n" && die "$n@$VERSION already exists in $WEBUI_NPM_REGISTRY"; done
  purge_m2
  DIR="$RHOME/$VERSION"
  mkdir "$DIR" || die "$DIR already exists"
  CREATED=1
  cp "$caller_visible" "$DIR/caller-visible.md"
  { echo "version=$VERSION"; echo "commit=$(git rev-parse HEAD)"; echo "tree=$(git rev-parse 'HEAD^{tree}')";
    echo "previous=$PREVIOUS"; echo "step=started"; } > "$DIR/state"
else
  DIR="$RHOME/$VERSION"
  [[ -f "$DIR/state" ]] || { DIR=""; die "no release $VERSION in progress"; }
  published || { DIR=""; die "$VERSION published nothing; there is nothing to resume (it is abandoned on the next run)"; }
  done_step done && { DIR=""; say "$VERSION is already complete"; exit 0; }
  # Staging is needed until the release is recorded; after that only tagging/pushing/cleanup remain.
  if ! done_step recorded; then
    [[ -d "$DIR/src" && -d "$DIR/maven" && -d "$DIR/npm" ]] || die "the kept staging for $VERSION is incomplete; it cannot be resumed without rebuilding"
  fi
  PREVIOUS="$(state_get previous)"
  preflight_registries
fi
C="$(state_get commit)"
TREE="$(state_get tree)"
say "$VERSION from ${C:0:10} (tree ${TREE:0:10})${PREVIOUS:+, after $PREVIOUS}"

# ---- D3: build once, from C, in a fresh worktree -----------------------------------------------------
# `set -e` does not apply inside a subshell on the left of `||`, so every step fails explicitly.
if ! done_step built; then
  git worktree add -q --detach "$DIR/src" "$C"
  (
    cd "$DIR/src" || exit 1
    pnpm install --frozen-lockfile --silent || exit 1
    for p in client/packages/*/package.json client/packs/*/package.json; do
      python3 -I -c 'import json,sys; p=sys.argv[1]; d=json.load(open(p)); d["version"]=sys.argv[2]; open(p,"w").write(json.dumps(d,indent=2)+"\n")' "$p" "$VERSION" || exit 1
    done
    pnpm build > "$DIR/build-client.log" 2>&1 || { tail -30 "$DIR/build-client.log"; exit 1; }
    mkdir -p "$DIR/npm" || exit 1
    for p in client/packages/*/ client/packs/*/; do (cd "$p" && pnpm pack --pack-destination "$DIR/npm" >/dev/null) || exit 1; done
    mvn -B -Drevision="$VERSION" -P consumer-artifacts -DskipTests -Djacoco.skip=true deploy \
      -DaltDeploymentRepository="webui-release-staging-$VERSION::file://$DIR/maven" > "$DIR/build-maven.log" 2>&1 \
      || { grep -E '^\[ERROR\]' "$DIR/build-maven.log" | head -20; exit 1; }
    # ADR-0051 D6: every released POM reaches the parent the root names (flatten keeps it), so staging
    # carries that parent's POM, deployed as it is from ~/.m2. Its coordinates come from C's root
    # <parent>; parent-pom refuses when it is not installed. Deployed from a COPY: maven-deploy-plugin
    # refuses a -Dfile that is the artifact's own path in the local repository. Same bytes, so
    # check-parent's staging-vs-installed comparison still holds.
    parent_pom="$(python3 -I tools/release/release_lib.py parent-pom "$M2")" || exit 1
    cp "$parent_pom" "$DIR/parent.pom" || exit 1
    mvn -B -q deploy:deploy-file -Dfile="$DIR/parent.pom" -DpomFile="$DIR/parent.pom" -Dpackaging=pom -DgeneratePom=false \
      -DrepositoryId="webui-release-staging-$VERSION" -Durl="file://$DIR/maven" >> "$DIR/build-maven.log" 2>&1 \
      || { grep -E '^\[ERROR\]' "$DIR/build-maven.log" | head -20; exit 1; }
    # Each panel pack's install directory, as a zip (ADR-0046 D3): from THIS build's dist/, deployed beside
    # the modules. Not a reactor module, so `mvn verify` never needs the client build. deploy-file does
    # not interpolate a pom, so pack-pom renders it first and refuses anything left unrendered.
    mkdir -p "$DIR/packs" || exit 1
    for d in client/packs/*/; do
      id="$(basename "$d")"
      python3 -I tools/release/release_lib.py pack-zip "$d" "$DIR/packs/webui-pack-$id-$VERSION.zip" || exit 1
      python3 -I tools/release/release_lib.py pack-pom "$id" "$VERSION" "$DIR/packs/webui-pack-$id-$VERSION.pom" || exit 1
      mvn -B -q deploy:deploy-file -Dfile="$DIR/packs/webui-pack-$id-$VERSION.zip" \
        -DpomFile="$DIR/packs/webui-pack-$id-$VERSION.pom" -Dpackaging=zip -DgeneratePom=false \
        -DrepositoryId="webui-release-staging-$VERSION" -Durl="file://$DIR/maven" >> "$DIR/build-maven.log" 2>&1 \
        || { grep -E '^\[ERROR\]' "$DIR/build-maven.log" | head -20; exit 1; }
      staged_pom="$DIR/maven/com/soliscode/webui/webui-pack-$id/$VERSION/webui-pack-$id-$VERSION.pom"
      [[ -f "$staged_pom" ]] && ! grep -q '\${' "$staged_pom" \
        || { echo "release: the staged $staged_pom is missing or uninterpolated" >&2; exit 1; }
    done
  ) || die "the release build failed"
  record built
fi
STAGING_URL="file://$DIR/maven"
# Every check below runs C's OWN tooling, not the working copy's, which may be on another branch by now.
src_lib=(python3 -I "$DIR/src/tools/release/release_lib.py")

# ---- D7: prove it from staging, as each consumer will see it -----------------------------------------
# An EMPTY local repository of its own ($out/m2), so nothing comes from ~/.m2, whose copy of the parent
# would hide one missing from $url (ADR-0051 D6). The empty repository alone does not prove the parent is in
# $url: Maven Central has it too (ADR-0056 D1) and serves it when $url does not. The two checks below do. And an EMPTY user settings file ($out/settings.xml), so no
# settings repository or mirror applies: an active profile naming the release repository (the
# Installation recipe in docs/user-guide) is asked BEFORE the consumer pom's, and what it served would record its id.
# Then resolved-from proves every webui V artifact AND the parent came through the consumer pom's id, and
# check-parent that $url's parent POM is byte-identical to REFERENCE's (~/.m2 before publishing; staging
# after, so a parent re-installed since cannot fail a resume).
maven_consumer_check() {
  local url="$1" out="$2" reference="$3" parent
  rm -rf "$out"
  parent="$("${src_lib[@]}" parent-gav)"
  "${src_lib[@]}" consumer-pom "$VERSION" "$url" "$out"
  echo '<settings/>' > "$out/settings.xml"
  mvn -B -q -s "$out/settings.xml" -f "$out/pom.xml" -Dmaven.repo.local="$out/m2" dependency:list \
    -DoutputFile="$out/deps.txt" > "$out/list.log" 2>&1 \
    || { tail -30 "$out/list.log"; die "$VERSION does not resolve from $url as a consumer's dependency graph"; }
  "${src_lib[@]}" check-deps "$out/deps.txt" "$VERSION"
  "${src_lib[@]}" resolved-from "$out/m2" "$VERSION" "webui-release-staging-$VERSION" "$url" "$parent" \
    || die "the consumer check resolved a webui $VERSION artifact or $parent from somewhere other than $url (above)"
  "${src_lib[@]}" check-parent "$url" "$reference"
}

if ! done_step checked; then
  purge_m2
  "${src_lib[@]}" npm-check-staging "$DIR/npm" "$VERSION" "$DIR/src"

  mc="$DIR/check-maven"
  maven_consumer_check "$STAGING_URL" "$mc" "$M2"
  for a in "webui-plugin-kafka:$VERSION:jar:plugin" "webui-monolith-app:$VERSION:jar"; do
    mvn -B -q -s "$mc/settings.xml" -f "$mc/pom.xml" -Dmaven.repo.local="$mc/m2" dependency:copy \
      -Dartifact="com.soliscode.webui:$a" \
      -DoutputDirectory="$mc/files" \
      >> "$mc/copy.log" 2>&1 || { tail -20 "$mc/copy.log"; die "could not fetch com.soliscode.webui:$a from staging"; }
  done
  "${src_lib[@]}" check-files "$mc/files" "$VERSION"
  # The panel packs install by the documented recipe and the staged UI server serves them (ADR-0046 D9).
  # Purged FIRST: pack-install-check refuses a ~/.m2 holding V and asserts every V artifact came through
  # its own id (#292). The consumer check above resolves into its own local repository now, so this is
  # belt and braces. The jar it runs was already copied to $mc/files. pack-install-check and the plugin
  # template's verify.sh --released resolve the parent POM from ~/.m2 or Maven Central, so they do not prove
  # the release carries it; the consumer check does (ADR-0051 D6).
  purge_m2
  bash "$DIR/src/tools/release/pack-install-check.sh" "$VERSION" "$STAGING_URL" \
    "$mc/files/webui-monolith-app-$VERSION.jar" || die "the staged panel packs do not install and serve"

  purge_m2
  bash "$DIR/src/tools/plugin-template/verify.sh" --released "$VERSION" --repo "$STAGING_URL" \
    || die "the plugin template does not build against the staged $VERSION"
  # The panel pack template, against the STAGED npm tarballs, with C's own template and script (#276).
  bash "$DIR/src/tools/pack-template/verify.sh" --tarballs "$DIR/npm" \
    || die "the panel pack template does not build and pass its kit against the staged $VERSION"

  purge_m2
  nc="$DIR/check-npm"; rm -rf "$nc"
  "${src_lib[@]}" npm-consumer "$DIR/npm" "$VERSION" "$nc"
  (cd "$nc" && pnpm install --silent > "$nc/install.log" 2>&1) \
    || { tail -20 "$nc/install.log"; die "the staged npm packages do not install as a consumer's dependencies"; }
  "${src_lib[@]}" npm-check-installed "$nc" "$VERSION"
  # Errors are judged by WHERE they are (tsc-check). But a tsc that failed WITHOUT reporting a type
  # error (a crash, OOM, a bad install) must not read as "typechecks".
  tsc_code=0
  (cd "$nc" && ./node_modules/.bin/tsc -p tsconfig.json --pretty false > "$nc/tsc.txt" 2>&1) || tsc_code=$?
  if [[ $tsc_code -ne 0 ]] && ! grep -q "error TS" "$nc/tsc.txt"; then
    tail -20 "$nc/tsc.txt"; die "tsc exited $tsc_code without reporting a type error; the typecheck did not run"
  fi
  "${src_lib[@]}" tsc-check "$nc/tsc.txt"
  # ADR-0051 D6: the parent version may already be in the repository (an earlier release on it). If that
  # differs from staging, maven-publish would refuse it AFTER `publishing` is recorded, stranding a release
  # that wrote nothing. Refused here instead, while the release can still be abandoned.
  "${src_lib[@]}" parent-publishable "$DIR/maven" "$WEBUI_MAVEN_REPO"
  record checked
fi

# ---- publish: the boundary. `publishing` is durable BEFORE the first registry write ------------------
if ! done_step published; then
  done_step publishing || record publishing
  if ! done_step maven; then
    "${src_lib[@]}" maven-publish "$DIR/maven" "$WEBUI_MAVEN_REPO" "$VERSION"   # idempotent for this release
    record maven
  fi
  npmrc="$DIR/npmrc"
  printf '//%s:_authToken=local-anonymous\n' "${WEBUI_NPM_REGISTRY#http://}" > "$npmrc"
  order="$("${src_lib[@]}" npm-order "$DIR/npm")"       # an assignment, so a failure here stops the run
  staged=$(ls "$DIR/npm"/*.tgz | wc -l | tr -d ' ')
  [[ $(wc -l <<<"$order" | tr -d ' ') -eq $staged ]] || die "npm-order listed $(wc -l <<<"$order") of $staged tarballs"
  while read -r tgz; do
    done_step "npm:$tgz" && continue
    name="$(tar -xzOf "$DIR/npm/$tgz" package/package.json | python3 -I -c 'import json,sys; print(json.load(sys.stdin)["name"])')"
    if npm_has "$name"; then
      # Published before an interrupt, but not recorded: accept it only if it is this tarball.
      have="$(npm view "$name@$VERSION" dist.shasum --registry "$WEBUI_NPM_REGISTRY")"
      want="$(shasum "$DIR/npm/$tgz" | cut -d' ' -f1)"
      [[ "$have" == "$want" ]] || die "$name@$VERSION is already in the registry with different content ($have, staged $want)"
    else
      npm publish "$DIR/npm/$tgz" --registry "$WEBUI_NPM_REGISTRY" --userconfig "$npmrc" >/dev/null
    fi
    record "npm:$tgz"
  done <<<"$order"
  names="$("${src_lib[@]}" npm-names "$DIR/npm")"
  while read -r n; do
    npm_has "$n" || die "$n@$VERSION does not resolve from $WEBUI_NPM_REGISTRY after publishing"
  done <<<"$names"
  # D7: and Maven, as a consumer resolves it from the REPOSITORY now, not from staging.
  purge_m2
  maven_consumer_check "$WEBUI_MAVEN_REPO" "$DIR/check-published" "$DIR/maven"
  purge_m2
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
    echo "- npm: \`@soliscode/<package>@$VERSION\` ($(wc -l <<<"$("${src_lib[@]}" npm-names "$DIR/npm")" | tr -d ' ') packages, lockstep)."
    echo "- Shell source: \`git worktree add --detach <dir> v$VERSION\` (docs/user-guide/getting-started/installation.md)."
    echo
    echo "### Caller-visible changes"
    echo
    cat "$DIR/caller-visible.md"
    echo
    echo "### Issues"
    echo
    if [[ -n "$PREVIOUS" ]]; then "${src_lib[@]}" issues "$PREVIOUS" "$C"; else echo "- The first release: the issues before it are in the git log."; fi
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
  "${lib[@]}" clean >/dev/null || { "${lib[@]}" clean || true; die "recording $VERSION needs a clean working copy"; }
  if [[ "$(git log -1 --format=%s)" == "Release $VERSION" ]]; then
    say "the Release $VERSION commit already exists (an interrupted earlier run); not adding it twice"
  else
    git fetch -q origin main
    # A change pushed to main during the gates leaves main BEHIND origin: fast-forward (clean tree, tag already on C).
    if [[ "$(git rev-parse HEAD)" != "$(git rev-parse origin/main)" ]] && git merge-base --is-ancestor HEAD origin/main; then
      git merge -q --ff-only origin/main
    fi
    [[ "$(git rev-parse HEAD)" == "$(git rev-parse origin/main)" ]] \
      || die "main has commits origin/main does not; push them to origin/main first, so the Release commit is the only one pushed"
    if [[ ! -f RELEASES.md ]]; then
      printf '# Releases\n\nEach release is `0.1.N` for every Maven artifact and every `@soliscode/*` package, tagged `v0.1.N` on\nthe commit its gates passed on. How to depend on one: [Installation](docs/user-guide/getting-started/installation.md).\nHow one is made: [tools/release/README.md](tools/release/README.md) and ADR-0043.\n' > RELEASES.md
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
  fi
  record recorded
fi

if $push; then
  if ! done_step pushed-commit; then
    # Checked here too: on a resume after `recorded`, the recording block (which checks it) is skipped,
    # and the rebase below would rewrite whatever branch is checked out.
    [[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || die "pushing $VERSION needs main checked out"
    git fetch -q origin main
    git rebase -q origin/main
    ahead="$(git rev-list origin/main..HEAD)"
    [[ "$(wc -l <<<"$ahead" | tr -d ' ')" -eq 1 && "$(git log -1 --format=%s)" == "Release $VERSION" ]] \
      || die "main has commits other than 'Release $VERSION' ahead of origin; push them to origin/main first, not with this push"
    git push -q origin HEAD:main
    record pushed-commit
  fi
  if ! done_step pushed-tag; then git push -q origin "v$VERSION"; record pushed-tag; fi
fi

# A crash in here resumes: after `recorded`, nothing reads staging (see the resume preconditions).
git worktree remove --force "$DIR/src" 2>/dev/null || true
rm -rf "$DIR/maven" "$DIR/npm" "$DIR/check-maven" "$DIR/check-npm" "$DIR/check-published" "$DIR/parent.pom"
record done
say "$VERSION released: $WEBUI_MAVEN_REPO, $WEBUI_NPM_REGISTRY, tag v$VERSION$($push && echo ' (pushed)' || echo ' (not pushed: --push)')"
