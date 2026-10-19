#!/usr/bin/env bash
# The local npm registry for releases (ADR-0043 D6): a pinned Verdaccio on 127.0.0.1.
#
#   tools/release/registry.sh start      start it (idempotent), storage under ~/.soliscode/verdaccio
#   tools/release/registry.sh stop
#   tools/release/registry.sh status     exit 0 iff it answers
#   tools/release/registry.sh selftest   prove, on a THROWAWAY instance with the same committed config,
#                                        that a version cannot be republished or unpublished
#
# The selftest never touches the live registry: unpublish is denied there, so a probe package published
# to it could never be removed and would be visible to every consumer.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
here="$root/tools/release/verdaccio"
# shellcheck source=registries.env
source "$root/tools/release/registries.env"
home="${WEBUI_RELEASE_HOME:-$HOME/.soliscode}/verdaccio"

die() { echo "registry: $*" >&2; exit 1; }

live_port() {
  [[ "$WEBUI_NPM_REGISTRY" =~ ^http://127\.0\.0\.1:([0-9]+)/?$ ]] \
    || die "WEBUI_NPM_REGISTRY=$WEBUI_NPM_REGISTRY is not a local registry; this script runs only the local one"
  echo "${BASH_REMATCH[1]}"
}

# Install the pinned Verdaccio (with its lockfile) outside the workspace, once per lockfile content.
install() {
  local stamp="$here/node_modules/.lock-sha"
  local want; want="$(shasum "$here/pnpm-lock.yaml" | cut -d' ' -f1)"
  if [[ ! -x "$here/node_modules/.bin/verdaccio" || "$(cat "$stamp" 2>/dev/null)" != "$want" ]]; then
    pnpm install --dir "$here" --ignore-workspace --frozen-lockfile --silent \
      || die "installing the pinned verdaccio failed (needs network once)"
    echo "$want" > "$stamp"
  fi
}

# A runtime config = the committed rules + this instance's storage.
runtime_config() {
  local dir="$1"
  mkdir -p "$dir/storage"
  { echo "storage: $dir/storage"; cat "$here/config.yaml"; } > "$dir/config.yaml"
}

answers() { curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$1/-/ping"; }

launch() {
  local dir="$1" port="$2"
  runtime_config "$dir"
  nohup "$here/node_modules/.bin/verdaccio" --config "$dir/config.yaml" --listen "127.0.0.1:$port" \
    > "$dir/verdaccio.log" 2>&1 &
  echo $! > "$dir/verdaccio.pid"
  disown   # no "Terminated" job notice when it is stopped
  for _ in $(seq 1 60); do
    answers "$port" && return 0
    kill -0 "$(cat "$dir/verdaccio.pid")" 2>/dev/null || break
    sleep 0.5
  done
  tail -20 "$dir/verdaccio.log" >&2
  die "verdaccio did not come up on 127.0.0.1:$port (log: $dir/verdaccio.log)"
}

halt() {
  local dir="$1"
  [[ -f "$dir/verdaccio.pid" ]] || return 0
  kill "$(cat "$dir/verdaccio.pid")" 2>/dev/null || true
  rm -f "$dir/verdaccio.pid"
}

# Publish a minimal package; prints npm's exit status instead of failing the script.
publish_probe() {
  local port="$1" name="$2" version="$3" scratch; scratch="$(mktemp -d)"
  printf '{"name":"%s","version":"%s","license":"Apache-2.0"}\n' "$name" "$version" > "$scratch/package.json"
  printf '//127.0.0.1:%s/:_authToken=local-anonymous\n' "$port" > "$scratch/.npmrc"
  ( cd "$scratch" && npm publish --registry "http://127.0.0.1:$port/" --userconfig "$scratch/.npmrc" \
      >/dev/null 2>&1 ) && echo 0 || echo 1
  rm -rf "$scratch"
}

unpublish_probe() {
  local port="$1" spec="$2" npmrc; npmrc="$(mktemp)"
  printf '//127.0.0.1:%s/:_authToken=local-anonymous\n' "$port" > "$npmrc"
  npm unpublish "$spec" --force --registry "http://127.0.0.1:$port/" --userconfig "$npmrc" >/dev/null 2>&1 \
    && echo 0 || echo 1
  rm -f "$npmrc"
}

selftest() {
  install
  local dir port fails=0
  dir="$(mktemp -d)"
  port="$(python3 -I -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
  trap 'halt "$dir"; rm -rf "$dir"' RETURN
  launch "$dir" "$port"
  check() { if [[ "$2" == "$3" ]]; then echo "ok   $1"; else echo "FAIL $1"; fails=$((fails + 1)); fi; }
  check "a new @soliscode version publishes"            "$(publish_probe "$port" @soliscode/release-selftest 1.0.0)" 0
  check "the same version cannot be republished"         "$(publish_probe "$port" @soliscode/release-selftest 1.0.0)" 1
  check "a published version cannot be unpublished"      "$(unpublish_probe "$port" @soliscode/release-selftest@1.0.0)" 1
  check "the version is still served after that attempt" \
    "$(curl -fsS -o /dev/null "http://127.0.0.1:$port/@soliscode%2frelease-selftest/1.0.0" && echo 0 || echo 1)" 0
  check "a package outside @soliscode cannot be published" "$(publish_probe "$port" release-selftest-unscoped 1.0.0)" 1
  [[ $fails -eq 0 ]] || die "selftest: $fails check(s) failed — the committed config does not make releases immutable"
  echo "registry: selftest passed"
}

cmd="${1:-}"
case "$cmd" in
  start)
    port="$(live_port)"
    if answers "$port"; then echo "registry: already up on 127.0.0.1:$port"; exit 0; fi
    install
    launch "$home" "$port"
    echo "registry: up on 127.0.0.1:$port (storage $home/storage, log $home/verdaccio.log)"
    ;;
  stop) halt "$home"; echo "registry: stopped" ;;
  status)
    port="$(live_port)"
    answers "$port" || { echo "registry: down"; exit 1; }
    # The selftest proves the COMMITTED config; a registry started from an older one (say, before the
    # unpublish deny) would keep running after the selftest passed. So the live one must match it.
    fresh="$(mktemp -d)"; runtime_config "$fresh" >/dev/null
    if ! diff -q <(sed 1d "$home/config.yaml" 2>/dev/null) <(sed 1d "$fresh/config.yaml") >/dev/null; then
      rm -rf "$fresh"
      echo "registry: up on 127.0.0.1:$port, but NOT running the committed config — stop and start it"; exit 1
    fi
    rm -rf "$fresh"
    echo "registry: up on 127.0.0.1:$port, running the committed config"
    ;;
  selftest) selftest ;;
  *) echo "usage: $0 start|stop|status|selftest" >&2; exit 2 ;;
esac
