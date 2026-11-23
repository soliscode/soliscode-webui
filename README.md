# SolisCode WebUI

[![Licence: Apache-2.0](https://img.shields.io/badge/licence-Apache--2.0-blue)](LICENSE.txt)

**SolisCode WebUI** is a framework for teams building real-time, data-dense web UIs, such as trading front ends and operational dashboards. You describe the tables, panels, forms and commands in a JSON document, and it streams the data to the browser.

An excerpt of the [example market app](examples/market/README.md)'s document: one streaming table, and a panel that shows it.

```json
"tables": [{ "id": "prices", "type": "source", "source": "market-sim", "key": ["symbol"],
             "columns": [{ "id": "symbol", "type": "string" }, { "id": "price", "type": "decimal" }] }],
"panels": [{ "id": "panel.watchlist", "title": "Watchlist",
             "view": { "type": "table", "table": "prices",
                       "config": { "columns": [{ "ref": "symbol" }, { "ref": "price", "flashOnChange": true }] } } }]
```

## Why SolisCode WebUI?

- **An application from metadata, not code**: tables, panels, forms, commands, menus and settings come from one application definition. The server reads it at start (`webui.metadata.bundled`), so changing your UI takes a restart, not a rebuild of the browser client. A publish API for a running server is not built yet ([doc 07](docs/design/system/07-metadata-schema.md)).
- **Flow control at every hop**: subscription filtering, viewport windowing and keyed conflation reduce a fast source to the 10 to 30 updates a second a panel can draw, and commands go ahead of data ([doc 01](docs/design/system/01-executive-summary.md)).
- **Your data, through one plugin interface**: a data-source plugin is pull (a request/response API) or push (a feed), and a test kit (TCK) checks it against the contract ([using it from another project](docs/consuming/README.md#3-write-a-plugin)).
- **Panels you can add**: a panel pack adds panel types without rebuilding the browser client. The finance pack (candles, order book, depth chart, depth ladder, time and sales) is built on the same public contract ([ADR-0046](docs/design/decisions/adr-0046-finance-pack-deployed-separately.md)).
- **OSI-approved licences only**: the server's dependencies are checked by the licence gate, `mvn -P license-check verify` ([tools/license-check](tools/license-check/README.md)). The client's are not checked yet (#283).

**Not a good fit if** you need it in production today: it is before 1.0.0, it runs as one server with your plugins in-process (there is no distributed UI tier yet, #205), and its releases are not on Maven Central or npmjs yet (#284, #285).

## Installation

**You need:** Java 25 and Maven 3.9 or later, for the server; Node 24 or later and pnpm (through corepack), for the browser client; and [buf](https://buf.build) on your `PATH`, which generates the protocol code at build time. On macOS or Linux.

Releases are published to a Maven repository and an npm registry on the maintainer's machine for now, and no release is deployed to a public registry. [Using this framework from another project](docs/consuming/README.md#1-get-the-artifacts) says how to depend on a release, and how to build one from a checkout; the [Installation guide](docs/user-guide/getting-started/installation.md) will give the steps. Then import the BOM in your POM, and add the module you start with, such as the data-source interface:

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>com.soliscode.webui</groupId>
      <artifactId>webui-bom</artifactId>
      <version>0.1.3</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>

<dependencies>
  <dependency>
    <groupId>com.soliscode.webui</groupId>
    <artifactId>webui-datasource-spi</artifactId>
  </dependency>
</dependencies>
```

The browser packages are `@soliscode/*`, one version with the Maven artifacts.

## Quick start

From a clone of this repository, run the example market app: a trading desk built from one document and the finance pack, with simulated data.

```sh
bash tools/ci/install-soliscode-parent.sh
pnpm install
pnpm build
pnpm market
```

The first command builds the SolisCode parent POM that the server's build inherits, and installs it into your local Maven repository. You need it once for each parent version, since no SolisCode release is on a public Maven repository. `pnpm build` builds the browser packages the shell loads. `pnpm market` then builds the server and the finance pack, starts both halves, and prints:

```text
Market app: http://localhost:4174/shell.html (server :8080, packs <a scratch directory>)
```

Open that address. Ctrl-C stops both halves. To build the two ends yourself:

```sh
mvn verify                 # the server, with its gates (its container tests need Docker)
pnpm build                 # the browser client
```

Next: work through the [First steps tutorial](docs/user-guide/getting-started/first-steps.md).

## Documentation

| Guide | For |
|---|---|
| [User guide](docs/user-guide/README.md) | Installing, using and configuring SolisCode WebUI |
| [Using this framework from another project](docs/consuming/README.md) | Depending on a release, writing a plugin, describing your UI, deploying |
| [Developer guide](docs/developer-guide/README.md) | Building from source, how the code is laid out, contributing |
| [Design documents](docs/design/README.md) | The system specifications, component specifications and decisions (ADRs) |
| [Releases](RELEASES.md) | What changed in each release |

## Contributing

Start with [CONTRIBUTING.md](CONTRIBUTING.md). Every outside contribution needs a signed [contributor licence agreement](CLA.md).

## Getting help

- **Questions, bug reports and feature requests:** [open an issue](https://gitlab.com/soliscode/soliscode-webui/-/issues). There is no forum or chat.
- **Security problems:** don't describe them in a public issue. [Open a new issue](https://gitlab.com/soliscode/soliscode-webui/-/issues/new) and mark it confidential, so that only project members can see it, or write to evan.bergstrom@icloud.com.

## Licence

SolisCode WebUI is licensed under the [Apache License 2.0](LICENSE.txt) (`Apache-2.0`). See [NOTICE](NOTICE) for the copyright notice.

## See also

- [Documentation home](docs/README.md)
- [Upgrading](docs/user-guide/upgrading.md)
