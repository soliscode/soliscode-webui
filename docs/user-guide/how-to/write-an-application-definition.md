# How to write an application definition

**Goal:** your own application definition, checked by your editor as you write it and loaded by the UI server without rebuilding it.

The UI is described by metadata, not code: its data sources, tables, panels, views, params, actions and commands come from one JSON document, the **application definition**. [First steps](../getting-started/first-steps.md) writes a small one; this page is about writing and shipping your own. Every field is in [doc 07, the metadata schema](../../design/system/07-metadata-schema.md).

## Before you start

- SolisCode WebUI 0.1.3 or later: the UI server jar, and the npm registry set up ([Installation](../getting-started/installation.md), step 4)
- If the definition uses a panel pack's view types, the packs installed ([How to install panel packs](install-panel-packs.md))

## Steps

1. Get the schema for your editor. `@soliscode/app-schema` carries the schema of the application definition, `dist/app-definition.schema.json`, for each release:

   ```sh
   npm install --save-dev @soliscode/app-schema@0.1.3
   ```

2. Name the schema in your document, and your editor completes and explains every section:

   ```json
   {
     "$schema": "./node_modules/@soliscode/app-schema/dist/app-definition.schema.json",
     "metadataVersion": "1.32"
   }
   ```

   Publish ignores the `"$schema"` key. You can map the schema to your files in the editor's settings instead, for example VS Code's `json.schemas`.

   > **Note:** if you use panel packs, the published schema is not enough: it covers the core view types only, and no pack is built in. Compose a schema from the `pack.json` of each pack you install, finance included, and name that one:
   >
   > ```sh
   > npx -p @soliscode/app-schema soliscode-app-schema --pack /opt/webui/packs/finance --out app-definition.schema.json
   > ```
   >
   > Repeat `--pack <dir>` for each pack.

3. If a table's plugin needs a topic or a query, give it in `sourceOptions`, the map the table's plugin reads (from `metadataVersion` 1.18): `topic` for `soliscode.kafka-consumer`, `query` for `soliscode.sql`. Both plugins refuse a table without theirs.

   ```json
   { "id": "table.book", "type": "source", "source": "src.md", "key": ["sym"],
     "sourceOptions": { "topic": "market.${VENUE_ID}.state.book" },
     "columns": [ { "id": "sym", "type": "string" } ] }
   ```

   `${...}` is filled from the server's environment, so one definition serves every environment. An unset variable becomes empty, and the server warns, naming the table and the key. Values must be JSON strings: `{ "maxPollRecords": 500 }` is a publish error, not converted. The server strips `sourceOptions` from the definition it sends the browser, so the browser never sees your topics or your SQL.

4. Start the server with your file:

   ```sh
   java -jar webui-monolith-app-0.1.3.jar --webui.metadata.bundled=file:/etc/myapp/app.json
   ```

   `webui.metadata.bundled` takes a `file:` path or a classpath resource. A bare path is a classpath resource, so the server's default is unchanged when you set nothing. A definition that uses a pack's view types must be a file: the bundled one is checked when the server starts, against whatever packs are installed.

## Check that it worked

The server logs where it loaded the definition from, and that it published it:

```text
INFO c.s.webui.monolith.MetadataService       : loaded metadata from file /etc/myapp/app.json
INFO c.s.webui.monolith.MetadataService       : metadata published: app=my-admin version=1.0.0 etag=W/"4f01dde2c68889c3"
```

## Troubleshooting

| Symptom | Fix |
|---|---|
| `missing metadata file: /etc/myapp/app.json (from webui.metadata.bundled=file:/etc/myapp/app.json)`, and the server exits | The file is not there. The server refuses to start on purpose: falling back to the bundled definition would leave a healthy-looking server showing someone else's UI. |
| Publish refuses a document the editor accepted | The schema is advisory: it checks only what publish checks at every metadata version, such as a pack view's `bind` and `config` and a setting default's type, and does not know metadata versions. **Publish is the authority**: its refusal names the field and the rule. The schema never flags a document that publish accepts, for a server with the packs it was built from. |
| Publish refuses a view type such as `finance.candlestick` | The pack is not installed on this server: [install it](install-panel-packs.md) and restart. |

## See also

- [Doc 07, the metadata schema](../../design/system/07-metadata-schema.md)
- [How to install panel packs](install-panel-packs.md)
- [How to add a command and its form](add-a-command-and-its-form.md)
