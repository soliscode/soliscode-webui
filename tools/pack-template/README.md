# Panel pack template

A SolisCode **panel pack** with one view type, `example.list`. Copy this directory to start your own
(ADR-0045, `docs/design/decisions/adr-0045-panel-packs-and-metadata-only-panels.md`).

A pack adds view types an application can use **from metadata alone**: a view names the type, binds its
slots to a table's columns and sets its options. No client code is involved. The pack never sees a
connection or a column name. The shell subscribes, applies the binding and hands the panel its data by
slot.

## What is here

| file | what |
|---|---|
| `pack.json` | the declaration: id, version, contract, and each view type's data feed, slots, options and settings. The server validates applications against it; the shell feeds panels from it. |
| `src/index.ts` | the entry. Its **default export** is `definePack(...)`, with `id` and `version` equal to `pack.json`'s and one mount per view-type name. |
| `src/list.tsx` | the `list` mount. React UI goes through `ctx.render` (never `createRoot`), so antd follows the shell's theme, density and font. |
| `src/pack.test.tsx` | the kit (`assertPack`) and an example test driving the same fake context (`fakePanel`). |
| `vite.config.mjs` | `panelPack()`: builds ONE module that runs on the shell's React, antd and ECharts. |
| `vitest.config.mjs` | `panelPackTest()`: the kit's DOM, and the spy that fails a pack calling `createRoot`. |
| `package.json` `schema` script | the application-definition schema with this pack in it (`@soliscode/app-schema`), for application authors' editors. |

`verify.sh` and `verify/` are this repository's gate for the template. They are not part of a pack, so
do not copy them.

## Start a pack

1. Copy everything except `verify.sh` and `verify/`.
2. Set `@soliscode/panel-sdk` in `package.json` to the release you build against. Keep `react`,
   `react-dom` and `antd` at the shell's ranges for that release.
3. Choose an id (lower case, letters, digits and `-`) and use it in `pack.json`, `src/index.ts`,
   and every setting id you declare (`<id>.…`).
4. Run `pnpm install`, `pnpm typecheck`, `pnpm test` and `pnpm build`.

## The kit

`assertPack(await import('./index'), declaration)` checks the module against `pack.json` the way the
shell will. It then runs every declared view type on a fake context in three cases:
- every slot bound;
- only the required slots bound;
- every value absent.

In each case it mounts, renders, updates the data, switches the theme, hides and shows the panel,
renames its region, changes its settings and disposes it. It fails on anything the shell would refuse,
or would show as a problem in the panel:
- a throw from mount, a listener or dispose, or a frame callback;
- a render error;
- a `createRoot`;
- a problem reported while the data is valid.

The kit runs in jsdom, which has no layout or paint. It stubs the canvas, so ECharts calls run, but what
a panel *looks like* is a browser test's job.

## Install

Build with `pnpm build`, then copy `dist/` to `<webui.packs.dir>/example/`. The directory must be named
by the pack's id. The UI server reads it at boot and serves it from `/packs`, and every window loads it
at startup. A production reverse proxy must forward `/packs` (doc 11).

## Editor support for applications that use the pack

`pnpm schema` (after `pnpm build`) writes `dist/app-definition.schema.json`: the application-definition
schema with this pack's view types added beside the core types and the first-party packs. An application
author names it in their document's `"$schema"` and their editor completes the pack's slots and options
and flags a misspelt one, as publish would. A deployment with several operator packs composes one schema
from all of them: `soliscode-app-schema --pack <dir> --pack <dir> --out <file>` (`@soliscode/app-schema`).
