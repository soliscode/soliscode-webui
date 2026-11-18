import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

import { Ajv2020, type ErrorObject } from 'ajv/dist/2020.js';
import { describe, expect, it } from 'vitest';

import { readCatalog } from './catalog.js';
import { describedDocument, type Described } from './describe.js';
import { appDefinitionSchema, SchemaInputError } from './generate.js';

// The application-definition schema (ADR-0045 §S7, #277). Each block proves one claim of the design.

const REPO = join(import.meta.dirname, '..', '..', '..', '..');
const CATALOG = readCatalog(REPO);

type Doc = Record<string, unknown>;
interface VectorCase {
  name: string;
  packs?: unknown[];
  metadata?: unknown;
  server?: { valid?: boolean; errorsContain?: string[] };
}

/** Every vector case with a full document, by file. */
function vectorCases(): { file: string; c: VectorCase }[] {
  const out: { file: string; c: VectorCase }[] = [];
  const root = join(REPO, 'metadata', 'vectors');
  for (const dir of readdirSync(root)) {
    for (const f of readdirSync(join(root, dir)).filter((n) => n.endsWith('.json'))) {
      // Every vector file is JSON: one that stops parsing must fail here, never drop out of the corpus.
      const parsed = JSON.parse(readFileSync(join(root, dir, f), 'utf8')) as unknown;
      const cases = (parsed as { cases?: unknown }).cases;
      if (!Array.isArray(cases)) {
        continue;
      }
      for (const c of cases as VectorCase[]) {
        if (typeof c.metadata === 'object' && c.metadata !== null) {
          out.push({ file: `${dir}/${f}`, c });
        }
      }
    }
  }
  return out;
}

const BUNDLED = readdirSync(join(REPO, 'server/webui-monolith-app/src/main/resources/metadata'))
  .filter((f) => f.endsWith('.json'))
  .map((f) => ({
    name: f,
    doc: JSON.parse(
      readFileSync(join(REPO, 'server/webui-monolith-app/src/main/resources/metadata', f), 'utf8')
    ) as Doc,
  }));

const CORPUS = [
  ...vectorCases()
    .filter(({ c }) => c.server?.valid === true)
    .map(({ file, c }) => ({
      name: `${file}: ${c.name}`,
      doc: c.metadata as Doc,
      packs: c.packs ?? [],
    })),
  ...BUNDLED.map((b) => ({ ...b, packs: [] as unknown[] })),
];

const schemaFor = (packs: readonly unknown[]): Record<string, unknown> =>
  appDefinitionSchema({ ...CATALOG, packs: [...packs] });

/** strictTypes off: the described part uses `properties` without `type` on purpose (it constrains nothing). */
const ajv = new Ajv2020({ allErrors: true, strictTypes: false });
const validatorCache = new Map<string, ReturnType<typeof ajv.compile>>();
function validate(doc: unknown, packs: readonly unknown[]): ErrorObject[] {
  const key = JSON.stringify(packs);
  let v = validatorCache.get(key);
  if (v === undefined) {
    v = ajv.compile(schemaFor(packs));
    validatorCache.set(key, v);
  }
  return v(doc) ? [] : [...(v.errors ?? [])];
}
const shown = (errors: ErrorObject[]): string =>
  errors.map((e) => `${e.instancePath} ${e.message ?? ''}`).join('; ');

describe('the described part constrains NOTHING (never stricter than publish, by construction)', () => {
  const ALLOWED = new Set([
    'description',
    'examples',
    'properties',
    'items',
    'additionalProperties',
    '$ref',
    '$comment',
  ]);

  function walk(node: Described, path: string, bad: string[]): void {
    for (const [key, value] of Object.entries(node)) {
      if (!ALLOWED.has(key)) {
        bad.push(`${path}: '${key}'`);
      }
      if (key === 'properties' || key === '$defs') {
        for (const [name, child] of Object.entries(value as Record<string, Described>)) {
          walk(child, `${path}/${name}`, bad);
        }
      } else if (key === 'items' || key === 'additionalProperties') {
        if (typeof value !== 'object' || value === null) {
          bad.push(`${path}/${key}: must be a describing schema, never ${String(value)}`);
        } else {
          walk(value as Described, `${path}/${key}`, bad);
        }
      }
    }
  }

  it('every node carries only annotation and structure keywords', () => {
    const { root, defs } = describedDocument({ viewTypes: ['x'], columnTypes: ['y'] });
    const bad: string[] = [];
    walk(root, '#', bad);
    for (const [name, def] of Object.entries(defs)) {
      walk(def, `#/$defs/${name}`, bad);
    }
    expect(bad).toEqual([]);
  });
});

describe('the corpus: every document the server accepts validates', () => {
  it('is the expected size (a vector added later joins it by construction)', () => {
    expect(CORPUS.length).toBeGreaterThanOrEqual(145);
  });

  for (const { name, doc, packs } of CORPUS) {
    it(name, () => {
      expect(shown(validate(doc, packs))).toBe('');
    });
  }
});

describe('every key path in the corpus is described', () => {
  const schema = schemaFor([]);
  const defs = schema['$defs'] as Record<string, Described>;
  const deref = (node: Described): Described => {
    let n = node;
    while (n.$ref !== undefined) {
      n = defs[n.$ref.replace('#/$defs/', '')] ?? {};
    }
    return n;
  };
  const isOpaque = (node: Described): boolean => (node.$comment ?? '').startsWith('opaque:');

  function undescribed(value: unknown, node: Described, path: string, out: Set<string>): void {
    const n = deref(node);
    if (isOpaque(n)) {
      return;
    }
    if (Array.isArray(value)) {
      if (n.items === undefined) {
        if (value.some((v) => typeof v === 'object' && v !== null)) {
          out.add(`${path}[] (no items)`);
        }
        return;
      }
      for (const v of value) {
        undescribed(v, n.items, `${path}[]`, out);
      }
      return;
    }
    if (typeof value !== 'object' || value === null) {
      return;
    }
    for (const [k, v] of Object.entries(value as Doc)) {
      const child = n.properties?.[k] ?? n.additionalProperties;
      if (child === undefined) {
        out.add(`${path}.${k}`);
      } else {
        undescribed(v, child, `${path}.${k}`, out);
      }
    }
  }

  it('no corpus key falls outside the schema’s descriptions (an opaque node covers its subtree)', () => {
    const out = new Set<string>();
    for (const { doc } of CORPUS) {
      undescribed(doc, schema, '$', out);
    }
    expect([...out].sort()).toEqual([]);
  });
});

/**
 * The closures catch what they claim: the packs/views.json cases the server rejects for a reason a
 * closure expresses, each rejected AT the place the server names. Every other rejected case is
 * unclaimed (the schema cannot see columns, tables or versions).
 */
const CLAIMED: Record<string, string> = {
  'a required slot left unbound': '/panels/0/view/bind',
  'a bind key that is not a slot': '/panels/0/view/bind',
  'a slot bound to a non-string': '/panels/0/view/bind/value',
  'bind not an object': '/panels/0/view/bind',
  'an unknown config option': '/panels/0/view/config',
  'a config value outside its option': '/panels/0/view/config/depth',
  'a config value of the wrong type': '/panels/0/view/config/pane',
  'a settingDefault the pack type does not consume': '/panels/0/view/settingDefaults',
  'a settingDefault of the wrong type': '/panels/0/view/settingDefaults/probe.upColor',
  'a core view default for a setting it does not consume': '/panels/0/view/settingDefaults',
  'bind on a core view is refused': '/panels/0/view',
  '#299 a key that is not a declared intent': '/panels/0/view/commands',
  '#299 a mapping that is not an object': '/panels/0/view/commands/buy',
  '#299 a mapping with an unknown key': '/panels/0/view/commands/buy',
  '#299 a mapping with no command': '/panels/0/view/commands/buy',
  '#299 a mapping with no bind': '/panels/0/view/commands/buy',
  '#299 a bind value that is not a string': '/panels/0/view/commands/buy/bind/qty',
  '#299 commands on a core view type': '/panels/0/view',
  '#299 commands not an object': '/panels/0/view/commands',
  'on a virtual table whose schema is not given, slot COLUMNS are not checked but slot NAMES still are':
    '/panels/0/view/bind',
  // A declared core type takes the pack closures, and refuses `commands` (ADR-0052 D2).
  'kpi: the value slot is required': '/panels/0/view/bind',
  'kpi: a slot it does not declare': '/panels/0/view/bind',
  'kpi: an option it does not declare': '/panels/0/view/config',
  'kpi: an option value outside its bounds': '/panels/0/view/config/trendPoints',
  'kpi: an enum option value it does not list': '/panels/0/view/config/change',
  'kpi: a settingDefaults entry (the type consumes no setting)': '/panels/0/view/settingDefaults',
  'kpi: commands (a core view sends through its own config)': '/panels/0/view',
};

describe('the closures reject what the server rejects, where it does', () => {
  const cases = vectorCases().filter(({ file }) => file === 'packs/views.json');

  it('every claimed case exists', () => {
    const names = new Set(cases.map(({ c }) => c.name));
    expect(Object.keys(CLAIMED).filter((n) => !names.has(n))).toEqual([]);
  });

  for (const { c } of cases.filter(({ c }) => Object.hasOwn(CLAIMED, c.name))) {
    it(c.name, () => {
      expect(c.server?.valid).toBe(false);
      const errors = validate(c.metadata, c.packs ?? []);
      expect(errors.map((e) => e.instancePath)).toContain(CLAIMED[c.name]);
    });
  }
});

/**
 * A form view's command (#287). The panels/panels.json cases the server refuses with "a form view
 * requires a 'command'" and that name NEITHER key are rejected at the view; the blank-command case names
 * the key, so it is publish's alone (the schema stays looser). The accepted cases are in the corpus.
 */
describe('a form view needs a command (#287)', () => {
  const FORM_CLAIMED: Record<string, string> = {
    'a form view with no command: server rejects; the client has no command to render (#287)':
      '/panels/0/layout/children/0/view',
    'a form view with no command is refused inside a split too, and a table view needs none (#287)':
      '/panels/0/layout/children/1/view',
    'single-view shorthand: a form view with no command is refused there too (#287)':
      '/panels/0/view',
  };
  const cases = vectorCases().filter(({ file }) => file === 'panels/panels.json');

  it('every claimed case exists, and the server refuses it for the missing command', () => {
    const byName = new Map(cases.map(({ c }) => [c.name, c]));
    for (const name of Object.keys(FORM_CLAIMED)) {
      const c = byName.get(name);
      expect(c?.server?.valid, name).toBe(false);
      expect(c?.server?.errorsContain, name).toContain("a form view requires a 'command'");
    }
  });

  for (const { c } of cases.filter(({ c }) => Object.hasOwn(FORM_CLAIMED, c.name))) {
    it(c.name, () => {
      expect(validate(c.metadata, []).map((e) => e.instancePath)).toContain(FORM_CLAIMED[c.name]);
    });
  }

  it('the table view beside it is not asked for one', () => {
    const c = cases.find(({ c }) =>
      c.name.startsWith('a form view with no command is refused inside')
    );
    const paths = validate(c?.c.metadata, []).map((e) => e.instancePath);
    expect(paths.filter((p) => p.startsWith('/panels/0/layout/children/0'))).toEqual([]);
  });
});

describe('settings[].default by type: never stricter than SettingValues.checkDefault', () => {
  const doc = (setting: Doc): Doc => ({
    metadataVersion: '1.22',
    app: { id: 'a', version: '1' },
    settings: [{ id: 'x.y', scopes: ['global'], ...setting }],
  });

  it('a setting with NO type keeps any default (checkDefault reads type "", which it skips)', () => {
    expect(shown(validate(doc({ default: 'x' }), []))).toBe('');
  });

  it('a null default is "no default", for every type', () => {
    for (const type of ['boolean', 'integer', 'string', 'decimal', 'enum']) {
      expect(shown(validate(doc({ type, default: null }), []))).toBe('');
    }
  });

  it('an enum default stays open: its members are the sibling `values`', () => {
    expect(shown(validate(doc({ type: 'enum', values: [1, 2], default: 1 }), []))).toBe('');
  });

  it('a type outside the covered set (soundRef, an unknown one) stays open', () => {
    expect(shown(validate(doc({ type: 'soundRef', default: 5 }), []))).toBe('');
    expect(shown(validate(doc({ type: 'nope', default: 5 }), []))).toBe('');
  });

  it('a covered type with a default of the wrong JSON type is rejected at the default', () => {
    expect(
      validate(doc({ type: 'boolean', default: 'yes' }), []).map((e) => e.instancePath)
    ).toContain('/settings/0/default');
    expect(
      validate(doc({ type: 'integer', default: 'one' }), []).map((e) => e.instancePath)
    ).toContain('/settings/0/default');
  });
});

describe('view rules apply only where publish validates a view (#277 review)', () => {
  // Publish validates a layout node's `view` only when its `children` is not an array: a split node's
  // stray `view` is never checked, so the schema must not check it either.
  const op = {
    id: 'op',
    version: '1.0.0',
    contract: 1,
    viewTypes: [
      {
        name: 'list',
        title: 'List',
        data: { mode: 'rows', window: 10 },
        slots: { label: { types: ['string'], required: true } },
      },
    ],
  };
  const panelWith = (layout: Doc): Doc => ({
    metadataVersion: '1.22',
    app: { id: 'a', version: '1' },
    panels: [{ id: 'p', title: 'P', layout }],
  });
  const leaf = { view: { type: 'table', table: 't' } };

  it('a split node’s stray view with a bind', () => {
    const doc = panelWith({ children: [leaf], view: { type: 'table', bind: {} } });
    expect(shown(validate(doc, []))).toBe('');
  });

  it('a split node’s stray view with settingDefaults its type does not consume', () => {
    const doc = panelWith({
      children: [leaf],
      view: { type: 'table', settingDefaults: { zzz: 1 } },
    });
    expect(shown(validate(doc, []))).toBe('');
  });

  it('a nested split’s stray pack view with no bind', () => {
    const doc = panelWith({ children: [{ children: [leaf], view: { type: 'op.list' } }] });
    expect(shown(validate(doc, [op]))).toBe('');
  });

  it('a LEAF view is still checked, at any depth', () => {
    const doc = panelWith({
      children: [{ children: [{ view: { type: 'op.list', bind: { nope: 'c' } } }] }],
    });
    expect(validate(doc, [op]).map((e) => e.instancePath)).toContain(
      '/panels/0/layout/children/0/children/0/view/bind'
    );
  });
});

describe('no pack is built in; a deployment composes finance like any pack (ADR-0046 D8)', () => {
  const FINANCE = JSON.parse(
    readFileSync(join(REPO, 'client', 'packs', 'finance', 'pack.json'), 'utf8')
  ) as unknown;
  const candle = (bind: Doc): Doc => ({
    metadataVersion: '1.22',
    app: { id: 'a', version: '1' },
    panels: [
      {
        id: 'p',
        title: 'P',
        view: {
          type: 'finance.candlestick',
          table: 'ohlc-bars',
          bind,
          config: { historyDepth: 500 },
        },
      },
    ],
  });
  const BIND = { time: 'barStart', open: 'open', high: 'high', low: 'low', close: 'close' };

  it('the published schema offers only the core view types, declared ones included (ADR-0052)', () => {
    const view = (schemaFor([])['$defs'] as Record<string, Described>)['view'];
    expect(view?.properties?.['type']?.examples).toEqual([
      'table',
      'chart',
      'form',
      'record',
      'kpi',
      'markdown',
    ]);
  });

  it('composed with the checked-in finance declaration, it offers and checks the candlestick', () => {
    const view = (schemaFor([FINANCE])['$defs'] as Record<string, Described>)['view'];
    expect(view?.properties?.['type']?.examples).toContain('finance.candlestick');
    expect(shown(validate(candle(BIND), [FINANCE]))).toBe('');
    expect(
      validate(candle({ ...BIND, nope: 'x' }), [FINANCE]).map((e) => e.instancePath)
    ).toContain('/panels/0/view/bind');
  });
});

describe('composing packs refuses what the server’s boot refuses', () => {
  const pack = (id: string): Doc => ({
    id,
    version: '1.0.0',
    contract: 1,
    viewTypes: [
      {
        name: 'list',
        title: 'List',
        data: { mode: 'rows', window: 10 },
        slots: { label: { types: ['string'], required: true } },
      },
    ],
  });

  it('a declaration that does not parse', () => {
    expect(() => schemaFor([{ id: 'Bad', version: 'x' }])).toThrow(SchemaInputError);
  });

  it('two packs with one id', () => {
    expect(() => schemaFor([pack('extra'), pack('extra')])).toThrow(
      "two panel packs declare the id 'extra'"
    );
  });
});

describe('a declared core view (ADR-0052, #278)', () => {
  const kpi = (view: Record<string, unknown>): Doc => ({
    metadataVersion: '1.32',
    app: { id: 'a', version: '1' },
    tables: [],
    panels: [
      { id: 'p', title: 'P', view: { type: 'kpi', table: 't', bind: { value: 'v' }, ...view } },
    ],
  });

  it('accepts a kpi view', () => {
    expect(shown(validate(kpi({ config: { decimals: 2 } }), []))).toBe('');
  });

  it('refuses even an EMPTY commands, as publish does (the pack closure alone would admit {})', () => {
    expect(validate(kpi({ commands: {} }), []).map((e) => e.instancePath)).toContain(
      '/panels/0/view'
    );
  });
});

describe('the markdown declared core view (#279)', () => {
  const markdown = (view: Record<string, unknown>): Doc => ({
    metadataVersion: '1.33',
    app: { id: 'a', version: '1' },
    tables: [],
    panels: [
      {
        id: 'p',
        title: 'P',
        view: { type: 'markdown', table: 't', bind: { content: 'c' }, ...view },
      },
    ],
  });

  it('accepts a markdown view with a format', () => {
    expect(shown(validate(markdown({ config: { format: 'text' } }), []))).toBe('');
  });

  it('closes its bind and config', () => {
    const paths = (doc: Doc): string[] => validate(doc, []).map((e) => e.instancePath);
    expect(paths(markdown({ bind: { content: 'c', body: 'b' } }))).not.toEqual([]);
    expect(paths(markdown({ config: { format: 'html' } }))).not.toEqual([]);
  });
});
