# 15 — Open Questions and Risks

## Open questions

Decisions deliberately deferred, with the trigger that forces each.

| # | Question | Default until decided | Decide by |
|---|----------|----------------------|-----------|
| OQ1 | Does any target deployment require the auxiliary data-only socket (doc 08), or does one socket always suffice? | Single socket | After M7 load results |
| OQ2 | Adapter group leadership: is the simple bus-lease active/standby adequate, or is a coordination service needed at scale? | Bus lease | First production deployment with singleton sources |
| OQ3 | Snapshot service placement for very large tables: adapter-side cache vs bus compacted topics vs UI-server peer transfer | Adapter-side | M4, with measurements |
| OQ4 | CEL expression engine performance on the per-record path (derive/filter in virtual tables) — compile-to-MethodHandle needed? | Interpreted CEL with caching | M4 JMH benchmarks |
| OQ5 | Workspace multi-window restore UX given popup blockers: prompt-per-window vs one-click "restore all" via user gesture | Restore prompt listing windows | M3 usability pass |
| OQ6 | Decimal handling on the client (no native decimal in JS): string + format vs scaled int64 | Scaled int64 in Protobuf, string in JSON | M1 protocol freeze |
| OQ7 | Which OIDC providers beyond Keycloak to certify in CI (Entra ID, Okta, Auth0)? | Keycloak only | Before first external adopter |
| OQ8 | Audit retention/compliance defaults (duration, immutability requirements) — depends on adopting organization's regime | 90 days; deletion via partition drop (repository-and-audit.md) | Before production |
| OQ9 | Phase 3 view-plugin SDK loading: module federation vs import maps | — | Phase 3 design |
| OQ10 | GitLab repo bootstrap details (branch protection, MR rules, issue templates) | — | Design acceptance (next step per prompt) |

## Risk register

Scored Likelihood × Impact (H/M/L). Each has a mitigation owner milestone.

| # | Risk | L | I | Mitigation |
|---|------|---|---|------------|
| R1 | **Custom grid underestimates effort** — editing, trees, accessibility on a bespoke grid is a deep well | M | H | Grid is scoped in two versions (M1 read-only fast path, M6 full); TanStack carries the table model; fallback documented in ADR-0006 (re-evaluate AG Grid Community + custom tree layer) if M1 gate slips badly |
| R2 | **SLO infeasibility discovered late** (e.g. conflation cadence + bus lag eats the 150 ms budget) | M | H | M1 milestone gate measures the monolith path early; budget table in doc 03 makes each hop's overrun visible; peak SLOs have explicit relaxed bounds |
| R3 | **SharedWorker behavioral differences across browsers** (Safari lifecycle, worker eviction) | M | M | Leader-election fallback is a first-class path tested in CI on all three engines, not an afterthought (ADR-0005) |
| R4 | **View-engine memory blowup**: many UI servers × hot tables × per-subscription sort state | M | M | R3 budget metered (`view.engine.memory_bytes`); order-statistic structures shared per (table, sort) not per subscription; load model includes worst-case fan-in |
| R5 | **Solo-developer bus factor and review gap** | H | M | Doc-13 strategy: contracts, property tests, TCKs, and SLO gates act as the reviewer; ADR discipline for deviations |
| R6 | **Kafka operational weight** for small adopters | M | L | Monolith mode is a supported production topology for small deployments (ADR-0002); transport SPI keeps a lighter bus possible later |
| R7 | **Metadata expressiveness creep** — virtual tables grow toward a query engine | M | M | Operator set is closed per phase; anything beyond doc-06 operators requires an ADR; escape hatch is a plugin-computed source table |
| R8 | **AntD theming friction** with the two-axis token system or future AntD major versions | L | M | All framework components consume CSS variables; AntD is bridged at one seam (`@soliscode/theme`) and used only for chrome, not data components |
| R9 | **Protobuf/JSON dual encoding drift** | L | M | Single .proto source; shared test vectors run by both codecs (doc 13) |
| R10 | **Client memory creep across 4–8 windows** (multiple ECharts, Dockview trees) | M | M | R1 budget measured per Playwright/CDP in CI; panel stores are viewport-bounded by design; chart buffers downsampled |
| R11 | **License drift** in transitive deps (Q1) | M | L | CI license allowlist fails the build; A2 documents the copyleft policy |
| R12 | **Command UNKNOWN-outcome UX** confuses users during failover (no silent retry by design) | M | M | Explicit lifecycle states in forms engine; doc 11 failover table; user-visible guidance string per command from metadata |

## Standing assumptions to re-validate

- A4 browser floor (Safari 16.4) against actual user base before GA.
- A9 heavy-user sizing against the first real application's telemetry.
- Spring Boot 4 / Java 25 ecosystem maturity (virtual-thread pinning issues in drivers) during
  M1–M2; fallback is platform-thread pools at the affected seams.
