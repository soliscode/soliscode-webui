# How to deploy a plugin

**Goal:** the UI server loads your plugin jar and runs it as a data source of your application.

## Before you start

- SolisCode WebUI 0.1.3 or later: the UI server, `webui-monolith-app-0.1.3.jar` ([First steps](../getting-started/first-steps.md), step 4, fetches it)
- A plugin jar that passes the test kit ([How to write a data-source plugin](write-a-data-source-plugin.md))
- An application definition you can edit ([How to write an application definition](write-an-application-definition.md))

## Steps

1. Put the shaded `-plugin` jar in a directory of its own:

   ```sh
   mkdir -p /opt/webui/plugins
   cp my-plugin/target/example-webui-plugin-1.0.0-SNAPSHOT-plugin.jar /opt/webui/plugins/
   ```

   That is the template's jar; yours is `target/<artifactId>-<version>-plugin.jar`. The server loads every `*.jar` in the directory, not its subdirectories. The `-plugin` classifier is the build's convention, not a rule the server checks.

2. In your application definition, declare a data source that names your plugin id and the monolith's adapter group:

   ```json
   { "id": "admin", "plugin": "example.admin", "adapterGroup": "monolith", "config": { } }
   ```

   `plugin` is the id your plugin's descriptor declares, not its jar's name. Loading a plugin does not run it. A source starts only when the definition names its plugin **and** its group is `monolith`, the only group the UI server runs. A source with another group, or none, publishes and never starts. Until both are true the plugin is registered and idle, which is also how you stage one safely.

3. Start the server with the directory:

   ```sh
   java -jar webui-monolith-app-0.1.3.jar --webui.plugins.dir=/opt/webui/plugins \
       --webui.metadata.bundled=file:/etc/myapp/app.json
   ```

   or set `WEBUI_PLUGINS_DIR=/opt/webui/plugins`. The server reads the directory **once, when it starts**: to add, replace or remove a jar, restart it. Blank or unset means no discovery, and the server runs with only its built-in plugins.

## Check that it worked

Among the startup log lines, your plugin is discovered and your source started:

```text
INFO c.s.w.p.host.discovery.PluginDiscovery   : discovered plugin example.admin 1.0.0 serving data (SPI 0.5.0) from example-webui-plugin-1.0.0-SNAPSHOT-plugin.jar
INFO c.s.webui.monolith.SourceTableFeed       : source status for services: LIVE
INFO c.s.w.monolith.MetadataSourceReconciler  : reconciled sources for my-admin 1.0.0 (group=monolith): started=[admin] stopped=[] patched=[] restarted=[]
```

Your source's id is in `started=[...]`, and each of its tables reports `LIVE`.

## Troubleshooting

| Symptom | Fix |
|---|---|
| The server refuses to start, naming the plugins directory or a jar | A missing directory, an unreadable jar or a plugin id claimed twice refuses at boot, on purpose: a plugin you installed that never loaded is a configuration error. Fix what it names. |
| The server refuses to start: a plugin id is claimed by a discovered plugin and a bundled one | Discovered plugins are added to the ones built into the server, never replace them. Give your plugin another id. |
| `discovered plugin` appears, but the source is not in `started=[...]` | Check its `adapterGroup` first. When the source's plugin is on this server, the reconciler warns on each activation: `dataSource nogroup uses plugin example.fix, which this host has, but its adapterGroup is none and this host runs only group 'monolith': it will not start and serves no tables.` A source whose plugin is not on this server is skipped without a warning, since it may belong to another one. |
| A source moved into `monolith` by a republish starts, but its tables answer `UNKNOWN_TABLE` | The set of served tables is fixed when the server starts. Restart it. |
| A source is `started`, but a table shows an error | A plugin that fails to start only warns, since it is one source among many: read the warning for that source. |

## See also

- [The plugin interface](../../design/components/backend/plugin-spi.md): loading, isolation and the source's lifecycle
- [Deployment and operations](../../design/system/11-deployment-and-operations.md)
- [How to write a data-source plugin](write-a-data-source-plugin.md)
