// The build preset for a panel pack loaded at startup from /packs (ADR-0045 D10, §S5; #275).
//
//   // vite.config.mjs in a pack
//   import { panelPack } from '@soliscode/panel-sdk/vite';
//   export default panelPack();
//
// A pack must run on the SHELL's React, antd, ECharts and SDK: one React (or hooks break), one antd
// (or its components ignore the shell's theme, density and font), one ECharts. The shell has no import
// map (CSP), so a pack cannot import them by bare name at runtime. Instead this preset turns every import
// of a shared module into a shim that reads the shell's registry (`globalThis.__SC_SHARED_MODULES__`,
// installed before any pack is imported) when the pack's module is evaluated.
//
// What it guarantees, failing the BUILD otherwise:
//   - nothing from a shared package is bundled: an import of a shared package outside the shared set
//     (react-dom/client — a pack must never createRoot —, react/jsx-dev-runtime, antd/es/…, a bare
//     `echarts`, any other echarts/… path) would silently ship a second copy;
//   - the output is ONE flat ES module, `<id>-<hash>.js`, beside `pack.json` and `pack-index.json`:
//     no CSS, no assets, no extra chunks — the server serves exactly those file kinds;
//   - `pack-index.json` names the bundle and the declaration version it was built from.
//
// Plain JS on purpose: a pack (and the e2e probe) uses it with no build step of the SDK's own.
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

/** The shared modules of contract 1. The shell's registry holds exactly these. */
export const SHARED_MODULES = Object.freeze([
  'react',
  'react/jsx-runtime',
  'react-dom',
  'antd',
  'echarts/core',
  'echarts/charts',
  'echarts/components',
  'echarts/renderers',
  '@soliscode/panel-sdk',
]);

/** The packages those modules come from: any OTHER import from one of these is a second copy. */
const SHARED_PACKAGES = new Set(['react', 'react-dom', 'antd', 'echarts', '@soliscode/panel-sdk']);

export const SHARED_MODULES_GLOBAL = '__SC_SHARED_MODULES__';

const VIRTUAL = '\0sc-shared:';
const IDENTIFIER = /^[A-Za-z_$][\w$]*$/;

/** `@scope/name/sub` → `@scope/name`; `name/sub` → `name`. */
function packageOf(id) {
  const parts = id.split('/');
  return id.startsWith('@') ? parts.slice(0, 2).join('/') : parts[0];
}

/**
 * The named exports of a shared module, as the pack's OWN install of it has them, read by importing it
 * in Node. A CJS module's names are its `module.exports` keys.
 */
async function exportNames(id, root, resolveWithVite) {
  let namespace;
  // Build-time Node imports of modules the PACK depends on, by resolved path: never page code.
  try {
    const path = createRequire(join(root, 'package.json')).resolve(id);
    // eslint-disable-next-line no-unsanitized/method -- build-time import of a resolved shared module
    namespace = await import(pathToFileURL(path).href);
  } catch {
    // An ESM-only package (the SDK exports only an `import` condition): resolve it as Vite does.
    const resolved = await resolveWithVite(id);
    if (resolved === undefined) {
      throw new Error(`@soliscode/panel-sdk/vite: cannot resolve '${id}' from ${root}`);
    }
    // eslint-disable-next-line no-unsanitized/method -- build-time import of a resolved shared module
    namespace = await import(pathToFileURL(resolved).href);
  }
  const names = new Set(Object.keys(namespace));
  const fallback = namespace.default;
  if (fallback !== null && typeof fallback === 'object') {
    for (const key of Object.keys(fallback)) {
      names.add(key);
    }
  }
  names.delete('default');
  return [...names].filter((n) => IDENTIFIER.test(n)).sort();
}

/**
 * The shim a shared import becomes. Its names come from the PACK's install of the module, its values
 * from the SHELL's copy at runtime. A name the shell's copy lacks (a pack built against a newer antd,
 * say) would otherwise be a silent `undefined` that fails later, deep in a render: the shim says so once,
 * naming them. Locals are `__sc_`-prefixed, which no shared module exports.
 */
export function sharedShim(id, names) {
  const lines = [
    `const __sc_registry = globalThis[${JSON.stringify(SHARED_MODULES_GLOBAL)}];`,
    `if (__sc_registry === undefined || !(${JSON.stringify(id)} in __sc_registry)) {`,
    `  throw new Error(${JSON.stringify(`the shell has not shared '${id}' with panel packs (is this a SolisCode shell implementing contract 1?)`)});`,
    '}',
    `const __sc_m = __sc_registry[${JSON.stringify(id)}];`,
    `const __sc_missing = ${JSON.stringify(names)}.filter((n) => !(n in __sc_m));`,
    'if (__sc_missing.length > 0) {',
    `  console.warn(${JSON.stringify(`[soliscode] a panel pack was built against a '${id}' with exports this shell's copy lacks (they read as undefined):`)}, __sc_missing.join(', '));`,
    '}',
    'export default (__sc_m.default !== undefined ? __sc_m.default : __sc_m);',
  ];
  for (const name of names) {
    lines.push(`export const ${name} = __sc_m[${JSON.stringify(name)}];`);
  }
  return lines.join('\n') + '\n';
}

/** The Vite plugin alone, for a pack that composes its own config. */
export function panelPackPlugin({ root = process.cwd() } = {}) {
  // eslint-disable-next-line security/detect-non-literal-fs-filename -- the pack's own pack.json, at build time
  const declaration = JSON.parse(readFileSync(join(root, 'pack.json'), 'utf8'));
  return {
    name: 'soliscode-panel-pack',
    enforce: 'pre',
    resolveId(source) {
      if (SHARED_MODULES.includes(source)) {
        return VIRTUAL + source;
      }
      if (!source.startsWith('.') && !source.startsWith('/') && !source.startsWith('\0')) {
        if (SHARED_PACKAGES.has(packageOf(source))) {
          this.error(
            `'${source}' is not a shared module of the panel contract: import one of ${SHARED_MODULES.join(', ')}. ` +
              'Bundling it would ship a second copy beside the shell’s (ADR-0045 D4/D10).'
          );
        }
      }
      return null;
    },
    async load(id) {
      if (!id.startsWith(VIRTUAL)) {
        return null;
      }
      const shared = id.slice(VIRTUAL.length);
      const names = await exportNames(shared, root, async (spec) => {
        const r = await this.resolve(spec, join(root, 'package.json'), { skipSelf: true });
        return r?.id;
      });
      return sharedShim(shared, names);
    },
    generateBundle(_options, bundle) {
      const entries = Object.values(bundle).filter((f) => f.type === 'chunk');
      const others = Object.values(bundle).filter(
        (f) => f.type === 'asset' && !f.fileName.endsWith('.map')
      );
      if (entries.length !== 1 || others.length > 0) {
        this.error(
          `a panel pack builds to ONE module and nothing else; this build emitted ${entries
            .map((c) => c.fileName)
            .concat(others.map((a) => a.fileName))
            .join(', ')} (CSS, assets and extra chunks cannot be served from /packs)`
        );
      }
      this.emitFile({
        type: 'asset',
        fileName: 'pack-index.json',
        source:
          JSON.stringify({ bundle: entries[0].fileName, version: declaration.version }, null, 2) +
          '\n',
      });
      this.emitFile({
        type: 'asset',
        fileName: 'pack.json',
        source: JSON.stringify(declaration, null, 2) + '\n',
      });
    },
  };
}

/** The whole config: lib-shaped ES output from `entry`, named by the pack's id and content hash. */
export function panelPack({ root = process.cwd(), entry = 'src/index.ts', outDir = 'dist' } = {}) {
  // eslint-disable-next-line security/detect-non-literal-fs-filename -- the pack's own pack.json, at build time
  const declaration = JSON.parse(readFileSync(join(root, 'pack.json'), 'utf8'));
  return {
    root,
    publicDir: false,
    plugins: [panelPackPlugin({ root })],
    build: {
      outDir,
      emptyOutDir: true,
      sourcemap: true,
      target: 'es2022',
      cssCodeSplit: false,
      rolldownOptions: {
        input: resolve(root, entry),
        preserveEntrySignatures: 'strict',
        output: {
          format: 'es',
          entryFileNames: `${declaration.id}-[hash].js`,
          inlineDynamicImports: true,
        },
      },
    },
  };
}

// ---- The kit's test config (ADR-0045 D11, §S6; #276) ----------------------------------------------

/** The env var that tells the kit its createRoot spy is installed. The kit FAILS without it. */
export const KIT_GUARD_ENV = 'SC_PANEL_KIT_GUARD';
/** Where the spy reports: the kit installs a hook here while it mounts a pack. */
export const KIT_HOOK_GLOBAL = '__SC_PANEL_KIT__';
const SPY = '\0sc-kit:react-dom:';
/** Every react-dom entry that exports createRoot/hydrateRoot (verified on react-dom 19.2). */
const ROOT_MODULES = ['react-dom/client', 'react-dom/profiling'];

/**
 * The plugin alone: every `react-dom/client` (or `/profiling`) import in the transformed graph becomes a
 * module that re-exports the real one with `createRoot` and `hydrateRoot` reporting to the kit's hook
 * first. A dependency vitest EXTERNALIZES is not transformed, so its imports are not seen (the build's
 * refusal of both modules covers a built pack). The plugin ITSELF sets the kit's guard flag, so a config
 * that keeps the env and drops the plugin cannot pass the createRoot check silently.
 */
export function panelPackTestPlugin() {
  return {
    name: 'soliscode-panel-pack-test',
    enforce: 'pre',
    config() {
      return { test: { env: { [KIT_GUARD_ENV]: '1' } } };
    },
    resolveId(source, importer) {
      if (ROOT_MODULES.includes(source) && !(importer ?? '').startsWith(SPY)) {
        return SPY + source;
      }
      return null;
    },
    load(id) {
      if (!id.startsWith(SPY)) {
        return null;
      }
      const real = JSON.stringify(id.slice(SPY.length));
      const hook = `globalThis[${JSON.stringify(KIT_HOOK_GLOBAL)}]`;
      return [
        `import * as real from ${real};`,
        `export * from ${real};`,
        'export function createRoot(...args) {',
        `  ${hook}?.rootCreated?.('createRoot');`,
        '  return real.createRoot(...args);',
        '}',
        'export function hydrateRoot(...args) {',
        `  ${hook}?.rootCreated?.('hydrateRoot');`,
        '  return real.hydrateRoot(...args);',
        '}',
        'export default { ...real, createRoot, hydrateRoot };',
        '',
      ].join('\n');
    },
  };
}

/**
 * A pack's vitest config: the createRoot spy (which sets the kit's guard flag), a DOM, and the SDK's
 * test setup — jsdom has no 2D canvas, ResizeObserver or matchMedia, which ECharts and antd use. Merge
 * your own settings over it with Vite's `mergeConfig`. It must NOT include `panelPackPlugin`: that one
 * shims the shared modules to a registry only the shell installs.
 */
export function panelPackTest({ environment = 'jsdom' } = {}) {
  return {
    plugins: [panelPackTestPlugin()],
    test: {
      environment,
      setupFiles: [fileURLToPath(new URL('./test-setup.mjs', import.meta.url))],
      // The kit waits on real animation frames between its steps: about a second per view type alone,
      // several under a loaded parallel run, past vitest's 5 s default (#277: the finance pack's kit test
      // timed out at 5.4 s inside a full `pnpm test`).
      testTimeout: 30_000,
    },
  };
}
