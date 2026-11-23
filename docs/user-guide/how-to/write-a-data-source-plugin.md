# How to write a data-source plugin

**Goal:** a plugin jar of your own that passes the data-source test kit and that the UI server can load.

## Before you start

- SolisCode WebUI 0.1.3 or later, with the release's Maven repository set up ([Installation](../getting-started/installation.md), step 2)
- The release's source, for the plugin template: the `webui-src` checkout of [Installation](../getting-started/installation.md), step 5
- [First steps](../getting-started/first-steps.md) done, or the same ground: it builds the template's pull plugin and runs it

## Steps

1. Copy the plugin template and rename it. It is a standalone Maven project with no parent POM: your project inherits nothing from webui.

   ```sh
   cp -R webui-src/tools/plugin-template my-plugin
   ```

   Rename the group and artifact in `pom.xml` and the `com.example.webuiplugin` package, and the class names in `src/main/resources/META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin`, which an IDE's rename can leave behind. Keep the shade configuration, the test-kit subclasses and `PluginPackagingIT`. The [template's README](../../../tools/plugin-template/README.md) says what each file is for.

2. Choose the shape of your source, and start from that example plugin:

   | Your data | Shape | You implement | Start from |
   |---|---|---|---|
   | behind a request/response API (REST, RPC, a query) | **pull** | `snapshot(TableSpec, SnapshotRequest)` | `AdminServicePlugin` |
   | arriving on a socket or a feed | **push** | `subscribe(TableSpec, SubscriptionRequest, SubscriptionListener)` | `FixMarketDataPlugin` |

   A pull source keeps no timer, no prior state and no diff: the server asks it again on the table's `refreshMs` (a `"mode": "snapshot"` table), diffs the answer against the rows it holds and sends only the changes. Prefer pull whenever the data can be fetched. `webui-plugin-rest` in the source is a working REST-backed source; it answers ad-hoc queries (`QUERY`, `COMMAND`) rather than a streaming table, so read it for the HTTP client's lifecycle (built in `start()`, not `init`), not for the table shape.

3. Run your work on the server's scheduler. [The plugin interface](../../design/components/backend/plugin-spi.md) says a plugin creates no threads of its own. That rule is not enforced yet and a bundled plugin breaks it ([ADR-0036](../../design/decisions/adr-0036-plugin-threading-and-embedded-libraries.md), Proposed). What the server relies on is that `stop()` returns promptly, that delivery stops and never resumes, and that you can end what you started. So:

   - **Prefer a polled duty cycle on `ctx.scheduler()`**: a `poll(n)` API, a `select` loop, a drain. `ctx.scheduler()::execute` is an `Executor`, so a library that takes one needs nothing more.
   - **If your services already own the session** (a FIX engine, a market connection), read its state from them instead of opening a second one. That usually turns a push source into a pull source.
   - **If a library owns its threads**, own its lifecycle: acquire in `start`, release in `stop`, stop delivering before `stop()` returns, and stay answerable afterwards. `health()`, `refuseScope()` and `scopeReleased()` can be called during or after `stop()`, so don't null a handle and then throw from one of them.

   > **Note:** `stop()` can be interrupted mid-shutdown today: it runs on the source's own scheduler, which the server then shuts down without waiting. ADR-0036's first slice fixes that.

4. Treat params as untrusted input. If a table declares params, the browser supplies their values and they reach your plugin.

   - Confine a param that selects a resource (a path, a URL, a table name, a query fragment) against what you serve, **on every read**, not once when the subscription is accepted.
   - A param whose value decides what the user is entitled to must come from the session: declare it `"provenance": "principal"`, and the server refuses a value from the browser.
   - If you override `refuseScope`, return **the same reason for every refusal**, whatever its cause. A message that tells "you may not read that" from "that does not exist" reveals what the caller may not see. Log the detail instead. The test kit checks that two different refusals are equal. `refuseScope` gives the user a reason instead of an empty table; it is advisory and never the access check.

5. Keep the packaging contract. The server refuses a jar that breaks any of these when it loads it:

   - the manifest's `SolisCode-SPI-Version` **equals** your `descriptor().spiVersion()`;
   - your SPI version is loadable on the server's: the same major, and the server's minor at least yours;
   - a `META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin` entry names your class;
   - your class has a public no-argument constructor.

   The SPI and `webui-common` are left out of the shaded jar: your plugin links the server's copies. The template's `PluginPackagingIT` runs the server's real `PluginDiscovery` over the built jar, which checks all four and the classloader isolation at once. Keep it.

6. Subclass the test kit for each plugin, as the template does. The kit is `webui-datasource-tck`, and it brings JUnit with it:

   ```xml
   <dependency>
     <groupId>com.soliscode.webui</groupId>
     <artifactId>webui-datasource-tck</artifactId>
     <version>${webui.version}</version>
     <scope>test</scope>
   </dependency>
   ```

   > **Note:** keep `<scope>test</scope>`. The kit is a plain jar, so without it Maven puts the kit and JUnit on your production classpath. If you pin a JUnit of your own, yours wins; 5.9 or later works.

   Your subclass extends `AbstractDataSourcePluginTck`. The kit pins what the server relies on and cannot check on each call: that starting and stopping twice is harmless, that updates for a key arrive in order, that a failure stays contained, and that delivery stops after `stop()` and does not resume (it lets an in-flight run finish first). If your source takes params, override `scopeParams()` with a scope it serves: the kit then subscribes and snapshots with that scope, the way the server does, and checks that every row it gets back belongs to it. If it is a pull source, also override `providesSnapshot()` to return `true`, or the kit runs none of its snapshot cases. [The test kit's rules](#the-test-kit-fails) below say what each failure means.

7. Build it:

   ```sh
   cd my-plugin
   mvn -B -Dwebui.version=0.1.3 verify
   ```

## Check that it worked

The build runs the kit over every plugin, then the server's discovery over the jar. For the template's two plugins it prints:

```text
[WARNING] Tests run: 17, Failures: 0, Errors: 0, Skipped: 8, Time elapsed: 4.390 s -- in com.example.webuiplugin.FixMarketDataPluginTckTest
[WARNING] Tests run: 17, Failures: 0, Errors: 0, Skipped: 14, Time elapsed: 0.014 s -- in com.example.webuiplugin.AdminServicePluginTckTest
INFO: discovered plugin example.admin 1.0.0 serving data (SPI 0.5.0) from plugin.jar
INFO: discovered plugin example.fix 1.0.0 serving data (SPI 0.5.0) from plugin.jar
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

Your plugin's id must appear in a `discovered plugin` line, and your jar is `target/<artifactId>-<version>-plugin.jar`. **Read the skipped count, not just the colour**: most of the kit's cases need the `SUBSCRIBE` capability, so a pull source runs 3 of the 17 and skips 14. Green with nearly everything skipped has tested almost nothing.

Then [deploy the plugin](deploy-a-plugin.md).

## Troubleshooting

### The test kit fails

| Symptom | Fix |
|---|---|
| A `...BelongToTheScopeAskedFor` case fails | Every row must carry every param column, with the value the scope asked for. The server drops a row that doesn't, so the panel would be empty. These cases also need at least one row: an empty scope fails rather than passing having checked nothing. |
| A clear from a scoped subscription is dropped with a warning | `onClear()` is for unscoped tables only: it carries no scope, so it would reset every other scope's subscribers. Retract rows with `onDelete`, and delete only what your scope holds. |
| `scopeParams() must name a scope this plugin accepts, not one it refuses` | Your `refuseScope` refuses the scope you gave `scopeParams()`. Give it a scope the plugin serves. |
| A patch case fails | A patch for a key the server already holds for your scope may carry only what changed. A patch for a key nothing holds inserts a new row, so it must carry every param column, as an upsert does. Send the upsert before the patch. |
| `Tests run: 0` with `BUILD SUCCESS` | No test ran in the module, so the kit never ran. The template sets Surefire's `failIfNoTests` to `true`, which makes that a failure; keep it. It fires only when nothing in the module ran: one other test class of yours keeps it quiet, so read the counts. |
| The kit compiles but finds no tests | JUnit's engine is missing. Take it from the kit (the dependency above) or declare `junit-jupiter-engine` yourself. A subclass that inherits the whole suite names no JUnit type, so its compiling proves nothing. |

### The server refuses the jar

The refusal names the rule. Check the four rules of step 5; most often, the manifest's SPI version and the descriptor's disagree, since they live in two files.

## See also

- [The plugin template's README](../../../tools/plugin-template/README.md)
- [The plugin interface](../../design/components/backend/plugin-spi.md) and its Javadoc (attach the sources and Javadoc jars: [Installation](../getting-started/installation.md#the-javadoc))
- [ADR-0037](../../design/decisions/adr-0037-tck-ships-as-its-own-artifact.md): why the kit is its own jar and brings JUnit
- [How to deploy a plugin](deploy-a-plugin.md)
