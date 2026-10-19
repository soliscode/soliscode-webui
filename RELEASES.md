# Releases

Each release is `0.1.N` for every Maven artifact and every `@soliscode/*` package, tagged `v0.1.N` on
the commit its gates passed on. How to depend on one: [docs/consuming/README.md](docs/consuming/README.md).
How one is made: [tools/release/README.md](tools/release/README.md) and ADR-0043.

## 0.1.1 — 2026-10-19

Commit `3c235063d8`, tagged `v0.1.1`.

- Maven: `com.soliscode.webui:<module>:0.1.1` (BOM `webui-bom:0.1.1`); the UI server is
  `webui-monolith-app:0.1.1`, a plugin bundle is `<plugin>:0.1.1:jar:plugin`.
- npm: `@soliscode/<package>@0.1.1` (9 packages, lockstep).
- Shell source: `git worktree add --detach <dir> v0.1.1` (docs/consuming/README.md).

### Caller-visible changes

None.

### Issues

- The first release: the issues before it are in the git log.

### Gates (each passed on tree `1cbd1015d1`)

- client-arch: 
- client-build:  Tasks:    13 successful, 13 total
- client-format: All matched files use Prettier code style!
- client-knip: 
- client-lint:  Tasks:    11 successful, 11 total
- client-test:  Tasks:    11 successful, 11 total
- client-typecheck:  Tasks:    22 successful, 22 total
- e2e-demo:   9 passed (1.3m)
- e2e-demo-system:   34 passed (2.8m)
- e2e-dev-harness:   97 passed (6.3m)
- enforcer-selftest: enforcer selftest: all checks passed
- plugin-template: 
- release-selftest: 
- security-csp: 
- security-lint-selftest: 
- security-sast:  • Findings: 0 (0 blocking)
- security-sast-test: 6/6: ✓ All tests passed
- server-license: BUILD SUCCESS
- server-verify: BUILD SUCCESS
