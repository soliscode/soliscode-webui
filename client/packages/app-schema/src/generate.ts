/**
 * The application-definition schema (ADR-0045 §S7, #277): the described document (`describe.ts`, which
 * constrains nothing) plus the CONSTRAINTS, each one a set publish closes at every metadata version:
 *
 *   - a pack view's `bind` (its slots; non-empty column ids; required slots present), `config` (its
 *     options, values by their rule) and `settingDefaults` (its settings, values by their declaration);
 *   - a pack view's `commands` (1.23, ADR-0048): only its declared intents, each `{ command, bind }`;
 *   - a core view's `settingDefaults` keys (the settings its type consumes), and no `bind` or `commands`;
 *   - a form view's command, named in `config.command` or at the top level (#287);
 *   - a `settings[]` entry's `default`, by type only, for the types publish checks.
 *
 * Below 1.22 publish refuses `bind`, `settingDefaults` and pack types outright, and the settings check is
 * not version-gated, so none of these can be stricter than publish at any version.
 *
 * Every conditional REQUIRES the key it tests: `if: { properties: { type: { const } } }` alone is true
 * when `type` is absent, which would apply every branch to an entry with no type (#277 design review).
 */
import {
  COLUMN_TYPES,
  parseCoreViewType,
  parsePackDeclaration,
  type PackDeclaration,
  type ViewTypeDeclaration,
} from '@soliscode/panel-sdk';

import { describedDocument, type Described } from './describe.js';
import { valueSchema, type Schema } from './values.js';

export interface SchemaInputs {
  /** The settings each CORE view type consumes, by type (`metadata/vectors/view-types/consumed-settings.json`). */
  readonly coreConsumedSettings: Readonly<Record<string, readonly string[]>>;
  /**
   * The DECLARED core view types, raw `{ since, declaration }` entries (`core-view-types.json`, ADR-0052).
   * Optional, so a 0.1.0 caller's inputs still work: without it the schema only leaves `kpi` open (laxer).
   */
  readonly coreViewTypes?: readonly unknown[];
  /** Raw `pack.json` declarations of every pack the deployment installs. */
  readonly packs: readonly unknown[];
}

export class SchemaInputError extends Error {}

/** `if` the object's `key` is `value` (and present). */
const when = (key: string, value: string): Schema => ({
  required: [key],
  properties: { [key]: { const: value } },
});

const closed = (properties: Record<string, Schema>, required: readonly string[] = []): Schema => ({
  type: 'object',
  properties,
  additionalProperties: false,
  ...(required.length > 0 ? { required } : {}),
});

function packViewRule(vt: ViewTypeDeclaration): Schema {
  const slots = Object.entries(vt.slots);
  const required = slots.filter(([, s]) => s.required).map(([name]) => name);
  const bind = closed(
    Object.fromEntries(
      slots.map(([name, s]) => [
        name,
        {
          type: 'string',
          minLength: 1,
          description: `Slot '${name}': a column of ${s.types.join(', ')}${s.required ? ' (required)' : ''}.`,
        },
      ])
    ),
    required
  );
  const config = closed(
    Object.fromEntries(vt.options.map((o) => [o.id, describe(valueSchema(o), o.title)]))
  );
  const settingDefaults = closed(
    Object.fromEntries(vt.settings.map((s) => [s.id, describe(valueSchema(s), s.title)]))
  );
  // ADR-0048 D2: only the intents the type declares, each exactly { command, bind } of strings. Below
  // 1.23 publish refuses `commands` outright, so this is never stricter than publish.
  const mapping = closed(
    {
      command: { type: 'string', minLength: 1 },
      bind: { type: 'object', additionalProperties: { type: 'string' } },
    },
    ['command', 'bind']
  );
  const commands = closed(
    Object.fromEntries(vt.commands.map((i) => [i.id, describe(mapping, i.title)]))
  );
  return {
    if: when('type', vt.type),
    then: {
      properties: { bind, config, settingDefaults, commands },
      ...(required.length > 0 ? { required: ['bind'] } : {}),
    },
  };
}

/**
 * A form view names its command in `config.command` or at the top level (#287): publish refuses one where
 * both read empty, and neither can read non-empty unless its key is present, so requiring ONE of the two
 * keys is never stricter (a present-but-blank or non-string one is publish's to refuse, not this).
 */
const FORM_COMMAND: { readonly anyOf: readonly Schema[] } = {
  anyOf: [
    { required: ['command'] },
    { required: ['config'], properties: { config: { required: ['command'] } } },
  ],
};

function coreViewRule(type: string, consumed: readonly string[]): Schema {
  return {
    if: when('type', type),
    then: {
      // Values stay open: a core view's defaults are checked against the APP's settings[], which a
      // schema cannot cross-reference.
      properties: {
        settingDefaults: closed(Object.fromEntries(consumed.map((id) => [id, true]))),
      },
      // Publish refuses `bind` on a core view, and `commands` too (ADR-0048 D2).
      not: { anyOf: [{ required: ['bind'] }, { required: ['commands'] }] },
      ...(type === 'form' ? FORM_COMMAND : {}),
    },
  };
}

/**
 * `settings[].default` by type: `SettingValues.checkDefault` skips an absent or null default and every
 * type it does not cover; `enum` is covered but its members are the SIBLING `values`, which a schema
 * cannot compare against, so it stays open too.
 */
const DEFAULT_BY_TYPE: Readonly<Record<string, Schema>> = {
  boolean: { type: ['boolean', 'null'] },
  string: { type: ['string', 'null'] },
  color: { type: ['string', 'null'] },
  integer: { type: ['number', 'null'] }, // not `integer`: an editor reads `5.0` as non-integral (values.ts)
  number: { type: ['number', 'null'] },
  duration: { type: ['number', 'null'] },
  decimal: { type: ['number', 'string', 'null'] },
};

const describe = (schema: Schema, title: string | undefined): Schema =>
  typeof schema === 'boolean' || title === undefined ? schema : { ...schema, description: title };

/** The schema for a deployment with these packs. Throws {@link SchemaInputError} as the server's boot would. */
export function appDefinitionSchema(inputs: SchemaInputs): Record<string, unknown> {
  const packs: PackDeclaration[] = [];
  const problems: string[] = [];
  inputs.packs.forEach((raw, i) => {
    const parsed = parsePackDeclaration(raw);
    if (parsed.declaration === undefined) {
      const id = (raw as { id?: unknown } | null)?.id;
      problems.push(
        `pack ${typeof id === 'string' ? `'${id}'` : `#${String(i + 1)}`}: ${parsed.errors
          .map((e) => `${e.path} ${e.message}`)
          .join('; ')}`
      );
    } else if (packs.some((p) => p.id === parsed.declaration.id)) {
      problems.push(`two panel packs declare the id '${parsed.declaration.id}'`);
    } else {
      packs.push(parsed.declaration);
    }
  });
  const declaredTypes: ViewTypeDeclaration[] = [];
  (inputs.coreViewTypes ?? []).forEach((raw, i) => {
    const parsed = parseCoreViewType(raw);
    if (parsed.viewType === undefined) {
      problems.push(
        `declared core view type #${String(i + 1)}: ${parsed.errors.map((e) => `${e.path} ${e.message}`).join('; ')}`
      );
    } else {
      declaredTypes.push(parsed.viewType.declaration);
    }
  });
  if (problems.length > 0) {
    throw new SchemaInputError(problems.join('\n'));
  }
  const coreTypes = Object.keys(inputs.coreConsumedSettings);
  const packTypes = packs.flatMap((p) => [...p.viewTypes.values()]);
  const { root, defs } = describedDocument({
    viewTypes: [
      ...coreTypes,
      ...declaredTypes.map((vt) => vt.type),
      ...packTypes.map((vt) => vt.type),
    ],
    columnTypes: COLUMN_TYPES,
    declaredOptions: declaredTypes.map((vt) => ({
      type: vt.type,
      options: vt.options.map((o) => ({
        id: o.id,
        ...(o.title !== undefined ? { title: o.title } : {}),
      })),
    })),
  });
  const rules: Schema[] = [
    ...coreTypes.map((t) => coreViewRule(t, inputs.coreConsumedSettings[t] ?? [])),
    // A declared core type takes the pack rule, and publish refuses its `commands` (ADR-0052 D2/D3).
    // Below its `since` publish refuses the type outright, so this is never stricter there.
    ...declaredTypes.map((vt) => {
      const rule = packViewRule(vt) as { if: Schema; then: Record<string, unknown> };
      return { ...rule, then: { ...rule.then, not: { required: ['commands'] } } };
    }),
    ...packTypes.map(packViewRule),
  ];
  const settings = root.properties?.['settings'] as Described;
  const panels = root.properties?.['panels'] as Described;
  const viewRules = { $ref: '#/$defs/viewRules' };
  const settingRules: Schema[] = Object.entries(DEFAULT_BY_TYPE).map(([type, schema]) => ({
    if: when('type', type),
    then: { properties: { default: schema } },
  }));
  return {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    title: 'SolisCode application definition',
    ...root,
    properties: {
      ...root.properties,
      settings: { ...settings, items: { ...(settings.items as Described), allOf: settingRules } },
      // A panel's own `view`. (A panel with both `view` and `layout` is refused by publish anyway.)
      panels: {
        ...panels,
        items: { ...(panels.items as Described), allOf: [{ properties: { view: viewRules } }] },
      },
    },
    $defs: {
      ...defs,
      // The view rules apply ONLY where publish validates a view, never through `$defs.view` itself:
      // a layout node's `view` is validated only when its `children` is not an array
      // (MetadataValidator.validateLayout), so a split node's stray `view` is never checked (#277 review).
      viewRules: { allOf: rules },
      layoutNode: {
        ...defs['layoutNode'],
        if: { required: ['children'], properties: { children: { type: 'array' } } },
        else: { properties: { view: viewRules } },
      },
    },
  };
}
