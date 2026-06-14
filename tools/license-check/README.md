# license-check

OSI allowlist enforcement (Q1, assumption A2 — docs/design/system/03-nfr-and-slos.md,
12-monorepo-layout.md).

- **Server**: `allowlist.txt` feeds `license-maven-plugin` via the `license-check` Maven
  profile (parent POM); the CI `quality` stage runs `mvn -P license-check verify` and fails
  on any dependency whose declared license is not on the list. The file is read as
  **one license name per line** (the plugin's `includedLicenses` file format — a single
  pipe-delimited line is parsed as one literal license and matches nothing). Several lines
  are spelling variants of the same OSI license (e.g. `Apache 2.0`, `Apache-2.0`,
  `The Apache License, Version 2.0`) because upstream POMs name licenses inconsistently.
- **Client**: pnpm-side enforcement (e.g. `license-checker-rseidelsohn` over the workspace)
  is added when the first runtime dependency lands; dev-tooling-only packages are out of
  scope for the shipped-artifact check.

Copyleft (GPL/LGPL/AGPL) is not on the list by policy; adding any license requires an ADR
note per the A2 policy.
