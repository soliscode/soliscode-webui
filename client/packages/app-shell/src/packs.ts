/**
 * The panel packs this shell can render (ADR-0045 D1, #273).
 *
 * FIRST-PARTY packs are compiled in: each entry carries its declaration EAGERLY (so the interpreter's
 * output, the settings menu and the slot checks have it synchronously) and its mount code as a LAZY
 * `import()` chunk, loaded only when a panel of one of its types mounts. OPERATOR packs arrive when the
 * window's `/packs/index.json` settles (#275): their declarations are registered then, and each bundle
 * is imported on its first mount.
 *
 * The registry is the one place a pack's module is checked against its declaration: a module whose id,
 * version or contract differs from the declaration it was registered with, or that lacks a mount for a
 * declared type, is a PROBLEM for that pack's panels, never a thrown mount (D8, D10).
 */
import {
  SUPPORTED_CONTRACTS,
  parsePackDeclaration,
  type MountPanel,
  type PackDeclaration,
  type PackModule,
  type PanelProblem,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';
import financeDeclaration from '@soliscode/pack-finance/pack.json';
import type { SettingDeclaration, Scope } from '@soliscode/settings';

import { BUNDLE_URL, PACK_INDEX_URL, fetchPackIndex, type IndexResult } from './pack-index.js';

/** A compiled-in pack: its raw `pack.json` and a lazy loader for its module. */
export interface PackEntry {
  readonly declaration: unknown;
  readonly load: () => Promise<PackModule>;
}

type LoadedView = { readonly mount: MountPanel } | { readonly problem: PanelProblem };

/** Where the registry stands on the window's pack index. */
type IndexState =
  | { readonly state: 'pending' }
  | { readonly state: 'settled' }
  | { readonly state: 'unavailable'; readonly reason: string };

export interface PackRegistry {
  /** The declaration of a pack view type, or undefined when no registered pack declares it. */
  viewType(type: string): ViewTypeDeclaration | undefined;
  /**
   * A problem known for a pack view type WITHOUT loading it: a first-party pack whose version the server
   * disagrees with, or an operator pack the server cannot serve. Undefined when there is none.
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
  /** Called after the registry changes: the index settled (types added, problems found). */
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

/**
 * The compiled-in first-party packs: every `client/packs/*` (a test pins the two equal, and the server
 * reads the same `pack.json` files from its classpath). Never an app-supplied list: a pack an application
 * could register in client code would defeat "panels from metadata alone".
 */
export const FIRST_PARTY_PACKS: readonly PackEntry[] = [
  {
    declaration: financeDeclaration,
    load: () => import('@soliscode/pack-finance').then((m) => m.default),
  },
];

interface Registered {
  readonly declaration: PackDeclaration;
  readonly firstParty: boolean;
  load(): Promise<PackModule>;
  problem: PanelProblem | undefined;
}

export function createPackRegistry(
  entries: readonly PackEntry[],
  options: RegistryOptions = {}
): PackRegistry {
  const packs = new Map<string, Registered>();
  const types = new Map<string, { pack: string; declaration: ViewTypeDeclaration }>();
  const add = (declaration: PackDeclaration, pack: Omit<Registered, 'declaration'>): void => {
    packs.set(declaration.id, { declaration, ...pack });
    for (const [type, vt] of declaration.viewTypes) {
      types.set(type, { pack: declaration.id, declaration: vt });
    }
  };
  for (const entry of entries) {
    const parsed = parsePackDeclaration(entry.declaration);
    if (parsed.declaration === undefined) {
      // A first-party declaration is a build input: an invalid one is a defect in this build, and the
      // server (which reads the same file) refuses to boot on it. Fail loudly here too.
      throw new Error(`invalid compiled-in pack declaration: ${JSON.stringify(parsed.errors)}`);
    }
    if (packs.has(parsed.declaration.id)) {
      throw new Error(`two compiled-in packs declare the id '${parsed.declaration.id}'`);
    }
    add(parsed.declaration, { firstParty: true, load: entry.load, problem: undefined });
  }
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
      const listed = new Map(result.index.firstParty.map((p) => [p.id, p.version]));
      for (const entry of result.index.operator) {
        const parsed = parsePackDeclaration(entry.declaration);
        if (parsed.declaration === undefined) {
          console.info('[soliscode] ignored an invalid operator pack declaration', parsed.errors);
          continue;
        }
        const declaration = parsed.declaration;
        const compiledIn = packs.get(declaration.id);
        if (compiledIn !== undefined) {
          // An OLDER server lacking this first-party pack accepted an operator pack with its id: the
          // documents were validated against THAT declaration, not the compiled-in one (N±1 skew).
          listed.set(declaration.id, `${declaration.version} (installed as an operator pack)`);
          continue;
        }
        const bundle = entry.bundle;
        add(declaration, {
          firstParty: false,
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
      for (const pack of packs.values()) {
        if (!pack.firstParty) {
          continue;
        }
        const { id, version } = pack.declaration;
        const server = listed.get(id);
        if (server === undefined) {
          pack.problem = {
            title: `The panel pack '${id}' is not installed on the server.`,
            detail: `This shell has ${id}@${version}; the server validated your application without it.`,
          };
        } else if (server !== version) {
          pack.problem = {
            title: `The panel pack '${id}' differs between the server and this shell.`,
            detail: `The server has ${id}@${server}, this shell has ${id}@${version}. Reload once both are upgraded.`,
          };
        }
      }
    }
    settle();
    // Every listener runs, whatever another one does: a skipped one could be a mounted panel's switch
    // to its skew problem, which would leave it rendering against a declaration the server never saw.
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
      const mount = loaded.views[known.declaration.name];
      return mount === undefined
        ? {
            problem: {
              title: `The panel pack '${known.pack}' has no mount for '${known.declaration.name}'.`,
            },
          }
        : { mount };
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
 * This window's packs: the compiled-in ones, plus the operator ones once its index settles. Operator
 * bundles share the shell's React, antd, ECharts and SDK through the lazily loaded registry
 * (`shared-modules.ts`), fetched only when an operator pack's panel first mounts.
 */
export const windowPacks: PackRegistry = createPackRegistry(FIRST_PARTY_PACKS, {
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
  if (module.id !== declaration.id || module.version !== declaration.version) {
    return {
      title: `The panel pack '${declaration.id}' does not match its declaration.`,
      detail: `Declared ${declaration.id}@${declaration.version}, loaded ${module.id}@${module.version}.`,
    };
  }
  return module;
}

function toSettingDeclaration(decl: {
  readonly id: string;
  readonly type: string;
  readonly default?: unknown;
  readonly minimum?: number;
  readonly maximum?: number;
  readonly values?: readonly unknown[];
  readonly title?: string;
  readonly scopes?: readonly string[];
}): SettingDeclaration {
  return {
    id: decl.id,
    title: decl.title ?? decl.id,
    type: decl.type as SettingDeclaration['type'],
    default: decl.default,
    ...(decl.values !== undefined ? { values: [...decl.values] } : {}),
    ...(decl.minimum !== undefined ? { minimum: decl.minimum } : {}),
    ...(decl.maximum !== undefined ? { maximum: decl.maximum } : {}),
    scopes: (decl.scopes ?? []) as Scope[],
  };
}
