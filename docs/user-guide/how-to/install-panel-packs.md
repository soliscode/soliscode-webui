# How to install panel packs

**Goal:** the UI server serves a panel pack, such as the finance pack's `finance.candlestick`, or your own, so that your application definition can use its view types.

A pack is **installed on the UI server**, never compiled into the browser shell ([ADR-0046](../../design/decisions/adr-0046-finance-pack-deployed-separately.md)). The server reads its packs directory when it starts and serves it at `/packs`. The shell loads each pack from there the first time one of its panels opens.

## Before you start

- SolisCode WebUI 0.1.3 or later. Install packs from the **same release** as the UI server.
- The release's Maven repository or npm registry ([Installation](../getting-started/installation.md), steps 2 and 4)

## Steps

1. Get each pack into a directory named by the pack's id, under one packs directory. Choose Maven or npm.

   **From Maven.** Each pack is `com.soliscode.webui:webui-pack-<id>:0.1.N:zip`, and `webui-bom` manages it. Copy [`pack-install/pom.xml`](pack-install/pom.xml), keep one `<dependency>` per pack you install, and run:

   ```sh
   rm -rf /opt/webui/packs/finance
   mvn -f pack-install/pom.xml -Dwebui.version=0.1.3 dependency:unpack-dependencies \
       -DincludeTypes=zip -DoutputDirectory=/opt/webui/packs -DoverWriteReleases=true
   ```

   Add `-Dwebui.release.repo=<url>` when your releases are not in the local default repository, `~/.soliscode/maven-repo`.

   > **Note:** the command depends on two details. `dependency:unpack -Dartifact=…` is not a substitute: that goal has no `remoteRepositories` parameter, so it ignores your repository. And `-DoverWriteReleases=true` (this goal's spelling; `mdep.overWriteReleases` belongs to `unpack`) makes a second run of the same version unpack again. Without it, the plugin's markers skip the unpack and, after the `rm -rf`, leave an empty directory.

   **From npm.** The package `@soliscode/pack-<id>` has no code to import: its `dist/` is the install directory.

   ```sh
   npm install @soliscode/pack-finance@0.1.3
   rm -rf /opt/webui/packs/finance && mkdir -p /opt/webui/packs/finance
   cp -R node_modules/@soliscode/pack-finance/dist/. /opt/webui/packs/finance/
   ```

   Both give the same files: `pack.json`, `pack-index.json` and the pack's module.

2. Start, or restart, the UI server with the packs directory:

   ```sh
   java -jar webui-monolith-app-0.1.3.jar --webui.packs.dir=/opt/webui/packs \
       --webui.metadata.bundled=file:/etc/myapp/app.json
   ```

   or set `WEBUI_PACKS_DIR=/opt/webui/packs`. An application that uses a pack cannot be the server's bundled definition, which is checked at boot against whatever is installed: ship it as a file beside the packs directory, as here.

3. If a reverse proxy sits in front of the server, route `/packs/` to the UI server too ([doc 11](../../design/system/11-deployment-and-operations.md)).

## Check that it worked

Ask the server for its pack index:

```sh
curl -s http://localhost:8080/packs/index.json
```

Each pack you installed is in its `operator` list, with a `bundle` and no `problem`:

```text
{"operator":[{"declaration":{"id":"finance","version":"1.1.0","contract":2, ... },"bundle":"/packs/finance/finance-DpwoWW0Q.js", ...
```

The release runs this same Maven command against every release before it publishes it, twice, and then this same check (`tools/release/pack-install-check.sh`).

## Troubleshooting

| Symptom | Fix |
|---|---|
| Publish refuses a view type such as `finance.candlestick` | The server has not installed that pack: check the directory is named by the pack's id and holds `pack.json`, then restart. |
| The pack's entry has a `problem` | The server found the directory but cannot serve the pack: the `problem` says why. |
| The panel says `The panel pack index is unavailable (check the /packs route).` | The shell cannot reach `/packs/index.json`: route `/packs/` to the UI server in your proxy. |
| The packs directory is empty after a second install | `-DoverWriteReleases=true` is missing from the command. |

## See also

- [ADR-0046](../../design/decisions/adr-0046-finance-pack-deployed-separately.md): why packs are installed on the server
- [How to write a panel pack](write-a-panel-pack.md)
- [How to write an application definition](write-an-application-definition.md)
