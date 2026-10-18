#!/usr/bin/env python3
"""The `pnpm sast` gate: run Semgrep over client/ and FAIL unless every rule ran on every file.

Semgrep reports a rule that did not finish (a per-rule timeout) or a file it could not fully parse
as an `errors` entry of level "warn" -- and still exits 0 with "Findings: 0" (#247). Its
`--timeout-threshold 0` only stops it from *abandoning* a file after N timeouts; a single rule that
times out is still skipped silently. No flag turns that into a failure, so this script reads the
JSON copy of the results and does.

Stdlib only, so it runs unchanged in the pinned `semgrep/semgrep` CI image (whose CLI is Python).

    python3 tools/semgrep/sast.py              # the gate
    python3 tools/semgrep/sast.py --selftest   # prove the check rejects what it must (sast:test)
"""

import json
import os
import subprocess
import sys
import tempfile

CONFIGS = [
    "tools/semgrep/rules",
    # Registry packs: unpinnable by design, see tools/semgrep/README.md.
    "p/typescript",
    "p/react",
    "p/xss",
    "p/secrets",
]
TARGET = "client/"

# Per-rule budget in seconds. Semgrep's default of 5 is at the edge: on an idle machine the slowest
# rule/file pair took 4.67s (express-ssrf on app-shell.tsx), so any load made it time out. 60 is ~13x
# that. If a rule ever exceeds it, the run FAILS below -- this number is headroom, not the guard.
TIMEOUT_SECONDS = "60"

# Files Semgrep's TypeScript parser cannot fully parse. The unparsed region is code NO rule sees, so
# each entry is a known coverage hole, kept visible rather than silenced. An entry that stops
# occurring fails the run too, so this list cannot outlive the hole it records.
KNOWN_PARTIAL_PARSES = {
    "client/packages/settings/src/settings-service.ts":
        "generic arrow `<T>(id: string): T =>` inside an object literal (accessor(), ~l.352); the "
        "parser loses the rest of the class from there",
    "client/packages/theme/src/ui-font-drift.test.ts":
        "a regex literal containing `<!--` (stripComments(), ~l.52)",
}


def error_kind(err):
    """`type` is a string ("Timeout") or a [name, spans] pair ("PartialParsing")."""
    t = err.get("type")
    return t[0] if isinstance(t, list) and t else str(t)


def error_path(err):
    if err.get("path"):
        return err["path"]
    t = err.get("type")
    if isinstance(t, list) and len(t) > 1 and t[1]:
        return t[1][0].get("path")
    return None


def check(results, known=KNOWN_PARTIAL_PARSES):
    """Return a list of problems; empty means every rule ran on every file it was meant to."""
    problems = []
    seen_known = set()
    for err in results.get("errors", []):
        kind, path = error_kind(err), error_path(err)
        if kind == "PartialParsing" and path in known:
            seen_known.add(path)
            continue
        rule = err.get("rule_id")
        problems.append(f"{kind}: {path or '(no path)'}" + (f" [{rule}]" if rule else "")
                        + (f" -- {err['message'].strip()}" if err.get("message") else ""))
    for path in sorted(set(known) - seen_known):
        problems.append(f"stale allowlist: {path} no longer partially parses -- remove it from "
                        "KNOWN_PARTIAL_PARSES in tools/semgrep/sast.py")
    return problems


def run():
    # CONFIGS, TARGET and the allowlist are repo-relative.
    os.chdir(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
    with tempfile.TemporaryDirectory() as tmp:
        json_path = os.path.join(tmp, "sast.json")
        cmd = ["semgrep"]
        for c in CONFIGS:
            cmd += ["--config", c]
        cmd += [TARGET, "--error", "--metrics=off",
                "--timeout", TIMEOUT_SECONDS, "--timeout-threshold", "0",
                # The default skips files over 1 MB with NO entry in `errors`, so check() could not
                # see it. Nothing in client/ is near that (largest ~316 KB); no cap, no hole.
                "--max-target-bytes", "0",
                f"--json-output={json_path}"]
        code = subprocess.call(cmd)
        try:
            with open(json_path, encoding="utf-8") as f:
                results = json.load(f)
        except (OSError, ValueError) as e:
            print(f"sast: no readable results from semgrep ({e}); exit {code}", file=sys.stderr)
            return code or 1
    problems = check(results)
    for path, why in KNOWN_PARTIAL_PARSES.items():
        print(f"sast: known coverage hole (partial parse): {path} -- {why}", file=sys.stderr)
    if problems:
        print(f"\nsast: FAILED -- {len(problems)} rule/file pair(s) did not run cleanly; a scan "
              "with gaps is not a pass (#247):", file=sys.stderr)
        for p in problems:
            print(f"  - {p}", file=sys.stderr)
        return code or 1
    return code


def selftest():
    known = {"a.ts": "fixture"}
    partial = lambda path: {"level": "warn", "type": ["PartialParsing", [{"path": path}]]}  # noqa: E731
    timeout = {"level": "warn", "type": "Timeout", "rule_id": "r", "path": "b.ts", "message": "m"}
    cases = [
        ("clean run passes", {"errors": [partial("a.ts")]}, 0),
        ("a single rule timeout fails", {"errors": [partial("a.ts"), timeout]}, 1),
        ("an unknown partial parse fails", {"errors": [partial("a.ts"), partial("c.ts")]}, 1),
        ("a stale allowlist entry fails", {"errors": []}, 1),
        ("any other error kind fails", {"errors": [partial("a.ts"), {"type": "Other", "level": "error"}]}, 1),
        # The allowlist covers PARTIAL PARSES of a file, never every error on it.
        ("a timeout on an allowlisted file fails", {"errors": [partial("a.ts"), {**timeout, "path": "a.ts"}]}, 1),
        ("a partial parse with no spans fails", {"errors": [partial("a.ts"), {"type": ["PartialParsing", []]}]}, 1),
        ("a partial parse with a top-level path is matched",
         {"errors": [{"level": "warn", "type": ["PartialParsing", []], "path": "a.ts"}]}, 0),
    ]
    failed = 0
    for name, results, want in cases:
        got = len(check(results, known))
        ok = got == want
        failed += not ok
        print(f"{'ok  ' if ok else 'FAIL'} {name} (problems: {got}, want {want})")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(selftest() if sys.argv[1:] == ["--selftest"] else run())
