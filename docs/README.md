# SolisCode WebUI documentation

## I want to…

| Goal | Go to |
|---|---|
| Try SolisCode WebUI for the first time | [Getting started](user-guide/getting-started/installation.md) |
| Depend on a release from my own project | [Installation](user-guide/getting-started/installation.md) |
| Do a specific task | [How-to guides](user-guide/how-to/README.md) |
| Look up a setting or an error | [Reference](user-guide/reference/configuration.md) |
| Understand how it works and why | [Concepts](user-guide/concepts/README.md) |
| Look up a Java class or a method | The Javadoc, built with `mvn -B site` into `target/site/en/apidocs/` (below) |
| Move to a newer release | [Upgrading](user-guide/upgrading.md) |
| Build from source or contribute | [Developer guide](developer-guide/README.md) |
| Read why the framework is built the way it is | [Design documents](design/README.md) |

## Guides

- **[User guide](user-guide/README.md):** using and configuring SolisCode WebUI, on the server and in the browser
- **[Developer guide](developer-guide/README.md):** building, the code layout, contributing and maintaining

## Which version these pages describe

These pages describe `main`, the next release.

The Javadoc of the public API will be at [soliscode.github.io/soliscode-webui](https://soliscode.github.io/soliscode-webui/), from the first release after 0.1.3 whose Javadoc is published. Until then, each release's Javadoc jars carry it, and `mvn -B site` builds it from a checkout: each module's into its own `target/site/en/apidocs/`, and those of the public API (`webui-common`, `webui-datasource-spi`, `webui-datasource-tck`) together into the root's.

The pages as they were at a release are in the repository at its tag, `v<version>`. What changed in each release is in [RELEASES.md](../RELEASES.md).

## See also

- [README](../README.md)
- [Contributing](../CONTRIBUTING.md)
