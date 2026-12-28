#!/bin/sh
# Copyright 2025 Evan Bergstrom
# SPDX-License-Identifier: Apache-2.0

# The pages workflow's work (.github/workflows/pages.yml), a file of its own so that a test can run it: unpacks each
# stored Javadoc version, which the job has downloaded from its GitHub release, into public/<version>/, writes
# latest/ as stub pages that send a reader on to the newest (GitHub Pages has no rewrites), writes the index and the
# files publish-javadoc.sh reads, then measures the site and refuses one over GitHub Pages' 1 GB before the upload
# (docs/design/reference/documentation.md, section 3; github.md, section 2.5). POSIX sh, as the runner's sh (dash)
# runs it. It builds nothing and downloads nothing. A child that publishes has a copy, installed by soliscode:docs
# with publish-javadoc.sh and the workflow from the tag of its parent version.
#
# Usage: GITHUB_RUN_ID=<run id> sh scripts/pages-site.sh <zip directory> <version>...
#        (each version's javadoc-<version>.zip in the directory, oldest first; the last is latest/)

set -eu
# No path here is a pattern: a version given as * must reach the check below as it is.
set -f

say() { echo "pages-site.sh: $*"; }
refuse() { echo "pages-site.sh: refused: $*"; exit 1; }

# GitHub Pages' cap on a published site, "1 GB", read as the smaller 10^9 bytes, applied to the files. The variable is
# for the test: raising it only moves the refusal back to GitHub. Set but empty, it refuses.
cap=${PAGES_SITE_CAP-1000000000}
case $cap in '' | *[!0-9]*) refuse "PAGES_SITE_CAP ('$cap') is not a whole number of bytes" ;; esac
# Leading zeros go, or sh's arithmetic would read the cap as octal.
cap=${cap#"${cap%%[!0]*}"}
cap=${cap:-0}
[ "$cap" -gt 0 ] || refuse "PAGES_SITE_CAP is 0"

[ $# -ge 1 ] || refuse "usage: sh scripts/pages-site.sh <zip directory> <version>..."
zips=$1
shift
versions=""
for version in "$@"; do versions="${versions:+$versions }$version"; done
# shellcheck disable=SC2086 # split and joined again, so that spaces around a version do not count
versions=$(printf '%s ' $versions)
versions=${versions% }
[ -n "$versions" ] || refuse "no versions given"
for version in $versions; do
    case $version in '' | *[!0-9.]* | .* | *. | *..*) refuse "'$version' is not a version" ;; esac
done
run_id=${GITHUB_RUN_ID:-}
case $run_id in '' | *[!0-9]*) refuse "GITHUB_RUN_ID ('$run_id') is not a run id" ;; esac
[ -d "$zips" ] || refuse "no directory of zips at $zips"
# The site's title: the repository's name, as GitHub gives it to the job.
title=${GITHUB_REPOSITORY:-}
title=${title##*/}
[ -n "$title" ] || title=Javadoc

scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

# The site's index page, for the versions $2..., the newest $1, to standard output.
write_index() {
    newest=$1
    shift
    printf '%s\n' '<!DOCTYPE html><html lang="en"><head><meta charset="utf-8">'
    printf '%s\n' "<title>$title API reference</title></head><body>"
    printf '%s\n' "<h1>$title API reference</h1><ul>"
    printf '%s\n' "<li><a href=\"latest/\">latest</a> ($newest)</li>"
    for version in "$@"; do printf '%s\n' "<li><a href=\"$version/\">$version</a></li>"; done
    printf '%s\n' '</ul></body></html>'
}

# The stub under latest/ of the newest's page $1 (a path under the version's directory): a page that answers 200 and
# sends the reader to the newest's same page, relative to its own depth, by a line of script that keeps the link's
# fragment (a method's anchor), a meta refresh for a reader without script, a canonical link, and a plain link.
write_stub() {
    path=$1
    case $path in *'"'* | *"'"* | *'<'* | *'>'* | *'&'* | *'\'*) refuse "a page's path holds a character a stub cannot carry: $path" ;; esac
    rest=$path
    up=../
    while :; do
        case $rest in */*) rest=${rest#*/} up=../$up ;; *) break ;; esac
    done
    target=$up$latest/$path
    {
        printf '%s\n' '<!DOCTYPE html><html lang="en"><head><meta charset="utf-8">'
        printf '%s\n' "<title>$title API reference, latest ($latest)</title>"
        printf '%s\n' "<script>location.replace(\"$target\" + location.hash)</script>"
        printf '%s\n' "<meta http-equiv=\"refresh\" content=\"0; url=$target\">"
        printf '%s\n' "<link rel=\"canonical\" href=\"$target\">"
        printf '%s\n' "</head><body><p>The newest release is $latest: <a href=\"$target\">$target</a>.</p></body></html>"
    } > "public/latest/$path"
}

# The bytes of the files under public/, leaving out each path after $1... (and, for a directory, all under it). It
# prints the count, or nothing and returns 1 if it could not measure: POSIX sh has no pipefail, so find's success is
# recorded apart from the pipe, as an ok in a marker file of the measure's own outside public/, which counts only if
# find exited 0 and the marker was written; wc must succeed, with digits. A find was seen to exit 0 when a cat it ran
# for an earlier batch of files failed (busybox's, for #41), so each batch's cat records its own failure by removing
# a file made beside the marker before the walk, whose absence refuses too: a removal needs no new file, so a full
# disk or no free inode cannot hide it.
measure() {
    prune=""
    for path in "$@"; do prune="$prune -path $path -prune -o"; done
    marker=$(mktemp) || return 1
    : > "$marker" && [ ! -s "$marker" ] && : > "$marker.clean" || { rm -f "$marker" "$marker.clean"; return 1; }
    # $prune is unquoted on purpose: its words are find's arguments, and the paths are public/ and version numbers.
    # shellcheck disable=SC2086
    count=$({ find public $prune -type f -exec sh -c 'cat -- "$@" || rm -f "$0"' "$marker.clean" {} + \
        && echo ok > "$marker"; } | wc -c) || count=""
    written=$(cat "$marker" 2> /dev/null || true)
    [ -e "$marker.clean" ] || written=failed
    rm -f "$marker" "$marker.clean"
    # macOS's wc pads its count with spaces; GNU's and busybox's do not.
    # shellcheck disable=SC2086
    count=$(echo $count)
    [ "$written" = ok ] || return 1
    case $count in '' | *[!0-9]*) return 1 ;; esac
    echo "$count"
}

# A fresh site each run: the job's checkout has none, and a run here must not unzip over an old one.
rm -rf public
mkdir public
latest=""
for version in $versions; do
    zip=$zips/javadoc-$version.zip
    [ -f "$zip" ] || refuse "no $zip: the job did not download version $version"
    [ ! -e "public/$version" ] || refuse "version $version is given twice"
    mkdir "public/$version"
    unzip -q "$zip" -d "public/$version"
    latest=$version
done
[ -f "public/$latest/index.html" ] || refuse "the newest version, $latest, has no index.html"

# latest/: VERSION, and a stub for each page of the newest at the same path, its directories made first. The files
# that are not pages get none: the newest's own pages load them from <newest>/. The lists go to files, so that a
# find that fails ends the script rather than leaving latest/ short.
mkdir public/latest
echo "$latest" > public/latest/VERSION
(cd "public/$latest" && find . -type d) > "$scratch/dirs" || refuse "the newest's directories could not be listed"
(cd "public/$latest" && find . -type f -name '*.html') > "$scratch/pages" \
    || refuse "the newest's pages could not be listed"
while IFS= read -r dir; do mkdir -p "public/latest/${dir#./}"; done < "$scratch/dirs"
while IFS= read -r page; do write_stub "${page#./}"; done < "$scratch/pages"

# shellcheck disable=SC2086
for version in $versions; do echo "$version"; done > public/versions.txt
echo "$run_id" > public/deployment.txt
: > "public/deployment-$run_id.txt"
# shellcheck disable=SC2086
write_index "$latest" $versions > public/index.html

bytes=$(measure) || refuse "the site could not be measured (its bytes)"
say "the site is $bytes bytes ($((bytes * 100 / cap))% of the cap of $cap)"

if [ "$bytes" -le "$cap" ]; then
    if [ $((bytes * 100)) -gt $((cap * 80)) ]; then
        say "warning: the site is near GitHub Pages' cap; lower soliscode.javadoc.site.versions, or leave more out" \
            "of the Javadoc"
    fi
    exit 0
fi

# Over the cap: the site as K=1 would deploy it, so that publish-javadoc.sh can say whether a smaller K helps. Every
# other version's directory is left out, and the index and versions.txt are measured in their one-version forms.
others=""
for version in $versions; do [ "$version" = "$latest" ] || others="$others public/$version"; done
write_index "$latest" "$latest" > "$scratch/index.html"
echo "$latest" > "$scratch/versions.txt"
# shellcheck disable=SC2086
one_bytes=$(measure $others public/index.html public/versions.txt) \
    || refuse "the site could not be measured (the newest alone)"
one_bytes=$((one_bytes + $(wc -c < "$scratch/index.html") + $(wc -c < "$scratch/versions.txt")))
if [ "$one_bytes" -le "$cap" ]; then
    fits="within the cap"
else
    fits="also over the cap"
fi
refuse "the site of versions $versions is $bytes bytes, over GitHub Pages' cap of $cap bytes; a site of the newest," \
    "$latest, alone would be $one_bytes bytes, $fits"
