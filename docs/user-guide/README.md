# SolisCode WebUI user guide

This guide is for **developers building an admin or trading UI on SolisCode WebUI** who want to feed it their own data through a data-source plugin, describe their tables, panels and commands in an application definition, and run the server and the browser shell. It assumes you know Java and Maven, and enough of JSON, npm and a browser's developer tools to build the shell and read what it reports. You need TypeScript only to write a panel pack.

> It describes `main`. The newest release is 0.1.3; [Upgrading](upgrading.md) says what changed.

> The guide is being written. Getting started is complete; the how-to guides, the reference, the concepts and the other pages land with #376 to #379, the developer guide with #380 to #383, and the pages they link to do not exist until then. Meanwhile, [Using this framework from another project](../consuming/README.md) covers writing a plugin, describing your UI and deploying, and [the design documents](../design/README.md) cover the rest.

## How this guide is organised

The guide follows the [Diátaxis](https://diataxis.fr/) framework. Each part answers a different kind of question:

| Part | Use it when you want to… | Style |
|---|---|---|
| [Getting started](getting-started/installation.md) | **learn** by doing | Guided lessons, start to finish |
| [How-to guides](how-to/README.md) | **do** a specific task | Recipes for one goal each |
| [Reference](reference/configuration.md) | **look up** exact details | Complete, short, structured |
| [Concepts](concepts/README.md) | **understand** how and why | Discussion and background |

## Contents

### Getting started
1. [Installation](getting-started/installation.md): the Maven artifacts, the npm packages and the browser shell
2. [First steps](getting-started/first-steps.md): a data-source plugin feeding a streaming table
3. [Next steps](getting-started/next-steps.md)

### How-to guides
See the [how-to index](how-to/README.md).

### Reference
- [Configuration](reference/configuration.md)
- [Command-line interface](reference/cli.md)
- [API reference](reference/api.md) (the Javadoc, and the TypeScript packages)
- [Error messages](reference/errors.md)
- [The protocol](../design/system/08-protocol.md) and [the metadata schema](../design/system/07-metadata-schema.md), in the design documents

### Concepts
See the [concepts index](concepts/README.md).

### Other
- [Troubleshooting and FAQ](troubleshooting.md)
- [Upgrading](upgrading.md)
- [Glossary](glossary.md)

## See also

- [Documentation home](../README.md)
- [Developer guide](../developer-guide/README.md)
