# Next steps

Now that you have finished [First steps](first-steps.md), here is where to go next.

## Common next tasks

The [how-to guides](../how-to/README.md) give one task a page:

- [Write a data-source plugin](../how-to/write-a-data-source-plugin.md): a pull or a push source, its threading, its parameters, its packaging and the test kit
- [Write an application definition](../how-to/write-an-application-definition.md): its JSON Schema in your editor, and shipping it without rebuilding the server
- [Deploy a plugin](../how-to/deploy-a-plugin.md): the plugins directory, and when a source starts
- [Add a command and its form](../how-to/add-a-command-and-its-form.md)
- [Install panel packs](../how-to/install-panel-packs.md), such as the finance pack's candlestick chart and order book, or [write your own](../how-to/write-a-panel-pack.md)
- [Configure sign-in](../how-to/configure-sign-in.md) with your OpenID Connect provider

## Understand the fundamentals

The [concepts](../concepts/README.md) explain how SolisCode WebUI works and why. The design documents have the detail:

- [The metadata schema](../../design/system/07-metadata-schema.md): what an application definition can say
- [The protocol](../../design/system/08-protocol.md): how rows reach the browser, and how a fast source is slowed to what a panel can draw
- [The plugin interface](../../design/components/backend/plugin-spi.md): what a data source promises, and what the server does for it
- [Security](../../design/system/09-security.md): sign-in, roles and entitlements

## Go deeper

- [Configuration reference](../reference/configuration.md)
- [API reference](../reference/api.md)
- Examples: [`examples/market`](../../../examples/market), a trading desk built from one document and the finance pack, which `pnpm market` runs from a clone

## Get involved

- Ask a question or report a problem: [open an issue](https://gitlab.com/soliscode/soliscode-webui/-/issues)
- Contribute: [Developer guide](../../developer-guide/README.md)

## See also

- [User guide](../README.md)
- [Troubleshooting and FAQ](../troubleshooting.md)
