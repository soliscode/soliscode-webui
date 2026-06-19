# SolisCode WebUI

A metadata-driven framework for real-time financial web UIs: streaming tables, charts, forms,
and commands over a conflated WebSocket protocol (SWP), with a pluggable data-source backend.

- **Design**: [docs/design/](docs/design/README.md) — system docs, component specs, ADRs.
- **Plan**: [docs/design/system/14-implementation-plan.md](docs/design/system/14-implementation-plan.md)
  (milestones M0–M8; currently at M5 — commands and forms shipped, notifications in progress).
- **Layout**: [docs/design/system/12-monorepo-layout.md](docs/design/system/12-monorepo-layout.md).

## Build

Server (Java 25, Maven, [buf](https://buf.build) on PATH for protocol codegen):

```sh
mvn verify
```

Client (Node ≥ 24, pnpm via corepack):

```sh
pnpm install
pnpm build
```

License policy: all dependencies must be OSI-approved (CI-enforced; see
[tools/license-check](tools/license-check/README.md)).
