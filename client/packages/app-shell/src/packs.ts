/**
 * The panel packs this shell can render (ADR-0045 D1, #273).
 *
 * FIRST-PARTY packs are compiled in: each entry carries its declaration EAGERLY (so the interpreter's
 * output, the settings menu and the slot checks have it synchronously) and its mount code as a LAZY
 * `import()` chunk, loaded only when a panel of one of its types mounts. Operator packs loaded from
 * `/packs` at startup arrive with the loader (#275).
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

/** A compiled-in pack: its raw `pack.json` and a lazy loader for its module. */
export interface PackEntry {
  readonly declaration: unknown;
  readonly load: () => Promise<PackModule>;
}

type LoadedView = { readonly mount: MountPanel } | { readonly problem: PanelProblem };

export interface PackRegistry {
  /** The declaration of a pack view type, or undefined when no registered pack declares it. */
  viewType(type: string): ViewTypeDeclaration | undefined;
  /** The mount for a pack view type, after loading (and checking) its pack's module once. */
  load(type: string): Promise<LoadedView>;
  /** Every registered pack's setting declarations, for the settings service. */
  settingDeclarations(): readonly SettingDeclaration[];
  /** The setting ids a pack view type consumes (empty for any other type). */
  consumedSettings(type: string): readonly string[];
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

export function createPackRegistry(entries: readonly PackEntry[]): PackRegistry {
  const packs = new Map<
    string,
    { declaration: PackDeclaration; load: () => Promise<PackModule> }
  >();
  const types = new Map<string, { pack: string; declaration: ViewTypeDeclaration }>();
  for (const entry of entries) {
    const parsed = parsePackDeclaration(entry.declaration);
    if (parsed.declaration === undefined) {
      // A first-party declaration is a build input: an invalid one is a defect in this build, and the
      // server (which reads the same file) refuses to boot on it. Fail loudly here too.
      throw new Error(`invalid compiled-in pack declaration: ${JSON.stringify(parsed.errors)}`);
    }
    const declaration = parsed.declaration;
    if (packs.has(declaration.id)) {
      throw new Error(`two compiled-in packs declare the id '${declaration.id}'`);
    }
    packs.set(declaration.id, { declaration, load: entry.load });
    for (const [type, vt] of declaration.viewTypes) {
      types.set(type, { pack: declaration.id, declaration: vt });
    }
  }
  const loads = new Map<string, Promise<PackModule | PanelProblem>>();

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

  return {
    viewType: (type) => types.get(type)?.declaration,
    load: async (type) => {
      const known = types.get(type);
      if (known === undefined) {
        return { problem: { title: `No installed panel pack provides the view type '${type}'.` } };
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
  };
}

/** The first-party registry the shell uses. */
export const firstPartyPacks: PackRegistry = createPackRegistry(FIRST_PARTY_PACKS);

/**
 * Register the installed packs' setting declarations with a settings service, as CODE declarations (a
 * metadata update can neither clobber nor drop them). Every composition root that builds a settings
 * service wraps it in this, so a pack setting resolves the same in every window.
 */
export function withPackSettings<
  T extends { registerAll(decls: readonly SettingDeclaration[]): void },
>(service: T, registry: PackRegistry = firstPartyPacks): T {
  service.registerAll(registry.settingDeclarations());
  return service;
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
