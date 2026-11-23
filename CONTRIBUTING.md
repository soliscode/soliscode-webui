# Contributing to SolisCode WebUI

Thank you for wanting to help. This page is a short entry point. The details are in the [Developer guide](docs/developer-guide/README.md).

## Ways to contribute

- Report a bug or ask for a feature in an [issue](https://gitlab.com/soliscode/soliscode-webui/-/issues). Say what you did, what you expected, and what happened, with the version you use.
- Improve the documentation. See [Documentation standards](docs/developer-guide/contributing/documentation.md).
- Fix a bug or build a feature. Open an issue first, so that the approach is agreed before you write code. How issues are labelled is in [Issue triage](docs/developer-guide/maintainers/triage.md).

## Your first merge request

1. Set up your environment: [Development environment](docs/developer-guide/getting-started/dev-environment.md). It covers both ends: the Java server (`server/`, Maven) and the TypeScript workspace (`client/`, pnpm).
2. Follow the [contribution workflow](docs/developer-guide/contributing/workflow.md). A significant design change is reviewed against the [design documents](docs/design/README.md) before it is built.
3. Make sure the full build passes: [Running tests](docs/developer-guide/getting-started/running-tests.md). Every gate is listed in [`tools/release/gates.list`](tools/release/gates.list).
4. Open a [merge request](https://gitlab.com/soliscode/soliscode-webui/-/merge_requests) from your fork, and fill in its template.

## Legal

> **Not open yet.** The CLA is a template awaiting a lawyer's review ([`CLA.md`](CLA.md)). Until that review is done, no contribution from anyone other than the copyright holder is merged. Issues and discussion are welcome now.

SolisCode WebUI is licensed under the [Apache License 2.0](LICENSE.txt). Every new Java file starts with the copyright header, which Checkstyle checks. TypeScript files carry no header. Every outside contribution needs a signed [SolisCode Individual Contributor License Agreement](CLA.md) before it is merged.

To sign it, add your row to the Signatures table in [`CLA-SIGNATURES.md`](CLA-SIGNATURES.md) in your first merge request. Commit that change on its own, from the email in your row, with the message `I have read and agree to the SolisCode Individual CLA, version 1.0.` If you cannot commit a signature, sign a copy of `CLA.md` and send it by email to evan.bergstrom@icloud.com, and the maintainer adds your row, marked `by email`. If you contribute for an employer, write to the same address first: there is no corporate agreement yet. [Commit conventions](docs/developer-guide/contributing/commit-conventions.md#the-cla) gives the details.

## Security problems

Don't describe a security problem in a public issue. [Open a new issue](https://gitlab.com/soliscode/soliscode-webui/-/issues/new) and mark it confidential, so that only project members can see it, or write to evan.bergstrom@icloud.com. [Security response](docs/developer-guide/maintainers/security.md) says how a report is handled.

## See also

- [Developer guide](docs/developer-guide/README.md)
- [Documentation home](docs/README.md)
