#!/usr/bin/env bash
# Copyright 2025 Evan Bergstrom
# SPDX-License-Identifier: Apache-2.0

# Publishes a release's Javadoc to the repository's GitHub Pages site, built on this machine: the release's site is
# built in a worktree of its tag, its aggregate Javadoc is stored as the asset javadoc-<version>.zip of the tag's
# GitHub release, and the workflow .github/workflows/pages.yml, on GitHub's hosted runner, puts the newest stored
# versions together into the site (docs/design/reference/documentation.md, section 3). CI builds nothing. A child
# that publishes has a copy of this file, which soliscode:docs installs from the tag of its parent version. It needs
# gh (logged in), zip, curl and python3. --check prints what the repository's settings would let it publish, and
# changes nothing. --store-only builds and stores the version, and starts no workflow (for a repository whose default
# branch has no .github/workflows/pages.yml yet). The workflow runs on the repository's default branch, as GitHub
# gives it. Every write to GitHub goes through gh: the release, its asset and the workflow's run.
#
# Usage: scripts/publish-javadoc.sh [--check | --store-only] <version>

set -euo pipefail

# The site build's goals and switches, after -B and -Drevision: no test runs, neither a module's own, nor one whose
# POM sets skipTests itself (which -DskipTests cannot reach, but skipExec does), nor the test phase the site's
# Surefire report forks (documentation.md, section 3.2, step 4). The child project publish-javadoc-build builds with
# the same line, which scripts/tests/test-publish-javadoc.sh checks.
site_build=(-DskipTests -Dmaven.test.skip.exec=true package site)

# The limits on reading the Pages site (#38), in seconds: each read's connect and total timeout, and the wait for
# this run's deployment, retried every interval up to the limit in all. And the workflow's run: how often its list is
# read, and how many times, while the script looks for the run it started, and how long it may take in all (on the
# limit it is cancelled). Globals, not environment variables, so that the test, sourcing this file, cuts them and a
# publisher's shell cannot.
site_connect_timeout=10
site_max_time=30
site_poll_limit=120
site_poll_interval=10
run_poll_interval=5
run_lookup_tries=12
run_limit=600

# How many of the newest stored versions the site keeps when the root POM sets no soliscode.javadoc.site.versions:
# the parent's own value, which the test checks against the parent's pom.xml (#41; documentation.md, section 3.8).
site_versions_default=3

# The workflow file, under .github/workflows/ on the default branch.
workflow=pages.yml

die() { echo "publish-javadoc.sh: $*" >&2; exit 1; }
say() { echo "publish-javadoc.sh: $*"; }

# Why the repository's settings refuse publishing, or nothing. Arguments: the repository's visibility, and its Pages
# build type (GitHub's build_type, or none where Pages is not set up). A repository that is not public is refused:
# GitHub Free serves Pages only for public ones, and a library's Javadoc is never readable more widely than its
# code. Pages must be built by GitHub Actions (workflow), not from a branch (legacy). A value GitHub did not give, or
# one this check does not know, refuses: the check never passes blind.
exposure_refusal() {
    local visibility=$1 build=$2
    if [[ ! "$visibility" =~ ^(public|internal|private)$ ]]; then
        echo "GitHub gave no known visibility ('$visibility')"
    elif [[ "$visibility" != public ]]; then
        echo "the repository is $visibility: GitHub Free serves Pages only for public repositories, and the Javadoc" \
            "is never readable more widely than the code"
    elif [[ "$build" == none ]]; then
        echo "Pages is not set up for this repository: set its source to GitHub Actions (Settings > Pages)"
    elif [[ "$build" == legacy ]]; then
        echo "Pages is built from a branch: set its source to GitHub Actions (Settings > Pages)"
    elif [[ "$build" != workflow ]]; then
        echo "GitHub gave no known Pages build type ('$build')"
    fi
}

# Why the branch named $1 cannot carry the workflow's run, or nothing: GitHub gave none (a repository with no branch
# yet). Any name GitHub gives is passed on as it is, as one argument of gh.
branch_refusal() {
    [[ -n "$1" ]] || echo "GitHub gave no default branch for this repository: push one first"
}

# The JSON field of standard input's object, read with Python (no jq is assumed); a boolean as true or false.
json_field() {
    python3 -I -c '
import json, sys
v = json.load(sys.stdin).get(sys.argv[1])
print("" if v is None else json.dumps(v) if isinstance(v, bool) else v)' "$1"
}

# The stored versions, sorted, one per line, from gh's paginated list of releases (one JSON array per page, one after
# the other): each release, not a draft, whose tag is v<version> and which has an uploaded asset named exactly
# javadoc-<version>.zip.
javadoc_versions() {
    python3 -I -c '
import json, re, sys
text, decoder, at, found = sys.stdin.read(), json.JSONDecoder(), 0, set()
while True:
    while at < len(text) and text[at].isspace():
        at += 1
    if at >= len(text):
        break
    page, at = decoder.raw_decode(text, at)
    for release in page:
        match = re.fullmatch(r"v([0-9]+(\.[0-9]+)*)", release.get("tag_name") or "")
        if not match or release.get("draft"):
            continue
        name = "javadoc-%s.zip" % match.group(1)
        if any(a.get("name") == name and a.get("state", "uploaded") == "uploaded" for a in release.get("assets") or []):
            found.add(match.group(1))
for version in sorted(found, key=lambda v: [int(part) for part in v.split(".")]):
    print(version)
'
}

# K, the number of the newest stored versions the site keeps, from the root POM $1, with where it came from: "<K> pom"
# or "<K> default", or "refused <why>". It reads the root POM's own <properties> with ElementTree, without Maven, in
# any namespace or none, the value with the whitespace around it removed; an element of that name anywhere else in
# the POM (a profile's <properties>) refuses, as does a value that is not a whole number from 1 to 10000, a bound far
# above any site Pages would take, which keeps tail's offset in range (#41).
site_versions() {
    python3 -I -c '
import re, sys
import xml.etree.ElementTree as ET
name, default = "soliscode.javadoc.site.versions", sys.argv[2]
try:
    root = ET.parse(sys.argv[1]).getroot()
except (OSError, ET.ParseError) as e:
    print("refused the root POM %s cannot be read: %s" % (sys.argv[1], e))
    sys.exit(0)
local = lambda e: e.tag.rsplit("}", 1)[-1] if isinstance(e.tag, str) else ""
props = [p for p in root if local(p) == "properties"]
own = [e for p in props for e in p if local(e) == name]
others = [e for e in root.iter() if local(e) == name and not any(e is o for o in own)]
if others:
    print("refused %s is set in the root POM outside its <properties> (a profile, say), which this script does not read" % name)
elif len(own) > 1:
    print("refused %s is set twice in the root POM" % name)
elif not own:
    print(default + " default")
else:
    value = (own[0].text or "").strip()
    if re.fullmatch(r"[0-9]{1,5}", value) and 1 <= int(value) <= 10000:
        print("%d pom" % int(value))
    else:
        print("refused %s in the root POM is %r, not a whole number from 1 to 10000" % (name, value))
' "$1" "$site_versions_default"
}

# The pages-site.sh lines of a run's log on standard input, cleaned (#41): each line of gh run view --log starts with
# the job and the step, and a timestamp, and may hold ANSI escapes or end with \r, so a line counts where it holds
# "pages-site.sh: " anywhere, and is printed from there. The step's echo, "Run sh scripts/pages-site.sh", has no such
# marker.
job_lines() {
    python3 -I -c '
import re, sys
text = re.sub(r"\x1b\[[0-9;]*[A-Za-z]", "", sys.stdin.read())
for line in re.split(r"[\r\n]+", text):
    at = line.find("pages-site.sh: ")
    if at >= 0:
        print(line[at:].rstrip())'
}

# Runs the command after $1 with a limit of $1 seconds: on the limit it is killed, and the status is 124.
limited() {
    python3 -I -c '
import subprocess, sys
try:
    sys.exit(subprocess.run(sys.argv[2:], timeout=float(sys.argv[1])).returncode)
except subprocess.TimeoutExpired:
    sys.exit(124)' "$@"
}

# The EXIT trap, set once at the start, whatever ends the script (a refusal, a failure, Ctrl-C): removes a build's
# worktree and the read counter, and cancels a run of the workflow that has not finished, so that it does not
# deploy after the script has given up on it.
pending_repo=""
pending_run=""
on_exit() {
    remove_worktree
    [[ -z "$read_count_file" ]] || rm -f "$read_count_file"
    if [[ -n "$pending_run" ]]; then
        [[ "$(run_status "$pending_repo" "$pending_run")" == completed ]] || cancel_run "$pending_repo" "$pending_run"
    fi
}

# Removes a build's temporary worktree, its entry under .git/worktrees/, and the work directory.
cleanup_root=""
cleanup_work=""
remove_worktree() {
    [[ -n "$cleanup_work" ]] || return 0
    git -C "$cleanup_root" worktree remove --force "$cleanup_work/src" > /dev/null 2>&1 || true
    git -C "$cleanup_root" worktree prune || true
    rm -rf "$cleanup_work"
}

# The status of run $2 of repository $1 (queued, in_progress, completed and the rest), asked up to three times;
# "unknown" if GitHub does not answer.
run_status() {
    local tries answer
    for tries in 1 2 3; do
        if answer=$(gh run view "$2" --repo "$1" --json status --jq .status 2> /dev/null) && [[ -n "$answer" ]]; then
            echo "$answer"
            return 0
        fi
        sleep 2
    done
    echo unknown
}

# Cancels run $2 of repository $1.
cancel_run() {
    gh run cancel "$2" --repo "$1" > /dev/null 2>&1 \
        || say "could not cancel run $2; cancel it in GitHub (gh run cancel $2 --repo $1)"
}

# The status of the first run of the workflow in repository $1 that has not finished, or nothing.
busy_run() {
    local listed
    listed=$(gh run list --repo "$1" --workflow "$workflow" --json status --limit 50) \
        || die "gh could not list the runs of $workflow: is it on the default branch?"
    python3 -I -c '
import json, sys
print(next((r["status"] for r in json.load(sys.stdin) if r.get("status") != "completed"), ""))' <<< "$listed"
}

# The id of the workflow's run in repository $1 named "pages $2", the token this publish gave it: gh workflow run
# does not print the run, so the list is read until it holds that name, every run_poll_interval seconds, at most
# run_lookup_tries times. No clock is compared, and another maintainer's run, which has another token, is never
# taken for it. Returns 1 if it does not appear.
find_run() {
    local tries listed id
    for ((tries = 1; tries <= run_lookup_tries; tries++)); do
        sleep "$run_poll_interval"
        listed=$(gh run list --repo "$1" --workflow "$workflow" --event workflow_dispatch \
            --json databaseId,displayTitle --limit 50 2> /dev/null) || continue
        id=$(python3 -I -c '
import json, sys
print(next((r["databaseId"] for r in json.load(sys.stdin) if r.get("displayTitle") == "pages " + sys.argv[1]), ""))' \
            "$2" <<< "$listed" 2> /dev/null || true)
        [[ -z "$id" ]] || { echo "$id"; return 0; }
    done
    return 1
}

# Every read of the site carries a query string of its own, ?r=<tag>-<n>, so that the CDN in front of Pages, which
# caches a URL for up to ten minutes, never answers for the origin. The tag is this publish's token, then its run's
# id; n counts the reads, in a file, since most reads run in a command substitution, whose own count would be lost.
read_tag=""
read_count_file=""
fresh() {
    local n
    if [[ -n "$read_count_file" ]]; then
        n=$(($(cat "$read_count_file" 2> /dev/null || echo 0) + 1))
        echo "$n" > "$read_count_file"
    else
        n=$RANDOM$RANDOM
    fi
    echo "$1?r=${read_tag:-0}-$n"
}

# curl on the Pages site, without credentials and without following a redirect, with a connect timeout and a total
# one of $1 seconds, so that a server that accepts the connection and stalls fails the read rather than hanging the
# script (#38). -q, first, keeps the publisher's .curlrc out of it: a --retry there would start each try with its
# own --max-time and overrun the limits. No read uses -f: an HTTP status is an answer, not a failure. $2 is the URL,
# which gets its query string here; the arguments before it are curl's.
site_curl() {
    local max=$1
    shift
    local url=${*: -1}
    curl -q -s --connect-timeout "$site_connect_timeout" --max-time "$max" "${@:1:$#-1}" "$(fresh "$url")"
}

# Why a read of $1 failed with curl's exit status $2, on standard error.
read_failure() {
    if [[ "$2" == 28 ]]; then
        echo "publish-javadoc.sh: $1 did not answer: it timed out (connect ${site_connect_timeout}s, total" \
            "${site_max_time}s)" >&2
    else
        echo "publish-javadoc.sh: $1 could not be read (curl exit $2)" >&2
    fi
}

# The HTTP status of a page. A read that times out or fails says why on standard error and returns 1; the caller ends
# the script (|| exit 1), so that it gives that one message.
http_code() {
    local code status=0
    code=$(site_curl "$site_max_time" -o /dev/null -w '%{http_code}' "$1") || status=$?
    (( status == 0 )) || { read_failure "$1" "$status"; return 1; }
    echo "$code"
}

# The body of a page, as http_code reads it.
site_text() {
    local body status=0
    body=$(site_curl "$site_max_time" "$1") || status=$?
    (( status == 0 )) || { read_failure "$1" "$status"; return 1; }
    printf '%s\n' "$body"
}

# The run id of the deployment the site at $1 serves now, from its deployment.txt, or nothing: no site yet ($1
# empty) or a 404 (a first deployment). Any other answer (a 5xx, a redirect, a 200 that holds no id) or a failed read
# says why on standard error and returns 1, since step 8's probe check would otherwise be skipped without a word.
previous_deployment() {
    [[ -n "$1" ]] || return 0
    local answer status=0 code body
    answer=$(site_curl "$site_max_time" -w '\n%{http_code}' "$1/deployment.txt") || status=$?
    (( status == 0 )) || { read_failure "$1/deployment.txt" "$status"; return 1; }
    code=${answer##*$'\n'}
    # The job writes the id with a newline after it, which the command substitution drops.
    body=$(printf '%s' "${answer%$'\n'*}")
    if [[ "$code" == 200 && "$body" =~ ^[0-9]+$ ]]; then
        echo "$body"
    elif [[ "$code" == 404 ]]; then
        return 0
    else
        echo "publish-javadoc.sh: $1/deployment.txt answered $code, which names no previous deployment" >&2
        return 1
    fi
}

# Waits until the site at $1 serves the deployment of run $2, since Pages may serve the previous one for a while:
# read every site_poll_interval seconds up to site_poll_limit in all, a deadline, so that the wait ends within it
# whatever the server does. Each read's total timeout is cut to the time left, and with none left it fails without
# reading (curl takes --max-time 0 as no limit). A read that times out or fails counts as a try.
await_deployment() {
    local deadline=$((SECONDS + site_poll_limit)) left got status last=""
    while true; do
        left=$((deadline - SECONDS))
        (( left > 0 )) || die "$1/deployment.txt does not hold run $2's deployment after $site_poll_limit" \
            "seconds (the last read ${last:-was not made})"
        (( left < site_max_time )) || left=$site_max_time
        status=0
        got=$(site_curl "$left" "$1/deployment.txt") || status=$?
        if (( status == 28 )); then
            last="timed out"
        elif (( status != 0 )); then
            last="failed, curl exit $status"
        elif [[ "$got" == "$2" ]]; then
            return 0
        else
            last="held '${got:0:40}'"
        fi
        left=$((deadline - SECONDS))
        (( left < site_poll_interval )) || left=$site_poll_interval
        (( left <= 0 )) || sleep "$left"
    done
}

# That the page $2 under the site $1 is a stub that sends the reader to $3, relative to it: it answers 200, and its
# script, its refresh and its link all name the target (pages-site.sh, write_stub).
stub_check() {
    local answer status=0 code body
    answer=$(site_curl "$site_max_time" -w '\n%{http_code}' "$1/$2") || status=$?
    (( status == 0 )) || { read_failure "$1/$2" "$status"; exit 1; }
    code=${answer##*$'\n'}
    body=${answer%$'\n'*}
    [[ "$code" == 200 ]] || die "$1/$2 answered $code, not 200"
    [[ "$body" == *"location.replace(\"$3\" + location.hash)"* && "$body" == *"content=\"0; url=$3\""* \
        && "$body" == *"href=\"$3\""* ]] || die "$1/$2 does not send the reader to $3"
}

# That latest/ at $1 points at the newest version, $2: latest/VERSION holds it, latest/ and latest/index.html are
# the stub of its index page, and a deep link, latest/allclasses-index.html, the stub of its page, each answering 200
# without script; and the targets answer 200 too.
latest_check() {
    local url=$1 newest=$2 latest code
    latest=$(site_text "$url/latest/VERSION") || exit 1
    [[ "$latest" == "$newest" ]] || die "$url/latest/VERSION holds '${latest:0:40}', not $newest"
    stub_check "$url" latest/ "../$newest/index.html"
    stub_check "$url" latest/index.html "../$newest/index.html"
    stub_check "$url" latest/allclasses-index.html "../$newest/allclasses-index.html"
    code=$(http_code "$url/$newest/allclasses-index.html") || exit 1
    [[ "$code" == 200 ]] || die "$url/$newest/allclasses-index.html answered $code, not 200"
}

main() {
    trap on_exit EXIT
    local check=false store_only=false version=""
    case "${1:-}" in
        --check) check=true; shift ;;
        --store-only) store_only=true; shift ;;
    esac
    [[ $# -eq 1 ]] || die "Usage: scripts/publish-javadoc.sh [--check | --store-only] <version>"
    version=$1
    [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "'$version' is not a release version, such as 0.1.13"

    local root
    root=$(git rev-parse --show-toplevel)
    cd "$root"
    git rev-parse -q --verify "refs/tags/v$version" > /dev/null || die "there is no tag v$version"

    # The repository, from the remote: git@github.com:<owner>/<name>.git or https://github.com/<owner>/<name>.git.
    local remote repo repository
    remote=$(git remote get-url origin)
    repo=$(sed -E -e 's#^(git@|ssh://git@|https://)github\.com[:/]##' -e 's#\.git$##' <<< "$remote")
    [[ "$repo" != "$remote" && "$repo" =~ ^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$ ]] \
        || die "origin ($remote) is not a github.com repository"
    repository=$(gh api "repos/$repo") || die "gh could not read the repository $repo: is gh logged in?"

    local visibility has_pages build="" url="" pages refusal
    visibility=$(json_field visibility <<< "$repository")
    has_pages=$(json_field has_pages <<< "$repository")
    if [[ "$has_pages" == true ]]; then
        pages=$(gh api "repos/$repo/pages") || die "gh could not read the Pages settings of $repo"
        build=$(json_field build_type <<< "$pages")
        url=$(json_field html_url <<< "$pages")
        url=${url%/}
    elif [[ "$has_pages" == false ]]; then
        build=none
    fi
    # The branch the workflow runs on and is read from: the repository's default, not a fixed main (#36).
    local branch unbranched
    branch=$(json_field default_branch <<< "$repository")
    unbranched=$(branch_refusal "$branch")
    refusal=$(exposure_refusal "$visibility" "$build")
    say "$repo: visibility $visibility, Pages ${build:-unknown}${url:+ at $url}: ${refusal:-may publish}"
    [[ -z "$refusal" ]] || die "refused: $refusal"
    say "workflow branch: ${unbranched:-$branch}"

    # K, read and checked before any build, upload or run, --store-only included (#41).
    local kept keep keep_source
    kept=$(site_versions "$root/pom.xml")
    [[ "$kept" != refused* ]] || die "refused: ${kept#refused }"
    keep=${kept%% *}
    [[ "${kept#* }" == pom ]] && keep_source="soliscode.javadoc.site.versions in pom.xml" || keep_source="the default"
    say "site versions: $keep ($keep_source)"
    [[ "$check" == false ]] || return 0
    [[ "$store_only" == true || -z "$unbranched" ]] || die "refused: $unbranched"

    [[ -z "${MAVEN_ARGS:-}" ]] || die "MAVEN_ARGS is set ('$MAVEN_ARGS'); Maven would add it to the build. Unset it."
    local var
    for var in MAVEN_OPTS JAVA_TOOL_OPTIONS _JAVA_OPTIONS JDK_JAVA_OPTIONS; do
        [[ "${!var:-}" != *-D* ]] || die "$var sets a property ('${!var}'), which the JVM passes to Maven. Unset it."
    done

    local stored
    stored=$(gh api --paginate "repos/$repo/releases?per_page=100" | javadoc_versions) \
        || die "gh could not list the releases of $repo"
    if grep -qxF "$version" <<< "$stored"; then
        say "javadoc $version is stored already; deploying the stored versions"
    else
        # The tag built here is the tag GitHub has: a stored version is never rebuilt, so a local tag that names
        # another commit would leave the wrong Javadoc on the release for good (Codex's review of #45).
        local here there
        here=$(git rev-parse "refs/tags/v$version^{commit}")
        there=$(gh api "repos/$repo/commits/v$version" --jq .sha 2> /dev/null) \
            || die "the tag v$version is not on GitHub ($repo), or GitHub could not be read; push it first (git push origin refs/tags/v$version), or check gh auth status"
        [[ "$there" == "$here" ]] || die "the tag v$version names $here here and $there on GitHub; fix the tag first"
        # Builds share ~/.m2 and a build's target/, so never two at once.
        ! pgrep -f org.codehaus.plexus.classworlds.launcher.Launcher > /dev/null \
            || die "another Maven build is running; wait for it to finish"
        local work
        work=$(mktemp -d "${TMPDIR:-/tmp}/publish-javadoc.XXXXXX")
        local log="${TMPDIR:-/tmp}/publish-javadoc-$version.log"
        # The worktree goes whatever happens; the log stays, outside it, for a failed build. The trap calls a
        # function that reads the paths when it runs, so no path is parsed again as shell text.
        cleanup_root=$root
        cleanup_work=$work
        git worktree add -q --detach "$work/src" "v$version"
        say "building the site of v$version in $work/src (log: $log)"
        # package first: in this repository the site unpacks soliscode-build-tools, which a reactor build of it
        # must have packaged (MDEP-98); in a child it only builds the jars. The release ran the tests; this runs none.
        (cd "$work/src" && mvn -B -Drevision="$version" "${site_build[@]}") > "$log" 2>&1 \
            || { tail -40 "$log" >&2; die "the site build of v$version failed; its log: $log"; }
        local apidocs="$work/src/target/site/en/apidocs" asset="$work/javadoc-$version.zip"
        [[ -f "$apidocs/index.html" ]] || die "the site has no Javadoc at target/site/en/apidocs"
        (cd "$apidocs" && zip -qr "$asset" .)
        # The tag's release, made if it has none; the asset is never replaced (a maintainer deletes it first).
        if ! gh release view "v$version" --repo "$repo" > /dev/null 2>&1; then
            gh release create "v$version" --repo "$repo" --verify-tag --title "${repo#*/} $version" \
                --notes "See RELEASES.md." > /dev/null || die "GitHub refused the release v$version (is the tag pushed?)"
            say "made the release v$version"
        fi
        gh release upload "v$version" "$asset" --repo "$repo" > /dev/null || die "the upload of javadoc $version failed"
        say "stored javadoc $version ($(du -h "$asset" | cut -f1)) on the release v$version"
        # GitHub's list again, not this script's: a draft release takes the upload, but javadoc_versions leaves a
        # draft out, so the version would be stored and yet never deployed (Codex's review of #45).
        stored=$(gh api --paginate "repos/$repo/releases?per_page=100" | javadoc_versions) \
            || die "gh could not list the releases of $repo"
        grep -qxF "$version" <<< "$stored" \
            || die "javadoc $version was uploaded, but GitHub does not list it as stored: the release v$version is a draft, or not listed yet. Publish the release on GitHub if it is a draft, then run this again"
    fi
    [[ "$store_only" == false ]] || { say "stored; no workflow started (--store-only)"; return 0; }
    # The site keeps the newest K stored versions; older ones stay on their releases (#41).
    local deployed_list versions
    deployed_list=$(tail -n "$keep" <<< "$stored")
    versions=$(tr '\n' ' ' <<< "$deployed_list" | sed 's/ *$//')
    grep -qxF "$version" <<< "$deployed_list" \
        || say "javadoc $version is stored, but is not among the newest $keep ($versions); the site keeps those"

    # A deployment with an older list must not finish after one with a newer list (the workflow's concurrency group
    # runs them one at a time; this keeps a stale list from being queued).
    local busy
    busy=$(busy_run "$repo")
    [[ -z "$busy" ]] || die "a run of $workflow in $repo is $busy; wait for it to finish"

    # The previous deployment's id, whose probe file must be gone once this one is live (step 8).
    local token previous
    token=$(python3 -I -c 'import secrets; print(secrets.token_hex(8))')
    read_tag=$token
    read_count_file=$(mktemp "${TMPDIR:-/tmp}/publish-javadoc-reads.XXXXXX")
    previous=$(previous_deployment "$url") || exit 1

    gh workflow run "$workflow" --repo "$repo" --ref "$branch" -f versions="$versions" -f token="$token" > /dev/null \
        || die "GitHub refused to start $workflow on $branch"
    local run
    run=$(find_run "$repo" "$token") || die "the run of $workflow named 'pages $token' did not appear in" \
        "$((run_lookup_tries * run_poll_interval)) seconds; if it starts later, cancel it in GitHub"
    pending_repo=$repo
    pending_run=$run
    say "run $run of $workflow on $branch deploys javadoc $versions"

    # The run, within the script's own limit: on it, the trap cancels the run.
    local watched=0 answer state conclusion run_url
    limited "$run_limit" gh run watch "$run" --repo "$repo" --exit-status --interval "$run_poll_interval" \
        > /dev/null 2>&1 || watched=$?
    (( watched != 124 )) || die "run $run has not finished after $run_limit seconds; it is cancelled"
    answer=$(gh run view "$run" --repo "$repo" --json status,conclusion,url) || die "GitHub did not give run $run"
    state=$(json_field status <<< "$answer")
    conclusion=$(json_field conclusion <<< "$answer")
    run_url=$(json_field url <<< "$answer")
    [[ "$state" == completed ]] || die "run $run is $state after the watch ended: $run_url; it is cancelled"
    pending_run=""
    # The job's own lines, the site's size among them, from its log (#41).
    local log_text lines="" refusal_line=""
    if log_text=$(gh run view "$run" --repo "$repo" --log 2> /dev/null); then
        lines=$(job_lines <<< "$log_text")
        [[ -z "$lines" ]] || printf '%s\n' "$lines"
        refusal_line=$(grep -m1 '^pages-site.sh: refused: the site of versions' <<< "$lines" || true)
    else
        say "GitHub gave no log of run $run, so its lines are not shown"
    fi
    if [[ -n "$refusal_line" ]]; then
        # A smaller K helps only where the site of the newest alone fits and more than one version was deployed: K
        # above the number stored deploys the same list (#41).
        local advice deployed_count
        deployed_count=$(wc -l <<< "$deployed_list" | tr -d ' ')
        if [[ "$refusal_line" == *", within the cap" && "$deployed_count" -gt 1 ]]; then
            advice="lower soliscode.javadoc.site.versions (now $keep, $keep_source) in the root pom.xml, below the"
            advice+=" $deployed_count versions deployed"
        else
            advice="no smaller soliscode.javadoc.site.versions helps (now $keep, $keep_source)"
        fi
        die "the pages job refused the site, and GitHub deployed nothing: $advice; or leave more out of the" \
            "Javadoc (soliscode.javadoc.site.excludePackageNames, soliscode.javadoc.site.skippedModules), which" \
            "shrinks the site from the next release on, since a stored version is never rebuilt"
    fi
    [[ "$conclusion" == success ]] || die "run $run ended $conclusion: $run_url"

    # A green run alone does not show the site works: read it as a stranger would. The deployment first, retried,
    # since Pages may serve the previous one for a while; then the newest version, latest/, and the older versions,
    # which show that the redeploy kept them. Every read from here carries the run's id in its query string.
    [[ -n "$url" ]] || die "GitHub gave no URL for the Pages site"
    read_tag=$run
    local newest code page deployed now
    newest=$(tail -1 <<< "$deployed_list")
    await_deployment "$url" "$run"
    code=$(http_code "$url/$newest/index.html") || exit 1
    [[ "$code" == 200 ]] || die "$url/$newest/index.html answered $code, not 200"
    latest_check "$url" "$newest"
    for page in $(sed 's#[^ ]*#&/index.html#g' <<< "$versions"); do
        code=$(http_code "$url/$page") || exit 1
        [[ "$code" == 200 ]] || die "$url/$page answered $code, not 200"
    done
    # The whole site: what the job deployed must be what the releases hold now, so that no list taken before the
    # concurrency group's turn stays deployed; and a deployment replaces the site, so this one's probe is served (the
    # probes are still written) and the previous one's is gone.
    deployed=$(site_text "$url/versions.txt") || exit 1
    now=$(gh api --paginate "repos/$repo/releases?per_page=100" | javadoc_versions | tail -n "$keep") \
        || die "gh could not list the releases of $repo"
    [[ "$deployed" == "$now" ]] \
        || die "the site holds $(tr '\n' ' ' <<< "$deployed")but the releases $(tr '\n' ' ' <<< "$now")(another publish?); run again"
    code=$(http_code "$url/deployment-$run.txt") || exit 1
    [[ "$code" == 200 ]] || die "this deployment's probe file, deployment-$run.txt, answered $code, not 200"
    if [[ -n "$previous" && "$previous" != "$run" ]]; then
        code=$(http_code "$url/deployment-$previous.txt") || exit 1
        [[ "$code" == 404 ]] || die "the previous deployment's probe answered $code: the site was not replaced"
    fi
    say "published: $url/latest/ (versions: $versions; each answered 200 without credentials)"
}

if [[ "${BASH_SOURCE[0]:-}" == "$0" ]]; then
    main "$@"
fi
