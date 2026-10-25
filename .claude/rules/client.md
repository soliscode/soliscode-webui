---
paths:
  - "client/**"
  - "protocol/**"
  - "metadata/**"
  - "tools/semgrep/**"
  - "tools/csp/**"
  - "tools/pack-template/**"
  - "tools/client-version/**"
  - "tools/eslint-security/**"
  - "package.json"
  - "pnpm-lock.yaml"
  - "pnpm-workspace.yaml"
  - "turbo.json"
  - "eslint.config.mjs"
  - "knip.json"
  - ".dependency-cruiser.cjs"
  - "tsconfig*.json"
---

# Client (TypeScript, pnpm + Turbo)

Run gates from the repo root; per package: `pnpm --filter @soliscode/<pkg> {typecheck,lint,test,build}`.

## ESLint (typescript-eslint strictTypeChecked)

Common failures: `no-confusing-void-expression` (brace an arrow that calls a `void` function),
`no-unnecessary-condition`, `restrict-template-expressions` (wrap numbers in `String(...)`),
`no-floating-promises`, and `noUncheckedIndexedAccess` (index access is `T | undefined`).

## Security checks (doc 09, browser side)

- `pnpm lint:selftest` proves the security lint actually covers the code. It catches a rule that is
  configured but not applied, which `pnpm lint` cannot.
- `pnpm sast` runs Semgrep through `tools/semgrep/sast.py`, which fails on a rule timeout or partial
  parse (Semgrep itself exits 0 on both, #247). `pnpm sast:test` runs the rule fixtures. Needs
  `semgrep` and `python3` on `PATH`, and network on the first run.
- `pnpm csp:test` covers the CSP builder (`tools/csp`, ADR-0025). `vite preview` reads its config once,
  so kill a preview left running from before a policy change (`lsof -ti:4173 | xargs kill`).

## Panel pack template gate: `tools/pack-template/verify.sh`

Run it after changing the MAIN sources of `@soliscode/panel-sdk` (contract, `./vite` preset,
`./testing` kit). The template is in no workspace by design, so workspace gates stay green when the
published SDK breaks it (#276). It installs from packed tarballs in a scratch directory outside the
repo, where vitest externalizes the kit, and asserts exact test names, kit cases and build output.

## E2E (Playwright)

- `cd client/apps/dev-harness && pnpm e2e`. No manual build: its `webServer` packages the monolith with
  `-am` and runs the root `pnpm build` first, so it never tests stale code (#164).
- Kill anything on 8080/4173/4174 first; no suite reuses a server it did not start.
- Do not run `mvn` concurrently with e2e.
- `SC_E2E_SKIP_BUILD=1` skips the server build for a fast inner loop. The other suites are
  `pnpm --filter demo e2e` and `e2e:system`.

## Shared fixtures

Behaviour in both languages is pinned by a JSON fixture both sides run (`metadata/vectors/`,
`protocol/swp/vectors/`). Extend the fixture; do not fork the logic. Jackson's `asText` coerces
scalars where the TS side's `str()` does not, so a vector with a non-string value is worth adding
whenever a string field is read on both sides.

## Repository facts

- Generated Protobuf-ES code in `client/packages/protocol/src/gen/` is gitignored and rebuilt; never
  edit it.
- A long-lived dev session that "breaks" after rebuilds is usually a stale SharedWorker: close every
  tab, not just reload.
