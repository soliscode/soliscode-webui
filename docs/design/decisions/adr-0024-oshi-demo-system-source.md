# ADR-0024: OSHI for host introspection in the demo-system application

**Status**: Accepted
**Date**: 2026-08-11

## Context

The framework needs a second bundled demo application with a concrete, non-financial feature
set to drive development: table panels over live data that isn't the market simulator, then
machine-performance graphs and pie charts that create real demand on the chart roadmap
([modules/demo-system-app](../modules/demo-system-app.md)). Host system information
(processes, CPU, memory, disks, network) is ideal demo data: universally available, visibly
live, zero external infrastructure. Reading it portably from a JVM requires a library;
[OSHI](https://github.com/oshi/oshi) (MIT) is the de-facto standard, built on JNA
(dual LGPL-2.1/Apache-2.0) — which means **native code loaded into the server JVM**, the
first such dependency in the server tree. Every prior third-party foundation choice carries
an ADR (0006, 0007, 0008, 0010, 0012, 0013); a native-code dependency plus a
host-introspection data model clears that bar.

## Decision

Adopt OSHI, confined as follows:

1. **One owning module**: only `server/webui-datasource-system` declares
   `com.github.oshi:oshi-core` (version pinned in the parent POM, not the published BOM).
   The module follows the plugin layering rule (depends on `webui-datasource-spi` +
   `webui-common` only) and the full plugin-module contract (TCK, `META-INF/services`,
   shaded `-plugin` jar, packaging IT).
2. **Mechanical guard**: a maven-enforcer `bannedDependencies` rule bans `com.github.oshi:*`
   and `net.java.dev.jna:*` repo-wide **in every scope but `test`**, overridden only in
   `webui-datasource-system` and `webui-monolith-app`.

   **Test scope is exempt** (#129, amended 2026-08-20). The original rule had no scope filter,
   which read as strictly safer and was not: Testcontainers pulls JNA at every version for its
   Docker transport, so the ban made all six Testcontainers-using modules unbuildable — a
   repo-root `mvn verify` could not go green — while protecting nothing, because a test-scope
   dependency is not in the product. The ban exists to keep native code out of *shipped
   artifacts*; that is the line it now draws. Note it is drawn *narrower* than the `license-check`
   profile's `<excludedScopes>test,provided</excludedScopes>`: only `test` is exempt here, because
   a `provided` dependency can still be on a classpath at runtime and is not safe to wave through.

   The narrowing is itself guarded: `tools/enforcer-selftest/selftest.sh` asserts that
   compile-scope OSHI/JNA is still rejected and test-scope accepted, so widening the exception
   back to all scopes — or flipping `ban-native-deps.skip` repo-wide — fails loudly instead of
   leaving a green build with the gate switched off.
3. **Bundled in the monolith only**: `webui-monolith-app` compiles the module in (like the
   market simulator) so the demo runs from one jar. Consequence accepted and recorded: the
   `webui-monolith` image (dev, CI, small deployments — ADR-0002) carries OSHI + JNA. The
   production two-tier assemblies (`webui-server-app`, `webui-adapter-app`) stay OSHI-free —
   the hard isolation boundary. Out-of-process use goes through `webui.plugins.dir` with the
   shaded jar.
4. **Lazy-native invariant**: the plugin's constructor, static initializers, and
   `descriptor()` reference no OSHI type (the preloaded registry instantiates plugin classes
   under every profile); OSHI loads only when the active metadata starts the source. The
   `demo-system` launch adds `--enable-native-access=ALL-UNNAMED` (Java 25 restricted native
   access); `dev`/`demo` launches need no flag.
5. **Demo-only exposure posture**: the **operative** subscribe-time control is
   `webui.rbac.tables.<table>` configuration (`ResourceAuthorizer`'s documented MVP bridge);
   `application-demo-system.yaml` ships it commented with guidance — dev accept-all
   principals carry no roles, so an active requirement would fail-closed the demo itself —
   and a real-IdP deployment uncomments it. The metadata `requiredRoles` field is declared
   as the forward-looking source of truth but is inert until the Metadata-Service RBAC
   bridge lands. Tables exclude command lines/paths/environment and are documented and
   tested only under the `dev` accept-all profile. No production use is endorsed by this
   decision.

## Consequences

- The framework gains a development-driving demo app at the cost of OSHI + JNA inside the
  monolith image; deployments that object remove one dependency or run the source
  out-of-process.
- The license allowlist gains the new deps' literal declared names — JNA's
  `LGPL-2.1-or-later` (dual-licensed with Apache-2.0) and OSHI's
  `SPDX-License-Identifier: MIT` — both OSI-approved. (Running the license profile also
  surfaced a pre-existing gap: H2's `EPL 1.0`/`MPL 2.0` spellings, fixed in the same slice.)
- The enforcer ban is the contagion stop: any module newly touching OSHI/JNA fails the build
  rather than spreading the native dependency silently.
- Future demo-system slices (CPU/memory tables, pie charts) extend the same module and
  inherit the same confinement; no new decision is needed until something wants OSHI outside
  the demo path — which reopens this ADR.
