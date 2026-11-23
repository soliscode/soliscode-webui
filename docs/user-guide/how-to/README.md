# How-to guides

These guides assume you have finished [First steps](../getting-started/first-steps.md) and want to do a specific task. Each was checked by doing it against release 0.1.3.

## Feed it your data

- [How to write a data-source plugin](write-a-data-source-plugin.md): a pull or a push source, its threading, its parameters, its packaging and the test kit
- [How to deploy a plugin](deploy-a-plugin.md): the plugins directory, and when a source starts

## Describe and extend the UI

- [How to write an application definition](write-an-application-definition.md): the schema in your editor, `sourceOptions`, and shipping the definition without rebuilding the server
- [How to add a command and its form](add-a-command-and-its-form.md): a command your plugin carries out, and the form that sends it
- [How to install panel packs](install-panel-packs.md), such as the finance pack's candlestick chart and order book, from Maven or npm
- [How to write a panel pack](write-a-panel-pack.md): a view type of your own, from the pack template

## Secure it

- [How to configure sign-in](configure-sign-in.md): your OpenID Connect provider, the shell and the server, and roles

## Before you plan a deployment

**Run one UI server, with your plugins in it, reaching out to your services.** That is the shape that works, and it is what `webui-monolith-app` is. The framework also defines a split, a UI tier and a separate adapter tier over Kafka, but don't plan around it: `webui-monolith-app` has no Kafka dependency and always uses an in-process transport, so there is no Kafka UI server today (#205).

Other gaps to plan around:

| Gap | Issue |
|---|---|
| No release is on Maven Central or npmjs yet | #284, #285 |
| The plugin threading rule is not enforced, and partly incoherent | #207, [ADR-0036](../../design/decisions/adr-0036-plugin-threading-and-embedded-libraries.md) |
| No distributed topology: one UI server | #205 |

## Can't find your task?

Check [Troubleshooting and FAQ](../troubleshooting.md), or ask in an [issue](https://gitlab.com/soliscode/soliscode-webui/-/issues).

## See also

- [Concepts](../concepts/README.md)
- [API reference](../reference/api.md)
