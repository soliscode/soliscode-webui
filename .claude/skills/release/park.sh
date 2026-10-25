#!/usr/bin/env bash
# Park a local-only release's "Release <version>" commit on release/<version> and put main back on
# origin/main (the /release skill, step 6). Exits before any reset unless the branch holds THIS
# release's commit, so the record is never left reachable only from the reflog. Safe to re-run.
set -euo pipefail
v="${1:?usage: park.sh <version>}"
[[ "$v" =~ ^0\.1\.[1-9][0-9]*$ ]] || { echo "park: '$v' is not a 0.1.N version" >&2; exit 2; }
[[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || { echo "park: not on main" >&2; exit 1; }
b="release/$v"
if [[ "$(git log -1 --format=%s HEAD)" == "Release $v" ]]; then
  if git rev-parse -q --verify "refs/heads/$b" >/dev/null; then
    [[ "$(git rev-parse "$b")" == "$(git rev-parse HEAD)" ]] \
      || { echo "park: $b exists and is not HEAD (the Release $v commit); nothing reset" >&2; exit 1; }
  else
    git branch "$b"
  fi
  git fetch -q origin main
  git reset -q --keep origin/main
  echo "park: Release $v kept on $b; main is origin/main"
elif git rev-parse -q --verify "refs/heads/$b" >/dev/null && [[ "$(git log -1 --format=%s "$b")" == "Release $v" ]]; then
  echo "park: already parked on $b"
else
  echo "park: neither HEAD nor $b is the Release $v commit; nothing reset" >&2
  exit 1
fi
