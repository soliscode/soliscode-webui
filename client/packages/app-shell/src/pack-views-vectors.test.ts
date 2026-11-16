/**
 * The TS half of the pack-view contract (#273, ADR-0045 D5/D7): the SAME
 * `metadata/vectors/packs/views.json` the server's `ViewBindingsVectorTest` validates. The client is lenient
 * (ADR-0015): it keeps what publish would refuse, and the pack mount reports what cannot work in the panel
 * (D8). These pin what the interpreter carries to the mount, and each panel's resolved setting defaults.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { bindingProblem, parsePackDeclaration, type ColumnType } from '@soliscode/panel-sdk';

import { coreViewTypes } from './core-view-types.js';
import { panelSettingDefaults, panelViews, parseAppModel } from './interpreter.js';

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/packs/views.json'
);

interface ViewCase {
  name: string;
  packs: unknown[];
  server: { valid: boolean; errorsContain?: string[] };
  metadata: Record<string, unknown>;
  client: {
    type: string;
    bind?: Record<string, string>;
    options?: Record<string, unknown>;
    settingDefaults?: Record<string, unknown>;
    panelDefaults: Record<string, unknown>;
    /** 1.23 (#299): the mappings kept, each bind as its source. */
    commands?: Record<string, { command: string; bind: Record<string, string> }>;
    /** The view's own command: absent on every pack view, since only a form reads one (#290). */
    command?: string;
    /** A declared core view at or above its `since` (ADR-0052 D4); absent otherwise. */
    coreDeclared?: boolean;
  };
}

/** A view's mappings with each compiled bind back as its source, as the fixture states them. */
function commandsOf(
  view: ReturnType<typeof panelViews>[number] | undefined
): ViewCase['client']['commands'] {
  if (view?.commands === undefined) {
    return undefined;
  }
  return Object.fromEntries(
    Object.entries(view.commands).map(([intent, m]) => [
      intent,
      {
        command: m.command,
        bind: Object.fromEntries(Object.entries(m.bind).map(([k, e]) => [k, e.source])),
      },
    ])
  );
}

const cases = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: ViewCase[] }).cases;

describe('pack-view vectors (shared with Java)', () => {
  it('has cases', () => {
    expect(cases.length).toBeGreaterThan(20);
  });

  for (const c of cases) {
    it(c.name, () => {
      const model = parseAppModel(JSON.stringify(c.metadata));
      const [panelId, panel] = [...model.panels.entries()][0] ?? [];
      if (panel === undefined || panelId === undefined) {
        throw new Error('no panel');
      }
      const view = panelViews(panel)[0];
      expect(view?.type).toBe(c.client.type);
      expect(view?.bind).toEqual(c.client.bind);
      expect(view?.options).toEqual(c.client.options);
      expect(view?.settingDefaults).toEqual(c.client.settingDefaults);
      expect(commandsOf(view)).toEqual(c.client.commands);
      expect(view?.command).toBe(c.client.command);
      expect(view?.coreDeclared).toBe(c.client.coreDeclared);
      const defaults = panelSettingDefaults(model.panels).get(panelId);
      expect(Object.fromEntries(defaults ?? [])).toEqual(c.client.panelDefaults);
    });
  }

  /**
   * The client's runtime binding check (D8) agrees with publish on the same documents: where the server
   * accepts a pack view, `bindingProblem` finds nothing against the table's declared columns; where the
   * server refuses its binding, `bindingProblem` finds a problem. One rule, two places, one fixture.
   */
  const BIND_ERRORS = [
    'required slot',
    'is not a slot',
    'unknown column',
    'accepts',
    'a slot binding must be',
  ];
  for (const c of cases) {
    const declaration =
      c.packs.length > 0 ? parsePackDeclaration(c.packs[0]).declaration : undefined;
    const model = parseAppModel(JSON.stringify(c.metadata));
    const [, panel] = [...model.panels.entries()][0] ?? [];
    const view = panel === undefined ? undefined : panelViews(panel)[0];
    // A declared core view's declaration is the framework's (ADR-0052): the same D8 rule applies.
    const core = coreViewTypes().find((t) => t.declaration.type === view?.type)?.declaration;
    const viewType =
      view === undefined
        ? undefined
        : (declaration?.viewTypes.get(view.type) ??
          (view.coreDeclared === true ? core : undefined));
    const table = view?.table === undefined ? undefined : model.tables.get(view.table);
    const bindRefused = (c.server.errorsContain ?? []).some((e) =>
      BIND_ERRORS.some((b) => e.includes(b))
    );
    if (viewType === undefined || view?.bind === undefined || table?.kind !== 'source') {
      continue;
    }
    if (!c.server.valid && !bindRefused) {
      continue; // refused for something other than its binding
    }
    it(`binding parity: ${c.name}`, () => {
      const columns = new Map<string, ColumnType>(
        table.columns.map((col) => [col.id, col.type as ColumnType])
      );
      // A non-string binding never reaches the client (the interpreter drops it), so the client sees
      // the slot as unbound: still a problem when the slot is required, as here.
      expect(bindingProblem(viewType, view.bind ?? {}, columns) !== undefined).toBe(bindRefused);
    });
  }
});
