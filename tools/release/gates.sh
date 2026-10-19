#!/usr/bin/env bash
# Runs the release gates and records, per gate, that it passed on THIS tree (ADR-0043 D4).
#
#   tools/release/gates.sh                 run every gate in gates.list not yet recorded for this tree
#   tools/release/gates.sh <gate>…         run (or re-run) the named gates — e.g. one that flaked
#   tools/release/gates.sh --status        what is recorded for this tree; exit 1 if anything is missing
#   tools/release/gates.sh --check-clean   what would make this working copy refuse to record
#
# Evidence: $(git rev-parse --git-common-dir)/release-evidence/<tree>/<gate>. It is written only when
# the gate exits 0 AND the working copy was clean (release_lib.py clean) with the same tree both before
# and after the gate. The tree hash covers tracked files only; `clean` closes the rest (D4's table).
set -uo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root" || exit 2
lib=(python3 -I tools/release/release_lib.py)
# A recorded gate must have EXECUTED. Turbo's cache (.turbo/) would otherwise replay an earlier pass —
# its task inputs are narrower than what a lint, test or typecheck actually reads (no upstream
# packages, no tsconfig for lint) — and the evidence would claim a run that never happened.
export TURBO_FORCE=true
evidence_root="$(cd "$(git rev-parse --git-common-dir)" && pwd)/release-evidence"
logs="${TMPDIR:-/tmp}/webui-gates"
mkdir -p "$logs"

gate_names() { grep -vE '^\s*(#|$)' tools/release/gates.list | awk '{print $1}'; }
gate_cmd() { grep -vE '^\s*(#|$)' tools/release/gates.list | awk -v g="$1" '$1 == g { $1 = ""; sub(/^ +/, ""); print }'; }
tree() { git rev-parse 'HEAD^{tree}'; }

status() {
  local t missing=0; t="$(tree)"
  echo "gates: tree $t"
  for g in $(gate_names); do
    if [[ -f "$evidence_root/$t/$g" ]]; then
      echo "  ok       $g  ($(sed -n 's/^date=//p' "$evidence_root/$t/$g"))"
    else
      echo "  missing  $g"; missing=$((missing + 1))
    fi
  done
  [[ $missing -eq 0 ]]
}

case "${1:-}" in
  --status) status; exit $? ;;
  --check-clean)
    if "${lib[@]}" clean; then echo "gates: clean — evidence would be recorded"; exit 0; fi
    echo "gates: NOT clean — nothing would be recorded"; exit 1 ;;
esac

if ! "${lib[@]}" clean; then
  echo "gates: the working copy is not clean (above); no evidence can be recorded. Commit or remove it." >&2
  exit 1
fi
"${lib[@]}" revision-check >/dev/null || exit 1
pnpm install --frozen-lockfile --offline --silent || { echo "gates: node_modules does not match the lockfile" >&2; exit 1; }

before="$(tree)"
if [[ $# -gt 0 ]]; then selected=("$@"); else
  selected=()
  for g in $(gate_names); do [[ -f "$evidence_root/$before/$g" ]] || selected+=("$g"); done
fi

if [[ ${#selected[@]} -eq 0 ]]; then echo "gates: every gate is already recorded for $before"; status; exit $?; fi
failed=()
for g in "${selected[@]}"; do
  cmd="$(gate_cmd "$g")"
  [[ -n "$cmd" ]] || { echo "gates: no gate named $g in gates.list" >&2; exit 2; }
  log="$logs/$before-$g.log"
  echo "gates: $g — $cmd"
  start=$(date +%s)
  bash -c "$cmd" > "$log" 2>&1
  code=$?
  after="$(tree)"
  if [[ $code -ne 0 ]]; then
    echo "gates: $g FAILED (exit $code, log $log)"; failed+=("$g"); continue
  fi
  if [[ "$after" != "$before" ]] || ! "${lib[@]}" clean >/dev/null; then
    echo "gates: $g passed, but the tree or working copy changed while it ran; NOT recorded" >&2
    "${lib[@]}" clean; failed+=("$g"); continue
  fi
  mkdir -p "$evidence_root/$before"
  {
    echo "gate=$g"
    echo "tree=$before"
    echo "commit=$(git rev-parse HEAD)"
    echo "date=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "seconds=$(( $(date +%s) - start ))"
    echo "command=$cmd"
    # The last line that looks like a summary, for RELEASES.md.
    echo "summary=$(grep -E 'Tests run:|Tasks:|passed|BUILD SUCCESS|Findings|All matched files|✓' "$log" | tail -1 | sed 's/^\[[A-Z]*\] //')"
  } > "$evidence_root/$before/$g"
  echo "gates: $g passed — recorded"
done

echo
status
[[ ${#failed[@]} -eq 0 ]] || { echo "gates: failed or not recorded: ${failed[*]}"; exit 1; }
