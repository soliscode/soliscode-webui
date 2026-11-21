#!/usr/bin/env bash
# Builds the soliscode-parent release that the root POM's <parent> names, and installs it, with its
# soliscode-build-tools jar of the same version and, from 0.1.9, its soliscode-architecture jar (the rules
# jar every module with main code takes at test scope, #354), into the local Maven repository (#332).
#
# SolisCode's releases are local until webui's 1.0.0: nothing is deployed to a remote repository
# (soliscode-parent's RELEASES.md). So a CI job, whose maven.repo.local starts empty, builds the release
# itself, from the commit the parent's RELEASES.md records for that version: the commit release.sh
# built it from. The version is read from pom.xml, so there is no second pin to keep in step.
#
# Usage: tools/ci/install-soliscode-parent.sh   (no arguments)
#   SOLISCODE_PARENT_REPO  the repository to clone (default: gitlab.com/soliscode/soliscode-parent,
#                          over HTTPS with CI_JOB_TOKEN when it is set)
#   MAVEN_OPTS             as for mvn; a -Dmaven.repo.local=<dir> there is where the release is installed

set -euo pipefail

die() { echo "install-soliscode-parent.sh: $*" >&2; exit 1; }
[[ $# -eq 0 ]] || die "takes no arguments"

root=$(cd "$(dirname "$0")/../.." && pwd)

# The version in the root POM's <parent> block (the first <version> inside it).
version=$(sed -n '/<parent>/,/<\/parent>/{s:.*<version>\(.*\)</version>.*:\1:p;}' "$root/pom.xml" | head -1)
[[ "$version" =~ ^0\.1\.[0-9]+$ ]] \
    || die "the root POM's parent version is '$version', not a 0.1.N release; this script installs releases only"

# Where mvn installs: MAVEN_OPTS's -Dmaven.repo.local, else Maven's default.
repo_local=$(sed -n 's/.*-Dmaven\.repo\.local=\([^ ]*\).*/\1/p' <<< "${MAVEN_OPTS:-}")
repo_local=${repo_local:-$HOME/.m2/repository}
# Absolute, since the build runs in the clone, and passed to mvn explicitly: a relative path would install into
# the clone, which is deleted on exit.
[[ "$repo_local" == /* ]] || repo_local="$PWD/$repo_local"
pom="$repo_local/com/soliscode/soliscode-parent/$version/soliscode-parent-$version.pom"
jar="$repo_local/com/soliscode/soliscode-build-tools/$version/soliscode-build-tools-$version.jar"
# What webui's build resolves of the release. 0.1.9 added the architecture gate's rules jar, a module of its own;
# a release before it has no such module, so it is required from 0.1.9 on and only then. From 0.1.11 a release
# also has the performance gate's API jar and plugin, which a module resolves only through the parent's
# performance profile, active where it has a .performance file. webui has none, so neither is built (#371); a
# module that adds one adds them here.
modules=".,soliscode-build-tools"
artifacts=("$pom" "$jar")
if (( ${version##*.} >= 9 )); then
    modules="$modules,soliscode-architecture"
    artifacts+=("$repo_local/com/soliscode/soliscode-architecture/$version/soliscode-architecture-$version.jar")
fi
installed() {
    local a
    for a in "${artifacts[@]}"; do [[ -s "$a" ]] || return 1; done
}
if installed; then
    echo "install-soliscode-parent.sh: soliscode-parent $version is installed in $repo_local already"
    exit 0
fi

if [[ -n "${SOLISCODE_PARENT_REPO:-}" ]]; then
    url=$SOLISCODE_PARENT_REPO
elif [[ -n "${CI_JOB_TOKEN:-}" ]]; then
    url="https://gitlab-ci-token:${CI_JOB_TOKEN}@gitlab.com/soliscode/soliscode-parent.git"
else
    url="git@gitlab.com:soliscode/soliscode-parent.git"
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
git clone --quiet --branch main "$url" "$work/parent" || die "could not clone soliscode-parent"
cd "$work/parent"

# The release's entry: "## 0.1.N — <date>", then "Commit `<hash>`. ..." (release.sh writes both).
short=$(awk -v v="$version" '
    $0 ~ "^## " { inside = ($2 == v) }
    inside && match($0, /^Commit `[0-9a-f]+`/) { print substr($0, 9, RLENGTH - 9); exit }
' RELEASES.md)
[[ -n "$short" ]] || die "soliscode-parent's RELEASES.md has no entry with a commit for $version"
commit=$(git rev-parse --verify --quiet "$short^{commit}") \
    || die "RELEASES.md gives $version's commit as $short, which names no single commit in soliscode-parent's history"
# release.sh builds at HEAD, then commits "Release 0.1.N" on top: the recorded commit is that commit's parent.
# That commit changes RELEASES.md and, from 0.1.8, pins the Claude Code plugin's two manifests, which are not
# build inputs. Checked here, so a hand-edited entry cannot build other gates under the version.
# awk reads to the end: an early exit would SIGPIPE git log, and pipefail would end the script without a message.
release=$(git log --format='%H %P %s' origin/main \
    | awk -v v="$version" '!found && $3 == "Release" && $4 == v && NF == 4 { print $1; found = 1 }')
[[ -n "$release" ]] || die "soliscode-parent's main has no 'Release $version' commit"
[[ "$(git rev-parse "$release^")" == "$commit" ]] \
    || die "RELEASES.md gives $version's commit as $short, but the parent of 'Release $version' is $(git rev-parse --short "$release^")"
changed=$(git diff --no-renames --name-only "$commit" "$release")
grep -qFx 'RELEASES.md' <<< "$changed" \
    || die "the 'Release $version' commit does not change RELEASES.md"
extra=$(grep -vFx -e 'RELEASES.md' -e '.claude-plugin/marketplace.json' -e 'claude-plugin/.claude-plugin/plugin.json' \
    <<< "$changed" || true)
[[ -z "$extra" ]] \
    || die "the 'Release $version' commit changes more than RELEASES.md and the plugin manifests: ${extra//$'\n'/, }"

git checkout --quiet --detach "$commit"
echo "install-soliscode-parent.sh: building soliscode-parent $version from $short into $repo_local"
# Those artifacts only (the parent POM, build-tools and, from 0.1.9, architecture): the child projects
# in soliscode-parent-it are its own tests, and release.sh ran them, green, for this commit.
for m in ${modules//,/ }; do
    [[ "$m" == . || -d "$m" ]] || die "soliscode-parent $version has no module $m at $short"
done
mvn -B --no-transfer-progress -Dmaven.repo.local="$repo_local" -Drevision="$version" -DskipTests \
    -pl "$modules" install
installed || die "the build did not install ${artifacts[*]}"
# As release.sh: the installed POM holds the gate guard's versions as literals.
if grep -qE '\\Q\\E\\Q\$\{[A-Za-z]' "$pom"; then
    die "the installed POM still holds a gate guard marker; the literal step did not run"
fi
echo "install-soliscode-parent.sh: installed soliscode-parent $version (modules $modules)"
