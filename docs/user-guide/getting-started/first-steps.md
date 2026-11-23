# First steps

In this tutorial you write a data-source plugin that reports the state of three services, run the SolisCode WebUI server with it, and watch its rows stream into a table in the browser. It takes about **30 minutes**, most of it builds.

**You learn how to:**
- write a pull data source, which the server asks for its rows on a cadence;
- describe a table and a panel in an application definition;
- run the server with your plugin and your definition, and open the shell on it.

**Before you begin:** [install SolisCode WebUI](installation.md): the Maven repository in `~/.m2/settings.xml` (step 2) and the browser shell built from `v0.1.3` in a directory called `webui-src` (step 5). Work in the directory that holds `webui-src`.

If you [installed from source](installation.md#from-source) instead, `webui-src` is your checkout of `main`, and three steps change: in step 3, leave out `-Dwebui.version=0.1.3`; in step 4, copy `webui-src/server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar` into `server` instead of running `mvn dependency:copy`; and in step 6, start that jar.

## Step 1: Copy the plugin template

The release's source has a plugin template: a standalone Maven project that builds a plugin jar the server can load, with two example plugins and the test kit already set up. Copy it:

```sh
cp -R webui-src/tools/plugin-template my-plugin
cd my-plugin
```

You start from its pull plugin, `src/main/java/com/example/webuiplugin/AdminServicePlugin.java`. A pull plugin answers one question, "what are the rows now?", and the server asks it again at the table's cadence. Its plugin id is `example.admin`.

## Step 2: Return some rows

Open `AdminServicePlugin.java`. Under the line `private PluginContext ctx;`, add a field that records when the plugin was made:

```java
    private final long startedAt = System.currentTimeMillis();
```

Then replace the whole `snapshot` method with this one, which returns three services, keyed by name, with an uptime that grows and a status that changes:

```java
    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final long uptime = (System.currentTimeMillis() - startedAt) / 1000;
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        for (final String name : new String[] {"orders", "pricing", "risk"}) {
            rows.put(RecordKey.of(name), FieldMap.builder()
                    .string("name", name)
                    .string("status", "risk".equals(name) && uptime % 20 >= 10 ? "DEGRADED" : "UP")
                    .int64("uptimeSeconds", uptime)
                    .build());
        }

        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator = rows.entrySet().iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return iterator;
            }

            @Override
            public boolean truncated() {
                return false;
            }

            @Override
            public void close() {
            }
        };
    }
```

> **What just happened?** You return the whole table each time, and nothing else: no timer, no memory of the last answer. The server diffs each answer against the rows it holds, by key, and sends the browser only what changed. For the full story, see [the plugin interface's design](../../design/components/backend/plugin-spi.md).

## Step 3: Build the plugin

```sh
mvn -B -Dwebui.version=0.1.3 verify
```

The build resolves the release's interface and test kit, runs the test kit against both example plugins, and then runs the server's own plugin discovery over the jar it built. You should see:

```text
[WARNING] Tests run: 34, Failures: 0, Errors: 0, Skipped: 22
INFO: discovered plugin example.admin 1.0.0 serving data (SPI 0.5.0) from plugin.jar
INFO: discovered plugin example.fix 1.0.0 serving data (SPI 0.5.0) from plugin.jar
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

The skipped tests are the kit's cases for a push source, which a pull source does not run. The plugin is `target/example-webui-plugin-1.0.0-SNAPSHOT-plugin.jar`.

## Step 4: Get the server

Go back up, make a directory for the server, and put the plugin in a `plugins` directory inside it. Then fetch the UI server from the release repository:

```sh
cd ..
mkdir -p server/plugins
cp my-plugin/target/example-webui-plugin-1.0.0-SNAPSHOT-plugin.jar server/plugins/
cd server
mvn -B -q dependency:copy -Dartifact=com.soliscode.webui:webui-monolith-app:0.1.3 -DoutputDirectory=.
```

The directory now holds `plugins/` and `webui-monolith-app-0.1.3.jar`.

## Step 5: Describe the table and the panel

The browser draws what an application definition describes: its data sources, tables and panels. Save this as `server/app.json`:

```json
{
  "metadataVersion": "1.32",
  "app": { "id": "my-admin", "version": "1.0.0", "title": "My Admin" },
  "dataSources": [
    { "id": "admin", "plugin": "example.admin", "adapterGroup": "monolith", "config": {} }
  ],
  "tables": [
    {
      "id": "services",
      "type": "source",
      "source": "admin",
      "key": ["name"],
      "mode": "snapshot",
      "refreshMs": 1000,
      "columns": [
        { "id": "name", "type": "string" },
        { "id": "status", "type": "string" },
        { "id": "uptimeSeconds", "type": "int64" }
      ]
    }
  ],
  "panels": [
    {
      "id": "panel.services",
      "title": "Services",
      "view": { "id": "services", "type": "table", "table": "services" }
    }
  ],
  "defaultWorkspace": { "panels": ["panel.services"] }
}
```

The data source `admin` runs your plugin, `example.admin`, in the server's own group, `monolith`. The table `services` is fed by it: `"mode": "snapshot"` makes the server ask the plugin for its rows, every `refreshMs` milliseconds. The panel shows the table, and the workspace opens with that panel.

> **What just happened?** Without `"mode": "snapshot"`, the server expects the source to push rows as they change, and refuses `refreshMs` when it starts: `only a 'snapshot' table has a refresh cadence; a subscribe table is fed by its source as rows change`. For every field, see [doc 07, the metadata schema](../../design/system/07-metadata-schema.md).

## Step 6: Start the server

```sh
java -jar webui-monolith-app-0.1.3.jar --server.address=127.0.0.1 --spring.profiles.active=dev \
    --webui.plugins.dir=plugins --webui.metadata.bundled=file:app.json
```

The `dev` profile accepts every sign-in, so you need no identity provider; never use it outside your own machine. `--server.address=127.0.0.1` keeps it there: the server listens only on your own machine, not on its network interfaces. Among the log lines, you should see your plugin discovered, your definition published and your source started:

```text
INFO c.s.webui.monolith.MetadataService       : metadata published: app=my-admin version=1.0.0 etag=W/"716e35198e981736"
INFO c.s.w.p.host.discovery.PluginDiscovery   : discovered plugin example.admin 1.0.0 serving data (SPI 0.5.0) from example-webui-plugin-1.0.0-SNAPSHOT-plugin.jar
INFO c.s.webui.monolith.SourceTableFeed       : source status for services: LIVE
INFO c.s.w.monolith.MetadataSourceReconciler  : reconciled sources for my-admin 1.0.0 (group=monolith): started=[admin] stopped=[] patched=[] restarted=[]
INFO c.s.w.monolith.WebuiMonolithApplication  : Started WebuiMonolithApplication in 1.804 seconds (process running for 2.033)
```

Leave it running.

## Step 7: Open the table

In a second terminal, from the directory that holds `webui-src`, serve the shell you built:

```sh
cd webui-src/client/apps/demo
VITE_SWP_URL=ws://localhost:8080/swp pnpm preview
```

Open `http://localhost:4174/shell.html`. The status line says `connection: connected · auth: authenticated`, and the **Services** panel shows your three rows:

```text
Name      Status     Uptime Seconds
orders    UP         54
pricing   UP         54
risk      DEGRADED   54
```

Watch it: the uptime goes up every second, and the status of `risk` changes between `UP` and `DEGRADED` every ten seconds. Each change reached the browser as a change to one row, not as a new table.

To stop, press Ctrl-C in both terminals.

## Summary

You have written a data-source plugin, run the SolisCode WebUI server with it, and watched its rows stream into a table in the browser, with no browser code of your own. On the way you learned to:
- write a pull data source, which returns its whole table and leaves the diff to the server;
- describe a data source, a table and a panel in an application definition;
- run the server with your plugin and your definition, and open the shell on it.

The complete code for this tutorial is the plugin template at [`tools/plugin-template`](https://gitlab.com/soliscode/soliscode-webui/-/tree/v0.1.3/tools/plugin-template) at `v0.1.3`, with the field and the `snapshot` method of step 2, and the `app.json` of step 5.

## See also

- [Next steps](next-steps.md)
- [The plugin template's README](../../../tools/plugin-template/README.md), on the test kit and the push plugin
- [API reference](../reference/api.md)
