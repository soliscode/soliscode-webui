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
cleanup() { for p in ${live_pids[@]+"${live_pids[@]}"}; do kill "$p" 2>/dev/null; wait "$p" 2>/dev/null; done; rm -rf "$tmp"; }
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
  if [[ "$a" == */.lock/pid && -d "$r/.lock.takeover" ]]; then touch "$r/parked"; sleep 30; fi
done
exec /bin/cat "$@"
EOF
# Parks take_lock between its mkdir and the rename of the pid in (the window #255 armed LOCK for).
mkdir -p "$tmp/parkmv"
cat > "$tmp/parkmv/mv" <<'EOF'
#!/bin/bash
for a in "$@"; do
  if [[ "$a" == */.lock/pid.* ]]; then r="$(dirname "$(dirname "$a")")"; touch "$r/parked"; sleep 30; fi
done
exec /bin/mv "$@"
EOF
chmod +x "$tmp/parkmv/mv"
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
# fresh <pid> : a release home holding a lock with that pid; fresh "" : one with no lock at all.
fresh() {
  rm -rf "$H" "$tmp/m2"; mkdir -p "$R" "$tmp/m2"
  [[ -z "$1" ]] || { mkdir "$R/.lock"; echo "$1" > "$R/.lock/pid"; }
}
# run <extra PATH or ""> : runs release.sh to completion, output in $tmp/out
run() {
  PATH="$1$PATH" WEBUI_RELEASE_HOME="$H" MAVEN_REPO_LOCAL="$tmp/m2" \
    bash "$release" --abandon 0.1.99 > "$tmp/out" 2>&1
}
# parked <signal> : runs release.sh in its own process group, parks it inside the takeover, signals the
# GROUP (as a terminal's Ctrl-C does; a background job would otherwise start with SIGINT ignored).
# parked <signal> [shim dir] : $? is the run's exit status, or 255 if it never parked.
parked() {
  PATH="${2:-$tmp/park}:$PATH" WEBUI_RELEASE_HOME="$H" MAVEN_REPO_LOCAL="$tmp/m2" \
    perl -e '$SIG{INT}="DEFAULT"; setpgrp(0,0); exec @ARGV' bash "$release" --abandon 0.1.99 \
    > "$tmp/out" 2>&1 &
  local pid=$! i
  for i in $(seq 1 100); do [[ -e "$R/parked" ]] && break; perl -e 'select undef,undef,undef,0.1'; done
  [[ -e "$R/parked" ]] || { kill -KILL -- "-$pid" 2>/dev/null; { wait "$pid"; } 2>/dev/null; return 255; }
  kill "-$1" -- "-$pid"
  { wait "$pid"; } 2>/dev/null
}
signum() { case "$1" in TERM) echo 15 ;; INT) echo 2 ;; esac; }
got_past() { grep -q "no release 0.1.99 in progress" "$tmp/out"; }

# ---- cases -------------------------------------------------------------------------------------------
# Each signal case first proves the signal LANDED inside the takeover — the exit status is the signal's,
# the run never got past the lock, and the stale lock it was taking over is untouched — because "no
# .lock.takeover" alone also holds for a run that ignored the signal and finished (#255 review).
for sig in TERM INT; do
  dead="$(dead_pid)"
  fresh "$dead"
  parked "$sig"; code=$?
  if [[ $code -eq 255 ]]; then fail "SIG$sig: the run never reached the takeover"; continue; fi
  if [[ $code -ne $((128 + $(signum "$sig"))) ]] || got_past \
      || [[ "$(/bin/cat "$R/.lock/pid" 2>/dev/null)" != "$dead" ]]; then
    fail "SIG$sig did not interrupt the takeover (exit $code): $(head -1 "$tmp/out")"
  elif [[ -e "$R/.lock.takeover" ]]; then
    fail "SIG$sig inside the takeover stranded .lock.takeover"
  else
    pass "SIG$sig inside the takeover leaves no .lock.takeover, and the stale lock as it was"
  fi
done

fresh ""
parked TERM "$tmp/parkmv"; code=$?
if [[ $code -eq 255 ]]; then fail "SIGTERM: the run never reached take_lock's rename"
elif [[ $code -ne 143 ]] || got_past; then fail "SIGTERM did not interrupt take_lock (exit $code)"
elif [[ -e "$R/.lock" ]]; then fail "SIGTERM between take_lock's mkdir and its pid stranded a pid-less .lock"
else pass "SIGTERM inside take_lock leaves no pid-less .lock"
fi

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
