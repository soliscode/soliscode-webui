/**
 * The DECLARED core view types (ADR-0052, #278): core types written on the public panel contract, each a
 * pack-style declaration with an unqualified name. Their mounts live in `core-panels/`, which may import
 * only the SDK (the `core-panels-use-only-the-public-contract` arch rule); this file wires them to the
 * pack mount.
 *
 * `CORE_VIEW_TYPES` is this package's runtime copy of `metadata/vectors/view-types/core-view-types.json`
 * (the server's is a resource beside `DeclaredCoreTypes.java`); a test asserts it deep-equal to the fixture.
 * It is a constant, not an import of the fixture, so the published package carries its own copy.
 */
import {
  parseCoreViewType,
  type CoreViewType,
  type MountPanel,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';

import { mountKpi } from './core-panels/kpi.js';
import type { PackRegistry } from './packs.js';

/** The fixture entries, verbatim (`{ since, declaration }`). */
export const CORE_VIEW_TYPES: readonly unknown[] = [
  {
    since: '1.32',
    declaration: {
      name: 'kpi',
      title: 'KPI',
      data: { mode: 'rows', window: 240, sort: { slot: 'time', dir: 'desc' } },
      slots: {
        value: { types: ['int64', 'float64', 'decimal'], required: true },
        reference: { types: ['int64', 'float64', 'decimal'], required: false },
        time: { types: ['timestamp', 'int64'], required: false },
      },
      options: [
        { id: 'label', type: 'string', title: 'Caption above the value' },
        { id: 'prefix', type: 'string', default: '', title: 'Text before the value' },
        { id: 'suffix', type: 'string', default: '', title: 'Text after the value' },
        { id: 'decimals', type: 'integer', minimum: 0, maximum: 10, title: 'Fraction digits' },
        {
          id: 'change',
          type: 'enum',
          values: ['percent', 'absolute', 'both', 'none'],
          default: 'percent',
          title: 'Change against the reference',
        },
        {
          id: 'goodDirection',
          type: 'enum',
          values: ['up', 'down', 'none'],
          default: 'up',
          title: 'Which move is good',
        },
        {
          id: 'trend',
          type: 'boolean',
          default: true,
          title: 'Draw the trend line (needs time bound)',
        },
        {
          id: 'trendPoints',
          type: 'integer',
          default: 60,
          minimum: 2,
          maximum: 240,
          title: 'Rows in the trend line',
        },
      ],
    },
  },
];

/** Each declared core type's mount, by name. */
const MOUNTS: Readonly<Record<string, MountPanel>> = { kpi: mountKpi };

interface CoreEntry {
  readonly type: CoreViewType;
  /** `since`'s minor (every declared core type is major 1). */
  readonly sinceMinor: number;
  readonly mount: MountPanel;
}

/** Parsed once. A copy that does not parse, or a type with no mount, is a programming error (tested). */
const ENTRIES: ReadonlyMap<string, CoreEntry> = new Map(
  CORE_VIEW_TYPES.map((entry) => {
    const parsed = parseCoreViewType(entry);
    const type = parsed.viewType;
    const name = type?.declaration.type ?? '';
    const mount = MOUNTS[name];
    if (type === undefined || mount === undefined || !type.since.startsWith('1.')) {
      throw new Error(`invalid declared core view type: ${JSON.stringify(parsed.errors)}`);
    }
    return [name, { type, sinceMinor: Number(type.since.slice(2)), mount }];
  })
);

/** The minor of the metadataVersion that introduces declared core type `type`, else undefined. */
export function coreViewTypeSince(type: string): number | undefined {
  return ENTRIES.get(type)?.sinceMinor;
}

/** The declared core types, parsed: for the advisory schema and tests. */
export function coreViewTypes(): readonly CoreViewType[] {
  return [...ENTRIES.values()].map((e) => e.type);
}

/**
 * The window's pack registry with the declared core types answered first (ADR-0052 D4). It registers
 * nothing INTO the pack registry, whose "no client registration" rule stands: the core set is fixed at
 * build time. A core type's declaration is always known, so its panels never wait for the pack index.
 */
export function withCorePanels(registry: PackRegistry): PackRegistry {
  const core = (type: string): CoreEntry | undefined => ENTRIES.get(type);
  return {
    ...registry,
    viewType: (type): ViewTypeDeclaration | undefined =>
      core(type)?.type.declaration ?? registry.viewType(type),
    problem: (type) => (core(type) !== undefined ? undefined : registry.problem(type)),
    load: (type) => {
      const entry = core(type);
      return entry !== undefined
        ? Promise.resolve({ contract: 1 as const, mount: entry.mount })
        : registry.load(type);
    },
    consumedSettings: (type) => (core(type) !== undefined ? [] : registry.consumedSettings(type)),
  };
}
