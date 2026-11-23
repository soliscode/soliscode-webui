# How to write a panel pack

**Goal:** a panel pack of your own: a new view type that an application definition uses from metadata alone, built, tested by the pack kit and served by the UI server.

A pack adds view types. An application's view names the type, binds the type's slots to a table's columns and sets its options; it writes no browser code. The pack never sees a connection or a column name: the shell subscribes, applies the binding and hands the panel its data by slot ([ADR-0045](../../design/decisions/adr-0045-panel-packs-and-metadata-only-panels.md)).

## Before you start

- SolisCode WebUI 0.1.3 or later, with the npm registry set up ([Installation](../getting-started/installation.md), step 4), including the `minimumReleaseAgeExclude` entry
- The release's source, for the pack template: the `webui-src` checkout of [Installation](../getting-started/installation.md), step 5
- Node 24 or later and pnpm

## Steps

1. Copy the pack template, leaving out `verify.sh` and `verify/`. They are the repository's own check of the template, not part of a pack.

   ```sh
   mkdir my-pack
   (cd webui-src/tools/pack-template && tar cf - --exclude=verify.sh --exclude=verify .) | (cd my-pack && tar xf -)
   cd my-pack
   ```

   The [template's README](../../../tools/pack-template/README.md) says what each file is for.

2. In `package.json`, set `@soliscode/panel-sdk` and `@soliscode/app-schema` to the release you build against, `0.1.3`. Keep `react`, `react-dom` and `antd` at the template's ranges: they are the shell's, and the pack runs on the shell's copies.

   > **Note:** the template at a release tag can still name the release before it. Set the version even if it looks right.

3. Choose the pack's id: lower case, letters, digits and `-`. The template's is `example`. Replace it in `pack.json` (`"id"`), in `src/index.ts` (`id:`), in the test's lookup in `src/pack.test.tsx` (`viewTypeOf(declaration, 'example.list')` becomes `'<id>.list'`), and as the prefix of every setting id you declare (`<id>.…`). The test fails until its lookup names your id.

4. Declare each view type in `pack.json`: its data feed, its slots (with the column types each accepts), its options and its settings. The server checks applications against this declaration, and the shell feeds panels from it.

5. Write each view type's mount, as `src/list.tsx` does. The module's default export is `definePack(...)`, with the same `id` and `version` as `pack.json` and one mount per view-type name. Render React through `ctx.render`, never `createRoot`, so antd follows the shell's theme, density and font.

6. Install, check and test:

   ```sh
   pnpm install
   pnpm typecheck
   pnpm test
   ```

   `src/pack.test.tsx` runs the kit, `assertPack`, which checks the module against `pack.json` as the shell will. It then runs every view type on a fake context with every slot bound, with only the required slots bound, and with every value absent, and in each case mounts, renders, updates the data, switches the theme, hides and shows the panel, renames it, changes its settings and disposes it. It fails on a throw, a render error, a `createRoot`, or a problem reported while the data is valid.

   > **Note:** the kit runs in jsdom, which has no layout or paint. What a panel looks like is a browser test's job.

7. Build the pack and, for application authors' editors, the application-definition schema with your view types in it:

   ```sh
   pnpm build
   pnpm schema
   ```

8. Install `dist/` on the UI server, in a directory named by the pack's id, and restart the server. Set `PACK_ID` to your id:

   ```sh
   PACK_ID=example
   mkdir -p "/opt/webui/packs/$PACK_ID"
   cp -R dist/. "/opt/webui/packs/$PACK_ID/"
   java -jar webui-monolith-app-0.1.3.jar --webui.packs.dir=/opt/webui/packs
   ```

   The directory must be named by the id in `pack.json`: the server refuses to start otherwise (`an operator pack's directory must be named by its id`).

   [How to install panel packs](install-panel-packs.md) has the rest: the proxy route, and how an application that uses a pack is shipped.

## Check that it worked

`pnpm test` passes both of the template's tests:

```text
 Test Files  1 passed (1)
      Tests  2 passed (2)
```

`pnpm build` writes `dist/pack.json`, `dist/pack-index.json` and one module named by the id, such as `dist/example-FUjc7FVA.js` for the template. `pnpm schema` prints `soliscode-app-schema: wrote dist/app-definition.schema.json (the core view types and 1 pack(s))`.

With the server running, `curl -s http://localhost:8080/packs/index.json` lists your pack in `operator`, with its module as its `bundle` and a `problem` of `null`. For the template:

```text
{"operator":[{"declaration":{"id":"example", ... },"bundle":"/packs/example/example-FUjc7FVA.js","problem":null}, ...
```

## Troubleshooting

| Symptom | Fix |
|---|---|
| `pnpm install` refuses a `@soliscode/*` version as too new | Add the `minimumReleaseAgeExclude` entry of [Installation](../getting-started/installation.md), step 4. |
| The kit fails on `createRoot` | Render through `ctx.render`. |
| The kit fails on the `id` or `version` | `definePack(...)` and `pack.json` must agree. |

## See also

- [The pack template's README](../../../tools/pack-template/README.md)
- [ADR-0045](../../design/decisions/adr-0045-panel-packs-and-metadata-only-panels.md): packs and panels from metadata alone
- [How to install panel packs](install-panel-packs.md)
