# Next steps

Now that you have finished [First steps](first-steps.md), here is where to go next.

## Common next tasks

The [how-to guides](../how-to/README.md) give one task a page. Until they cover these, [Using this framework from another project](../../consuming/README.md) has them:

- [Write a plugin](../../consuming/README.md#3-write-a-plugin): a pull or a push source, its threading, its parameters, its packaging and the test kit
- [Describe your UI](../../consuming/README.md#4-describe-your-ui): the application definition, its JSON Schema in your editor, and shipping it without rebuilding the server
- [Deploy your plugin](../../consuming/README.md#5-deploy-your-plugin): the plugins directory, and when a source starts
- [Install panel packs](../../consuming/README.md#6-install-panel-packs), such as the finance pack's candlestick chart and order book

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
