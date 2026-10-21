#!/usr/bin/env bash
# Selftest of release.sh's one-run-at-a-time lock (#255): the stale-lock takeover, interrupted and not.
#
# Runs the REAL release.sh as `--abandon 0.1.99` against a sandbox release home and ~/.m2, so nothing
# outside a temp dir is touched. With no 0.1.99 in progress, a run that gets PAST the lock stops at
# "no release 0.1.99 in progress"; that line is how a case tells "took the lock" from "was refused".
#
# A crash cannot be placed with timing alone, so a `cat` shim on PATH parks the run INSIDE the takeover
# (on the re-read of .lock/pid while .lock.takeover exists) and the case signals it there.
set -uo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
release="$here/release.sh"
tmp="$(mktemp -d)"
live_pids=()
cleanup() { for p in "${live_pids[@]}"; do kill "$p" 2>/dev/null; wait "$p" 2>/dev/null; done; rm -rf "$tmp"; }
trap cleanup EXIT
failures=0
fail() { echo "FAIL: $*" >&2; failures=$((failures + 1)); }
pass() { echo "ok:   $*"; }

# A pid nothing is using, checked rather than assumed.
dead_pid() { local p=99999; while kill -0 "$p" 2>/dev/null; do p=$((p - 1)); done; echo "$p"; }

# ---- shims -------------------------------------------------------------------------------------------
mkdir -p "$tmp/park" "$tmp/badps" "$tmp/swap"
cat > "$tmp/park/cat" <<'EOF'
#!/bin/bash
for a in "$@"; do r="$(dirname "$(dirname "$a")")"
  if [[ "$a" == */.lock/pid && -d "$r/.lock.takeover" ]]; then touch "$r/parked"; sleep 3; fi
done
exec /bin/cat "$@"
EOF
printf '#!/bin/bash\nexit 1\n' > "$tmp/badps/ps"
# The lock changes hands mid-takeover: the re-read sees the stale pid, then a run that holder_live
# misjudged hands it on (88888), and a third run has created a fresh .lock by the time the moved one is
# checked. Reachable only through a misjudgement, so it is staged.
cat > "$tmp/swap/cat" <<'EOF'
#!/bin/bash
for a in "$@"; do r="$(dirname "$(dirname "$a")")"
  if [[ "$a" == */.lock/pid && -d "$r/.lock.takeover" ]]; then /bin/cat "$a"; echo 88888 > "$a"; exit 0; fi
  if [[ "$a" == */.lock.stale.*/pid ]]; then mkdir -p "$r/.lock"; echo 77777 > "$r/.lock/pid"; fi
done
exec /bin/cat "$@"
EOF
chmod +x "$tmp"/park/cat "$tmp"/badps/ps "$tmp"/swap/cat

# ---- harness -----------------------------------------------------------------------------------------
H="$tmp/home"
R="$H/release"
fresh() { rm -rf "$H" "$tmp/m2"; mkdir -p "$R/.lock" "$tmp/m2"; echo "$1" > "$R/.lock/pid"; }
# run <extra PATH or ""> : runs release.sh to completion, output in $tmp/out
run() {
  PATH="$1$PATH" WEBUI_RELEASE_HOME="$H" MAVEN_REPO_LOCAL="$tmp/m2" \
    bash "$release" --abandon 0.1.99 > "$tmp/out" 2>&1
}
# parked <signal> : runs release.sh in its own process group, parks it inside the takeover, signals the
# GROUP (as a terminal's Ctrl-C does; a background job would otherwise start with SIGINT ignored).
parked() {
  PATH="$tmp/park:$PATH" WEBUI_RELEASE_HOME="$H" MAVEN_REPO_LOCAL="$tmp/m2" \
    perl -e '$SIG{INT}="DEFAULT"; setpgrp(0,0); exec @ARGV' bash "$release" --abandon 0.1.99 \
    > "$tmp/out" 2>&1 &
  local pid=$! i
  for i in $(seq 1 100); do [[ -e "$R/parked" ]] && break; perl -e 'select undef,undef,undef,0.1'; done
  [[ -e "$R/parked" ]] || { kill -KILL -- "-$pid" 2>/dev/null; wait "$pid"; return 1; }
  kill "-$1" -- "-$pid"
  { wait "$pid"; } 2>/dev/null
  return 0
}
got_past() { grep -q "no release 0.1.99 in progress" "$tmp/out"; }

# ---- cases -------------------------------------------------------------------------------------------
for sig in TERM INT; do
  fresh "$(dead_pid)"
  if ! parked "$sig"; then fail "SIG$sig: the run never reached the takeover"; continue; fi
  [[ -e "$R/.lock.takeover" ]] && fail "SIG$sig inside the takeover stranded .lock.takeover" \
    || pass "SIG$sig inside the takeover leaves no .lock.takeover"
done

fresh "$(dead_pid)"
run ""
got_past && [[ ! -e "$R/.lock" && ! -e "$R/.lock.takeover" ]] \
  && pass "a dead holder's lock is taken over, and released on exit" \
  || fail "a dead holder's lock was not taken over: $(head -1 "$tmp/out")"

sleep 120 & other=$!; live_pids+=("$other")
fresh "$other"
run ""
got_past && pass "a pid reused by an unrelated process is stale" \
  || fail "a reused pid was treated as live: $(head -1 "$tmp/out")"

fresh "$other"
run "$tmp/badps:"
! got_past && grep -q "another release run (pid $other)" "$tmp/out" && [[ "$(/bin/cat "$R/.lock/pid")" == "$other" ]] \
  && pass "a LIVE pid that ps cannot describe is held, not taken over" \
  || fail "a live pid with a failing ps was taken over: $(head -1 "$tmp/out")"

bash -c 'exec -a "bash tools/release/release.sh" sleep 120' & holder=$!; live_pids+=("$holder")
perl -e 'select undef,undef,undef,0.2'
fresh "$holder"
run ""
! got_past && grep -q "another release run (pid $holder)" "$tmp/out" \
  && pass "a live release.sh holder is refused" \
  || fail "a live release.sh holder was not refused: $(head -1 "$tmp/out")"

fresh "$(dead_pid)"
mkdir "$R/.lock.takeover"
run ""
! got_past && grep -q "remove $R/.lock.takeover by hand" "$tmp/out" \
  && pass "a stranded .lock.takeover is refused, naming it" \
  || fail "a stranded .lock.takeover was not refused: $(head -1 "$tmp/out")"

fresh "$(dead_pid)"
run "$tmp/swap:"
stale=("$R"/.lock.stale.*)
if ! got_past && [[ -d "${stale[0]}" && "$(/bin/cat "$R/.lock/pid")" == 77777 ]] \
    && [[ ! -e "$R/.lock/$(basename "${stale[0]}")" && ! -e "$R/.lock.takeover" ]] \
    && grep -q "left at ${stale[0]}" "$tmp/out"; then
  pass "a lock that changed hands is not nested in a fresh .lock, and is named"
else
  fail "lock changed hands: $(ls -A "$R" "$R/.lock" 2>&1 | tr '\n' ' ') | $(head -1 "$tmp/out")"
fi

if [[ $failures -gt 0 ]]; then echo "lock selftest: $failures FAILED" >&2; exit 1; fi
echo "lock selftest: all passed"
