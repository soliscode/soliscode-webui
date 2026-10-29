/**
 * The panel packs this shell can render (ADR-0045 D1/D10, ADR-0046).
 *
 * Nothing is compiled in: every pack, finance included, is installed into the server's
 * `webui.packs.dir` (ADR-0046 D1). The registry starts EMPTY; a pack's declaration is registered when the
 * window's `/packs/index.json` settles (#275), and its bundle is imported on the first mount of one of its
 * types. So a pack view always waits for the index, and a problem for a pack is known before any of its
 * views mounts: no problem can arrive after one has.
 *
 * The registry is the one place a pack's module is checked against its declaration: a module whose id,
 * version or contract differs from the declaration it was registered with, or that lacks a mount for a
 * declared type, is a PROBLEM for that pack's panels, never a thrown mount (D8, D10).
 */
import {
  SUPPORTED_CONTRACTS,
  parsePackDeclaration,
  toSettingDeclaration,
  type MountPanel,
  type MountPanel2,
  type PackDeclaration,
  type PackModule,
  type PanelProblem,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';
import type { SettingDeclaration } from '@soliscode/settings';

import { BUNDLE_URL, PACK_INDEX_URL, fetchPackIndex, type IndexResult } from './pack-index.js';

/**
 * A loaded view's mount, with the contract `checkModule` accepted for its pack (ADR-0048 D3): the pack
 * view builds contract 2's context (with `commands`) only for a contract-2 mount, without a cast.
 */
export type LoadedView =
  | { readonly contract: 1; readonly mount: MountPanel }
  | { readonly contract: 2; readonly mount: MountPanel2 }
  | { readonly problem: PanelProblem };

/** Where the registry stands on the window's pack index. */
type IndexState =
  | { readonly state: 'pending' }
  | { readonly state: 'settled' }
  | { readonly state: 'unavailable'; readonly reason: string };

export interface PackRegistry {
  /** The declaration of a pack view type, or undefined when no registered pack declares it. */
  viewType(type: string): ViewTypeDeclaration | undefined;
  /**
   * A problem known for a pack view type WITHOUT loading it: a pack the server cannot serve (it named no
   * bundle). Undefined when there is none. Known from the moment the index settles, never later.
   */
  problem(type: string): PanelProblem | undefined;
  /** The mount for a pack view type, after loading (and checking) its pack's module once. */
  load(type: string): Promise<LoadedView>;
  /** Every registered pack's setting declarations, for the settings service. */
  settingDeclarations(): readonly SettingDeclaration[];
  /** The setting ids a pack view type consumes (empty for any other type). */
  consumedSettings(type: string): readonly string[];
  /** The index state: operator types are unknown until it settles. */
  indexState(): IndexState;
  /** Resolves once the index has settled, either way. */
  whenSettled(): Promise<void>;
  /** Called after the registry changes: the index settled (types added). */
  onChange(cb: () => void): () => void;
  /** Apply the window's index result. Only the first call counts. */
  applyIndex(result: IndexResult): void;
}

export interface RegistryOptions {
  /** Install the shared-module registry before an operator bundle is imported (the lazy chunk). */
  readonly sharedModules?: () => Promise<void>;
  /** Import an operator bundle by URL (the browser's `import()`; a fake in tests). */
  readonly importBundle?: (url: string) => Promise<unknown>;
}

interface Registered {
  readonly declaration: PackDeclaration;
  load(): Promise<PackModule>;
  readonly problem: PanelProblem | undefined;
}

/**
 * A registry with no packs until `applyIndex`. There is deliberately no way to register a pack from
 * client code: a pack an application could register would defeat "panels from metadata alone", and a
 * pack registered before the index could be contradicted by it after its views mounted.
 */
export function createPackRegistry(options: RegistryOptions = {}): PackRegistry {
  const packs = new Map<string, Registered>();
  const types = new Map<string, { pack: string; declaration: ViewTypeDeclaration }>();
  const add = (declaration: PackDeclaration, pack: Omit<Registered, 'declaration'>): void => {
    packs.set(declaration.id, { declaration, ...pack });
    for (const [type, vt] of declaration.viewTypes) {
      types.set(type, { pack: declaration.id, declaration: vt });
    }
  };
  const loads = new Map<string, Promise<PackModule | PanelProblem>>();
  const listeners = new Set<() => void>();
  let state: IndexState = { state: 'pending' };
  let settle: () => void = () => undefined;
  const settled = new Promise<void>((resolve) => {
    settle = resolve;
  });

  const loadPack = (id: string): Promise<PackModule | PanelProblem> => {
    let pending = loads.get(id);
    const pack = packs.get(id);
    if (pending === undefined && pack !== undefined) {
      pending = pack.load().then(
        (module) => checkModule(module, pack.declaration),
        (error: unknown) => ({
          title: `The panel pack '${id}' did not load.`,
          detail: error instanceof Error ? error.message : String(error),
        })
      );
      loads.set(id, pending);
    }
    return pending ?? Promise.resolve({ title: `No panel pack '${id}' is installed.` });
  };

  const operatorLoad = (bundle: string): (() => Promise<PackModule>) => {
    return async () => {
      await options.sharedModules?.();
      const imported = await (options.importBundle ?? importModule)(bundle);
      const module = (imported as { default?: unknown } | undefined)?.default;
      if (typeof module !== 'object' || module === null || !('views' in module)) {
        throw new Error(`${bundle} does not export a pack (definePack) as its default`);
      }
      return module as PackModule;
    };
  };

  const applyIndex = (result: IndexResult): void => {
    if (state.state !== 'pending') {
      return;
    }
    if (!result.ok) {
      state = { state: 'unavailable', reason: result.reason };
      // Logged once per window: nothing the shell can fix, and every operator panel already says so.
      console.info(`[soliscode] the panel pack index is unavailable: ${result.reason}`);
    } else {
      state = { state: 'settled' };
      for (const entry of result.index.operator) {
        const parsed = parsePackDeclaration(entry.declaration);
        if (parsed.declaration === undefined) {
          console.info('[soliscode] ignored an invalid operator pack declaration', parsed.errors);
          continue;
        }
        const declaration = parsed.declaration;
        if (packs.has(declaration.id)) {
          // The server cannot list one id twice (OperatorPacks keys packs by their directory, which must
          // be named by the id), so an index that does was not written by it.
          console.info(
            `[soliscode] ignored a second operator pack with the id '${declaration.id}'`
          );
          continue;
        }
        const bundle = entry.bundle;
        add(declaration, {
          problem:
            bundle === null
              ? {
                  title: `The panel pack '${declaration.id}' cannot be loaded.`,
                  detail: entry.problem ?? 'The server names no bundle for it.',
                }
              : undefined,
          load: operatorLoad(bundle ?? ''),
        });
      }
    }
    settle();
    // Every listener runs, whatever another one does: a skipped one could be a settings service that
    // never learns the operator packs' settings.
    for (const cb of [...listeners]) {
      try {
        cb();
      } catch (error) {
        console.error('[soliscode] a pack registry listener failed', error);
      }
    }
  };

  return {
    viewType: (type) => types.get(type)?.declaration,
    problem: (type) => {
      const known = types.get(type);
      return known === undefined ? undefined : packs.get(known.pack)?.problem;
    },
    load: async (type) => {
      const known = types.get(type);
      if (known === undefined) {
        return { problem: { title: `No installed panel pack provides the view type '${type}'.` } };
      }
      const problem = packs.get(known.pack)?.problem;
      if (problem !== undefined) {
        return { problem };
      }
      const loaded = await loadPack(known.pack);
      if (!('views' in loaded)) {
        return { problem: loaded };
      }
      const name = known.declaration.name;
      const missing = {
        problem: { title: `The panel pack '${known.pack}' has no mount for '${name}'.` },
      };
      if (!Object.hasOwn(loaded.views, name)) {
        return missing;
      }
      if (loaded.contract === 2) {
        const mount = loaded.views[name];
        return mount === undefined ? missing : { contract: 2, mount };
      }
      const mount = loaded.views[name];
      return mount === undefined ? missing : { contract: 1, mount };
    },
    settingDeclarations: () =>
      [...packs.values()].flatMap(({ declaration }) =>
        [...declaration.viewTypes.values()].flatMap((vt) => vt.settings.map(toSettingDeclaration))
      ),
    consumedSettings: (type) => types.get(type)?.declaration.settings.map((s) => s.id) ?? [],
    indexState: () => state,
    whenSettled: () => settled,
    onChange: (cb) => {
      listeners.add(cb);
      return () => {
        listeners.delete(cb);
      };
    },
    applyIndex,
  };
}

/** The browser's dynamic import, kept out of the bundler's sight: the URL is only known at runtime. */
export function importModule(url: string): Promise<unknown> {
  // Only a URL of the exact shape the server mints, which is all the index parser lets through.
  // Checked here too, so this function cannot become "import any script on the origin" through a
  // later caller (a prefix check would not do: `/packs/../x.js` normalises out of /packs).
  if (!BUNDLE_URL.test(url)) {
    return Promise.reject(new Error(`refusing to import a pack bundle from ${url}`));
  }
  // eslint-disable-next-line no-unsanitized/method -- a server-minted /packs/ path, checked above
  return import(/* @vite-ignore */ url) as Promise<unknown>;
}

/**
 * This window's packs: the installed ones, once its index settles. Their bundles share the shell's
 * React, antd, ECharts and SDK through the lazily loaded registry (`shared-modules.ts`), fetched only
 * when a pack's panel first mounts.
 */
export const windowPacks: PackRegistry = createPackRegistry({
  sharedModules: () =>
    import('./shared-modules.js').then((m) => {
      m.installSharedModules();
    }),
});

let indexStarted = false;

/**
 * Fetch this window's pack index, once (every window kind renders `AppShell`, which calls this on mount).
 * `url: false` settles the registry with no index, for an embedding that has no `/packs` route at all.
 */
export function startPackIndex(
  url: string | false = PACK_INDEX_URL,
  registry: PackRegistry = windowPacks,
  fetchFn: typeof fetch = (...args) => fetch(...args)
): void {
  if (registry === windowPacks) {
    if (indexStarted) {
      return;
    }
    indexStarted = true;
  }
  if (url === false) {
    registry.applyIndex({ ok: false, reason: 'this shell was configured without a pack index' });
    return;
  }
  void fetchPackIndex(fetchFn, url).then((result) => {
    registry.applyIndex(result);
  });
}

/**
 * Register the installed packs' setting declarations with a settings service, as CODE declarations (a
 * metadata update can neither clobber nor drop them). Every composition root that builds a settings
 * service wraps it in this, so a pack setting resolves the same in every window.
 */
export function withPackSettings<
  T extends { registerAll(decls: readonly SettingDeclaration[]): void },
>(service: T, registry: PackRegistry = windowPacks): T {
  service.registerAll(registry.settingDeclarations());
  return service;
}

/**
 * Keep a settings service registered with the packs that arrive LATER (an operator pack's, when the
 * index settles). Call from an EFFECT and return its result as the cleanup: the service is built in a
 * `useState` initializer, which StrictMode runs twice, so subscribing there would leak the discarded
 * copy's listener. Re-applies the current set first, so growth between construction and the effect is
 * not lost (`registerAll` is idempotent for identical declarations).
 */
export function followPackSettings(
  service: { registerAll(decls: readonly SettingDeclaration[]): void },
  registry: PackRegistry = windowPacks
): () => void {
  service.registerAll(registry.settingDeclarations());
  return registry.onChange(() => {
    service.registerAll(registry.settingDeclarations());
  });
}

function checkModule(module: PackModule, declaration: PackDeclaration): PackModule | PanelProblem {
  if (!SUPPORTED_CONTRACTS.includes(module.contract)) {
    return {
      title: `The panel pack '${declaration.id}' is built for contract ${String(module.contract)}.`,
      detail: `This shell implements contract ${SUPPORTED_CONTRACTS.join(', ')}.`,
    };
  }
  if (module.contract !== declaration.contract) {
    return {
      title: `The panel pack '${declaration.id}' does not match its declaration.`,
      detail: `Declared contract ${String(declaration.contract)}, loaded contract ${String(module.contract)}.`,
    };
  }
  if (module.id !== declaration.id || module.version !== declaration.version) {
    return {
      title: `The panel pack '${declaration.id}' does not match its declaration.`,
      detail: `Declared ${declaration.id}@${declaration.version}, loaded ${module.id}@${module.version}.`,
    };
  }
  return module;
}
