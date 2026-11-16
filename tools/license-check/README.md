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
  A variant is added only for a license ALREADY allowed under another spelling: e.g.
  `BSD 2-Clause License` (#252) is how `com.github.luben:zstd-jni` (via kafka-clients) spells
  `BSD-2-Clause`. A license not yet on the list is a policy decision, not a spelling. A name
  that does not say which license it is (`BSD License`, which could be the non-OSI BSD-4-Clause;
  `GNU Lesser General Public License`, with no version) is not a spelling of any one license, so
  it is never added (#253): the plugin matches names exactly, and every dependency declaring it
  would pass.
- **Client**: pnpm-side enforcement (e.g. `license-checker-rseidelsohn` over the workspace)
  is added when the first runtime dependency lands; dev-tooling-only packages are out of
  scope for the shipped-artifact check.

## Copyleft policy

**Weak / linking-safe copyleft is accepted for third-party dependencies** — EPL (1.0/2.0),
LGPL, and GPL **with the Classpath Exception** (`GPL2 w/ CPE`, how the JDK itself ships). These
permit using the artifact as a library without imposing copyleft on our own code, and they cover
ubiquitous, standard deps (logback = EPL-1.0/LGPL; jakarta APIs = EPL-2.0/GPL2-w-CPE; both used
under their permissive option). **Strong / forcing copyleft remains excluded**: plain GPL
(without the Classpath Exception), AGPL (network copyleft), and SSPL — none are on the list, so a
dependency offering only those fails the gate.

This is the deliberate A2/Q1 policy for the project; a future ADR can formalize it. Adding any
further license still requires review.
