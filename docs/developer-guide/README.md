# SolisCode WebUI developer guide

This guide is for people who want to **build, change or contribute to** SolisCode WebUI, and for the maintainers who release it. If you only want to *use* SolisCode WebUI, see the [User guide](../user-guide/README.md).

The repository holds two ends and what they share:

- **the server** (`server/`): Java 25, a Maven build of many modules, `webui-*`;
- **the client** (`client/`): TypeScript, a pnpm and Turbo workspace of `@soliscode/*` packages, panel packs and apps;
- **what they share**: the SWP protocol (`protocol/swp/`), from which both ends generate code, and test cases that both ends run (`protocol/swp/vectors/`, `metadata/vectors/`).

The server builds on the SolisCode parent, `com.soliscode:soliscode-parent` 1.1.0, which gives it its gate plugins, most of its gates and some of its versions. The [parent's user guide](https://github.com/soliscode/soliscode-parent/blob/v1.1.0/docs/guide/README.md) describes them; this guide links to it rather than repeating it. The client's gates are webui's own.

> The guide is being written. Getting started is complete. The architecture pages land with #381, the contributing pages with #382, and the maintainers and troubleshooting pages with #383, and links to them lead nowhere until then. Meanwhile, the [design documents](../design/README.md), [`CLAUDE.md`](../../CLAUDE.md) and the rules for each area in [`.claude/rules/`](../../.claude/rules) cover the rest.

## Path for new contributors

```mermaid
flowchart LR
    A[Set up the environment] --> B[Build both ends]
    B --> C[Run the tests]
    C --> D[Read the architecture map]
    D --> E[Pick an issue]
    E --> F[Open a pull request]
```

1. [Set up your environment](getting-started/dev-environment.md)
2. [Build from source](getting-started/building.md)
3. [Run the tests](getting-started/running-tests.md)
4. [Read the architecture overview](architecture/overview.md)
5. Follow the [contribution workflow](contributing/workflow.md)

Contributions from outside are not merged yet: [Contributing](../../CONTRIBUTING.md#legal) says why.

## Contents

### Getting started
- [Development environment](getting-started/dev-environment.md)
- [Building](getting-started/building.md)
- [Running tests](getting-started/running-tests.md)

### Architecture
- [Overview](architecture/overview.md)
- [Code layout](architecture/code-layout.md)
- [Design documents](../design/README.md): the system specifications, the component specifications and the decisions (ADRs)

### Contributing
- [Workflow](contributing/workflow.md)
- [Coding standards](contributing/coding-standards.md)
- [Commit conventions](contributing/commit-conventions.md)
- [Testing standards](contributing/testing-standards.md)
- [Documentation standards](contributing/documentation.md)

### Maintainers
- [Release process](maintainers/release-process.md)
- [CI and the Javadoc site](maintainers/ci-cd.md)
- [Issue triage](maintainers/triage.md)
- [Security response](maintainers/security.md)

### Other
- [Troubleshooting the development environment](troubleshooting.md)

## Getting help

Ask in an [issue](https://github.com/soliscode/soliscode-webui/issues). There is no forum or chat.

## See also

- [Contributing](../../CONTRIBUTING.md)
- [Documentation home](../README.md)
