# How to add a command and its form

**Goal:** a command your plugin carries out, and a form panel that sends it: the user fills in the form, the plugin acts, and the form shows the outcome.

A **command** is declared in the application definition: its id, its parameters and the data source that runs it. The browser sends it to the server, which checks the user's roles and the parameters against the declaration and passes it to that source's plugin. A **form** view names a command and draws one input for each parameter. This page builds a `Restart` command on the pull plugin of [First steps](../getting-started/first-steps.md).

## Before you start

- SolisCode WebUI 0.1.3 or later
- The plugin and the `app.json` of [First steps](../getting-started/first-steps.md), or a plugin of your own from the template ([How to write a data-source plugin](write-a-data-source-plugin.md)) whose data source has `"adapterGroup": "monolith"` ([How to deploy a plugin](deploy-a-plugin.md)). The code below is for First steps' `AdminServicePlugin.java`.

## Steps

1. Declare the `COMMAND` capability in your plugin's descriptor:

   ```java
   return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), SPI_VERSION,
           Set.of(Capability.SNAPSHOT, Capability.COMMAND), Set.of(), null, Set.of("venue"), Set.of());
   ```

   Without it, the server rejects every command for the source: `source '…' does not support commands`.

2. Keep a start time per service, so that restarting one resets only its uptime. Replace the field you added in First steps, `private final long startedAt = System.currentTimeMillis();`, with:

   ```java
       private final Map<String, Long> startedAt = new ConcurrentHashMap<>();
   ```

   and, in `snapshot`, replace the lines before `rows.put(` with:

   ```java
           final long now = System.currentTimeMillis();
           final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
           for (final String name : new String[] {"orders", "pricing", "risk"}) {
               final long uptime = (now - startedAt.computeIfAbsent(name, n -> now)) / 1000;
   ```

3. Implement `execute`. End every call with exactly one `result` or `reject`:

   ```java
   @Override
   public void execute(final CommandRequest command, final CommandCallback callback) {
       final String service = command.params().getString("service");
       if ("risk".equals(service)) {
           callback.reject("NOT_ALLOWED", "risk cannot be restarted from here",
                   List.of(new FieldError("service", "the risk team restarts risk")));
           return;
       }
       startedAt.put(service, System.currentTimeMillis());
       callback.result(FieldMap.builder().string("service", service).build());
   }
   ```

   - `result(payload)` says the command's **effect is now visible** to anyone who reads the data. Call it when the effect lands, not when the work starts: the tables the command `refreshes` (step 5) are read again the moment it arrives.
   - `reject(code, message, fieldErrors)`: `code` is a stable reason, `message` is shown to the user, and each `FieldError` is shown under the input of the parameter it names.
   - `ack()` is optional: it tells the user the command was accepted, before its outcome.
   - A throw from `execute` reaches the user as `command execution failed`. Reject instead.

   > **Note:** the server checks every parameter the command **declares** before it calls `execute`. A parameter id the command does not declare reaches your plugin unchecked (#367). Read only the parameters you declared, and ignore the rest.

   Add the imports: `java.util.List`, `java.util.concurrent.ConcurrentHashMap`, and `CommandCallback`, `CommandRequest` and `FieldError` from `com.soliscode.webui.datasource.spi`.

4. Turn on the test kit's command case: in your plugin's kit subclass, `AdminServicePluginTckTest.java`, return a command it can run.

   ```java
   @Override
   protected CommandRequest commandRequest() {
       return new CommandRequest("cmd.restart", UUID.randomUUID(),
               FieldMap.builder().string("service", "orders").build(), Map.of(), Duration.ofSeconds(5));
   }
   ```

   with the imports `java.time.Duration`, `java.util.UUID`, `com.soliscode.webui.common.field.FieldMap` and `com.soliscode.webui.datasource.spi.CommandRequest`. The kit then checks that `execute` makes exactly one terminal call before the deadline. Without the override, the case is skipped.

5. Declare the command in the application definition:

   ```json
   "commands": [
     {
       "id": "cmd.restart",
       "title": "Restart",
       "source": "admin",
       "timeoutMs": 5000,
       "unknownOutcomeGuidance": "Check the service's uptime before restarting it again.",
       "refreshes": ["services"],
       "params": [
         { "id": "service", "title": "Service", "type": "enum", "required": true,
           "values": ["orders", "pricing", "risk"] }
       ]
     }
   ]
   ```

   - `source` is the data source whose plugin runs the command, and it must have an `adapterGroup`.
   - `unknownOutcomeGuidance` is required: the form shows it when no outcome arrives within `timeoutMs`, because the command may or may not have taken effect. Say what the user should check before trying again.
   - A parameter's `type` is one of `string`, `decimal`, `int64`, `float64`, `bool`, `timestamp`, `enum` (with `values`) or `list` (with `items`). Numeric parameters take `minimum` and `maximum`. The `title` labels the input.
   - `refreshes` (from `metadataVersion` 1.29) names tables to read again when the command's result arrives. Each must be a `"mode": "snapshot"` source table whose source is in the command's adapter group, named once.
   - `requiredRoles` limits the command to users holding one of the roles; others are refused with `not permitted`. Omitted, any signed-in user may send it. Roles come from sign-in ([How to configure sign-in](configure-sign-in.md)).

   [Doc 07](../../design/system/07-metadata-schema.md) has the rest, including `defaultsFromServer`, which fills the form from the plugin when it opens.

6. Add a panel with a form view that names the command, and open it in the workspace:

   ```json
   "panels": [
     { "id": "panel.services", "title": "Services",
       "view": { "id": "services", "type": "table", "table": "services" } },
     { "id": "panel.restart", "title": "Restart a service",
       "view": { "id": "restart", "type": "form", "command": "cmd.restart" } }
   ],
   "defaultWorkspace": { "panels": ["panel.services", "panel.restart"] }
   ```

   In 0.1.3, the form draws one input per parameter, in the order they are declared, and a submit button titled with the command's `title`. (Sections, columns and a form that edits a table's row come with `metadataVersion` 1.34, after 0.1.3: see doc 07.)

7. Build the plugin (`mvn -B -Dwebui.version=0.1.3 verify`), copy its `-plugin` jar into the plugins directory, and restart the server.

## Check that it worked

The kit's run skips one case fewer for the plugin than without step 4: for First steps' plugin, `Skipped: 13` instead of 14.

In the shell, the **Restart a service** panel shows a **Service** list and a **Restart** button, which stays disabled until the required field is filled. Then:

- choose `risk` and press **Restart**: the input shows `the risk team restarts risk`, and the form shows `risk cannot be restarted from here`;
- choose `orders` and press **Restart**: the form shows `Done.`, and in **Services** the `orders` row's uptime drops back to a second or two, while the others keep counting.

  In 0.1.3, the earlier error under the input stays on screen after the success (#392).

## Troubleshooting

| Symptom | Fix |
|---|---|
| The server refuses to start: `command requires 'unknownOutcomeGuidance'` | Add `unknownOutcomeGuidance` to the command. |
| The server refuses to start: `command 'cmd.restart' source 'admin' has no adapterGroup` | Give the source `"adapterGroup": "monolith"`. |
| The server refuses to start: `unknown command: cmd.nope` | The form's `command` must be a command id the definition declares. |
| The form shows `source '…' does not support commands` | Declare `Capability.COMMAND` (step 1). |
| The form shows `not permitted` | The user holds none of the command's `requiredRoles`. |
| The form shows the `unknownOutcomeGuidance` text, then `This command is not retried automatically.` | No outcome arrived within `timeoutMs`. The plugin must call `result` or `reject` on every path. |
| The form shows `command execution failed` | `execute` threw. The server log has the exception. |

## See also

- [Doc 07, the metadata schema](../../design/system/07-metadata-schema.md): commands and the form view
- [The plugin interface](../../design/components/backend/plugin-spi.md), and the Javadoc of `CommandCallback`
- [How to configure sign-in](configure-sign-in.md), for the roles a command can require
