/**
 * A panel pack's declaration, `pack.json` (ADR-0045 D1/D3, #273): its id, version, contract major and view
 * types — slots, data feed, options and settings. Everything the shell needs to build a pack panel's feed,
 * apply its option defaults and check its bindings, and everything the server needs to validate a view of
 * its types at publish.
 *
 * The validity rule is ONE rule in two languages: this parser and the server's `PackDeclaration` both run
 * `metadata/vectors/packs/declarations.json`. Change it there first. It is strict — an unknown key is an
 * error at every level — because a typo in a declaration would otherwise drop a slot or an option silently.
 */
// The React-free entry: the shell, the build preset's consumers and the schema CLI all load this file.
import { valueMatchesDeclaration, type SettingDeclaration } from '@soliscode/settings/values';

import { own } from './slots.js';

/** The panel contract levels this shell implements (ADR-0048: feature levels of one generation). */
export const SUPPORTED_CONTRACTS: readonly number[] = [1, 2];

/** The first contract whose view types may declare command intents (ADR-0048). */
export const COMMANDS_CONTRACT = 2;

/** doc 07's column types. */
export const COLUMN_TYPES = [
  'string',
  'decimal',
  'int64',
  'float64',
  'bool',
  'timestamp',
  'bytes',
  'enum',
] as const;
export type ColumnType = (typeof COLUMN_TYPES)[number];

/**
 * The names of the declared core view types (ADR-0052): core types the framework ships on this contract,
 * which no pack may take as its id. Pinned to metadata/vectors/view-types/core-view-types.json by a test.
 */
export const DECLARED_CORE_NAMES: readonly string[] = ['kpi', 'markdown'];

const NAME = /^[a-z][a-z0-9-]*$/;
const SLOT = /^[a-zA-Z][a-zA-Z0-9]*$/;
const VERSION = /^[0-9]+\.[0-9]+\.[0-9]+$/;
/**
 * Ids a pack may not take: the core view types (incl. withdrawn), the reserved setting prefixes, and the
 * namespaces of the settings core view types consume (`grid.*`, from consumed-settings.json — a pack
 * owning one would make every app that declares `grid.flashDurationMs` unpublishable).
 */
const RESERVED_IDS = new Set([
  'grid',
  'table',
  'chart',
  'form',
  'record',
  'custom',
  'editor',
  'chrome',
  'theme',
  'dialog',
  'sound',
  // The DECLARED core types (ADR-0052 D3): their names, pinned to core-view-types.json by a test.
  ...DECLARED_CORE_NAMES,
]);
const OPTION_TYPES = new Set(['string', 'integer', 'number', 'boolean', 'enum', 'color']);
const SETTING_TYPES = new Set([
  'string',
  'integer',
  'number',
  'decimal',
  'boolean',
  'enum',
  'color',
  'duration',
]);
const SETTING_SCOPES = new Set(['global', 'app', 'panel', 'view']);
const X_TYPES = new Set(['timestamp', 'int64', 'float64', 'decimal']);
const MAX_WINDOW = 10_000;
/** Intent param types (ADR-0048 D1). */
export const INTENT_PARAM_TYPES = ['string', 'decimal', 'integer', 'boolean'] as const;
export type IntentParamType = (typeof INTENT_PARAM_TYPES)[number];
const MAX_INTENTS = 16;
const MAX_INTENT_PARAMS = 16;
/** The evaluator never reads these members (`@soliscode/expr` FORBIDDEN_KEYS), so no intent param may be one. */
const UNREADABLE_PARAM_IDS = new Set(['constructor', 'prototype']);

export interface SlotDeclaration {
  readonly types: readonly ColumnType[];
  readonly required: boolean;
}

export type DataDeclaration =
  | {
      readonly mode: 'rows';
      readonly window: number;
      readonly sort?: { readonly slot: string; readonly dir: 'asc' | 'desc' };
    }
  | {
      readonly mode: 'series';
      readonly x: string;
      readonly seriesKey?: string;
      readonly upsert: 'append' | 'byX';
      readonly downsample: 'lttb' | 'none';
    };

/** An option or a setting: the setting-declaration vocabulary (doc 07). */
export interface ValueDeclaration {
  readonly id: string;
  readonly type: string;
  readonly default?: unknown;
  readonly minimum?: number;
  readonly maximum?: number;
  readonly values?: readonly unknown[];
  readonly title?: string;
  readonly scopes?: readonly string[];
}

/** One param of a command intent: every param is required (ADR-0048 D1). */
export interface IntentParamDeclaration {
  readonly id: string;
  readonly type: IntentParamType;
}

/** A command INTENT a view type can send; the application maps it to one of its commands (ADR-0048). */
export interface IntentDeclaration {
  readonly id: string;
  readonly title: string;
  readonly params: readonly IntentParamDeclaration[];
}

export interface ViewTypeDeclaration {
  /** The qualified type, `<packId>.<name>`; a declared core type's is its bare name (ADR-0052). */
  readonly type: string;
  readonly name: string;
  readonly title: string;
  readonly data: DataDeclaration;
  readonly slots: Readonly<Record<string, SlotDeclaration>>;
  readonly options: readonly ValueDeclaration[];
  readonly settings: readonly ValueDeclaration[];
  /** The intents it can send (contract 2), in declaration order; empty when it declares none. */
  readonly commands: readonly IntentDeclaration[];
}

export interface PackDeclaration {
  readonly id: string;
  readonly version: string;
  readonly contract: number;
  /** By qualified type. */
  readonly viewTypes: ReadonlyMap<string, ViewTypeDeclaration>;
}

export interface DeclarationError {
  readonly path: string;
  readonly message: string;
}

export type ParsedDeclaration =
  | { readonly declaration: PackDeclaration; readonly errors: readonly [] }
  | { readonly declaration: undefined; readonly errors: readonly DeclarationError[] };

type Json = Record<string, unknown>;

function isObject(v: unknown): v is Json {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

function text(o: Json, key: string): string {
  const v = o[key];
  return typeof v === 'string' ? v : '';
}

/** Parse and validate a declaration. Never throws on bad input. */
export function parsePackDeclaration(root: unknown): ParsedDeclaration {
  const errors: DeclarationError[] = [];
  const err = (path: string, message: string): void => {
    errors.push({ path, message });
  };
  if (!isObject(root)) {
    return {
      declaration: undefined,
      errors: [{ path: '/', message: 'a pack declaration must be an object' }],
    };
  }
  onlyKeys(root, '', ['id', 'version', 'contract', 'viewTypes'], err);
  const id = text(root, 'id');
  if (!NAME.test(id)) {
    err('/id', `pack id must match [a-z][a-z0-9-]*: '${id}'`);
  } else if (RESERVED_IDS.has(id)) {
    err('/id', `pack id '${id}' is reserved (a core view type or a setting namespace)`);
  }
  const version = text(root, 'version');
  if (!VERSION.test(version)) {
    err('/version', `pack version must be MAJOR.MINOR.PATCH: '${version}'`);
  }
  const contractRaw = root['contract'];
  const contract = Number.isInteger(contractRaw) ? (contractRaw as number) : -1;
  if (!SUPPORTED_CONTRACTS.includes(contract)) {
    err('/contract', `unsupported panel contract: ${String(contractRaw)}`);
  }
  const viewTypes = new Map<string, ViewTypeDeclaration>();
  const list = root['viewTypes'];
  if (!Array.isArray(list) || list.length === 0) {
    err('/viewTypes', 'a pack declares at least one view type');
  } else {
    list.forEach((node: unknown, i) => {
      const vt = viewType(node, `/viewTypes/${String(i)}`, id, contract, err);
      if (vt !== undefined) {
        if (viewTypes.has(vt.type)) {
          err(`/viewTypes/${String(i)}/name`, `duplicate view type: ${vt.name}`);
        } else {
          viewTypes.set(vt.type, vt);
        }
      }
    });
  }
  if (errors.length > 0) {
    return { declaration: undefined, errors };
  }
  return { declaration: { id, version, contract, viewTypes }, errors: [] };
}

type Err = (path: string, message: string) => void;

/** A declared core view type (ADR-0052 D1): its unqualified declaration and the metadataVersion that introduces it. */
export interface CoreViewType {
  /** The metadataVersion (`major.minor`) from which publish accepts the type and the client renders it. */
  readonly since: string;
  /** Its declaration; `type` is the unqualified name. */
  readonly declaration: ViewTypeDeclaration;
}

export type ParsedCoreViewType =
  | { readonly viewType: CoreViewType; readonly errors: readonly [] }
  | { readonly viewType: undefined; readonly errors: readonly DeclarationError[] };

const SINCE = /^[0-9]+\.[0-9]+$/;

/**
 * Parse one declared core view type, `{ since, declaration }` (ADR-0052 D1). The framework's own: a pack
 * never needs it. The declaration follows the pack view-type rules, with an UNQUALIFIED type, contract 1
 * (no `commands`) and, in this release, no `settings`. Never throws on bad input.
 */
export function parseCoreViewType(entry: unknown): ParsedCoreViewType {
  const errors: DeclarationError[] = [];
  const err = (path: string, message: string): void => {
    errors.push({ path, message });
  };
  if (!isObject(entry)) {
    return {
      viewType: undefined,
      errors: [{ path: '/', message: 'a core view type must be an object' }],
    };
  }
  onlyKeys(entry, '', ['since', 'declaration'], err);
  const since = text(entry, 'since');
  if (!SINCE.test(since)) {
    err('/since', `since must be a metadataVersion MAJOR.MINOR: ${JSON.stringify(entry['since'])}`);
  }
  const node = entry['declaration'];
  if (isObject(node)) {
    const settings = node['settings'];
    if (settings !== undefined && !(Array.isArray(settings) && settings.length === 0)) {
      err('/declaration/settings', 'a declared core view type declares no settings (ADR-0052 D1)');
    }
  }
  // The name is the namespace: the settings rule never fires (none are allowed above).
  const name = isObject(node) ? text(node, 'name') : '';
  const vt = viewType(node, '/declaration', name, 1, err);
  if (vt === undefined || errors.length > 0) {
    return { viewType: undefined, errors };
  }
  return { viewType: { since, declaration: { ...vt, type: vt.name } }, errors: [] };
}

function viewType(
  node: unknown,
  base: string,
  packId: string,
  contract: number,
  err: Err
): ViewTypeDeclaration | undefined {
  if (!isObject(node)) {
    err(base, 'a view type must be an object');
    return undefined;
  }
  onlyKeys(node, base, ['name', 'title', 'data', 'slots', 'options', 'settings', 'commands'], err);
  const name = text(node, 'name');
  if (!NAME.test(name)) {
    err(`${base}/name`, `view type name must match [a-z][a-z0-9-]*: '${name}'`);
  }
  const title = text(node, 'title');
  if (title.trim() === '') {
    err(`${base}/title`, 'a view type needs a non-blank title');
  }
  const slots = slotsOf(node['slots'], `${base}/slots`, err);
  const data = dataOf(node['data'], `${base}/data`, slots, err);
  const options = declarations(node['options'], `${base}/options`, err, (d, p) => {
    option(d, p, err);
  });
  const settings = declarations(node['settings'], `${base}/settings`, err, (d, p) => {
    setting(d, p, packId, err);
  });
  const commands = intentsOf(node['commands'], `${base}/commands`, contract, err);
  if (data === undefined) {
    return undefined;
  }
  return { type: `${packId}.${name}`, name, title, data, slots, options, settings, commands };
}

function intentsOf(node: unknown, base: string, contract: number, err: Err): IntentDeclaration[] {
  const out: IntentDeclaration[] = [];
  if (node === undefined) {
    return out;
  }
  if (contract < COMMANDS_CONTRACT) {
    err(base, `command intents need panel contract ${String(COMMANDS_CONTRACT)}`);
  }
  if (!Array.isArray(node)) {
    err(base, 'must be an array');
    return out;
  }
  if (node.length > MAX_INTENTS) {
    err(base, `at most ${String(MAX_INTENTS)} intents`);
  }
  const seen = new Set<string>();
  node.forEach((raw: unknown, i) => {
    const path = `${base}/${String(i)}`;
    if (!isObject(raw)) {
      err(path, 'an intent must be an object');
      return;
    }
    onlyKeys(raw, path, ['id', 'title', 'params'], err);
    const id = text(raw, 'id');
    if (!SLOT.test(id)) {
      err(`${path}/id`, `intent id must match [a-zA-Z][a-zA-Z0-9]*: '${id}'`);
    } else if (seen.has(id)) {
      err(`${path}/id`, `duplicate intent: ${id}`);
    }
    seen.add(id);
    const title = text(raw, 'title');
    if (title.trim() === '') {
      err(`${path}/title`, 'an intent needs a non-blank title');
    }
    out.push({ id, title, params: intentParams(raw['params'], `${path}/params`, err) });
  });
  return out;
}

function intentParams(node: unknown, base: string, err: Err): IntentParamDeclaration[] {
  const out: IntentParamDeclaration[] = [];
  if (!Array.isArray(node)) {
    err(base, "an intent declares its 'params' (an array)");
    return out;
  }
  if (node.length > MAX_INTENT_PARAMS) {
    err(base, `at most ${String(MAX_INTENT_PARAMS)} params`);
  }
  const seen = new Set<string>();
  node.forEach((raw: unknown, i) => {
    const path = `${base}/${String(i)}`;
    if (!isObject(raw)) {
      err(path, 'a param must be an object');
      return;
    }
    onlyKeys(raw, path, ['id', 'type'], err);
    const id = text(raw, 'id');
    if (!SLOT.test(id)) {
      err(`${path}/id`, `param id must match [a-zA-Z][a-zA-Z0-9]*: '${id}'`);
    } else if (UNREADABLE_PARAM_IDS.has(id)) {
      err(`${path}/id`, `param id '${id}' is reserved: an expression can never read it`);
    } else if (seen.has(id)) {
      err(`${path}/id`, `duplicate param: ${id}`);
    }
    seen.add(id);
    const type = text(raw, 'type');
    if (!(INTENT_PARAM_TYPES as readonly string[]).includes(type)) {
      err(`${path}/type`, `intent param type must be one of ${INTENT_PARAM_TYPES.join(', ')}`);
      return;
    }
    out.push({ id, type: type as IntentParamType });
  });
  return out;
}

function slotsOf(node: unknown, base: string, err: Err): Record<string, SlotDeclaration> {
  // No prototype: a slot named like an Object member must be just a key (#273 review).
  const slots = Object.create(null) as Record<string, SlotDeclaration>;
  if (!isObject(node) || Object.keys(node).length === 0) {
    err(base, 'a view type declares at least one slot');
    return slots;
  }
  for (const [key, slot] of Object.entries(node)) {
    const path = `${base}/${key}`;
    if (!SLOT.test(key)) {
      err(path, `slot name must match [a-zA-Z][a-zA-Z0-9]*: '${key}'`);
    }
    if (!isObject(slot)) {
      err(path, 'a slot must be an object');
      continue;
    }
    onlyKeys(slot, path, ['types', 'required'], err);
    const types: ColumnType[] = [];
    const list = slot['types'];
    if (!Array.isArray(list) || list.length === 0) {
      err(`${path}/types`, 'a slot accepts at least one column type');
    } else {
      for (const t of list) {
        if (typeof t !== 'string' || !(COLUMN_TYPES as readonly string[]).includes(t)) {
          err(`${path}/types`, `unknown column type: ${JSON.stringify(t)}`);
        } else if (types.includes(t as ColumnType)) {
          err(`${path}/types`, `duplicate column type: ${t}`);
        } else {
          types.push(t as ColumnType);
        }
      }
    }
    const required = slot['required'];
    if (required !== undefined && typeof required !== 'boolean') {
      err(`${path}/required`, "'required' must be a boolean");
    }
    slots[key] = { types, required: required === true };
  }
  return slots;
}

function dataOf(
  node: unknown,
  base: string,
  slots: Record<string, SlotDeclaration>,
  err: Err
): DataDeclaration | undefined {
  if (!isObject(node)) {
    err(base, "a view type declares its 'data' feed");
    return undefined;
  }
  const mode = text(node, 'mode');
  if (mode === 'rows') {
    onlyKeys(node, base, ['mode', 'window', 'sort'], err);
    let window = 1000;
    const w = node['window'];
    if (w !== undefined) {
      if (!Number.isInteger(w) || (w as number) < 1 || (w as number) > MAX_WINDOW) {
        err(`${base}/window`, `window must be an integer in 1..${String(MAX_WINDOW)}`);
      } else {
        window = w as number;
      }
    }
    const sortNode = node['sort'];
    if (sortNode === undefined) {
      return { mode: 'rows', window };
    }
    if (!isObject(sortNode)) {
      err(`${base}/sort`, "'sort' must be an object");
      return { mode: 'rows', window };
    }
    onlyKeys(sortNode, `${base}/sort`, ['slot', 'dir'], err);
    const slot = text(sortNode, 'slot');
    const dir = sortNode['dir'] === undefined ? 'asc' : text(sortNode, 'dir');
    if (own(slots, slot) === undefined) {
      err(`${base}/sort/slot`, `sort names no declared slot: '${slot}'`);
    }
    if (dir !== 'asc' && dir !== 'desc') {
      err(`${base}/sort/dir`, "sort dir must be 'asc' or 'desc'");
      return { mode: 'rows', window };
    }
    return { mode: 'rows', window, sort: { slot, dir } };
  }
  if (mode === 'series') {
    onlyKeys(node, base, ['mode', 'x', 'seriesKey', 'upsert', 'downsample'], err);
    const x = text(node, 'x');
    const xSlot = own(slots, x);
    if (xSlot === undefined) {
      err(`${base}/x`, `x names no declared slot: '${x}'`);
    } else if (!xSlot.types.every((t) => X_TYPES.has(t))) {
      err(`${base}/x`, 'the x slot may accept only timestamp/int64/float64/decimal');
    }
    let seriesKey: string | undefined;
    if (node['seriesKey'] !== undefined) {
      seriesKey = text(node, 'seriesKey');
      const key = own(slots, seriesKey);
      if (key === undefined) {
        err(`${base}/seriesKey`, `seriesKey names no declared slot: '${seriesKey}'`);
      } else if (key.types.includes('bytes')) {
        err(`${base}/seriesKey`, 'the seriesKey slot may not accept bytes');
      }
    }
    const upsert = node['upsert'] === undefined ? 'append' : text(node, 'upsert');
    if (upsert !== 'append' && upsert !== 'byX') {
      err(`${base}/upsert`, "upsert must be 'append' or 'byX'");
      return undefined;
    }
    const downsample =
      node['downsample'] === undefined
        ? upsert === 'byX'
          ? 'none'
          : 'lttb'
        : text(node, 'downsample');
    if (downsample !== 'lttb' && downsample !== 'none') {
      err(`${base}/downsample`, "downsample must be 'lttb' or 'none'");
      return undefined;
    }
    if (upsert === 'byX' && downsample === 'lttb') {
      err(`${base}/downsample`, "an upsert 'byX' series cannot be downsampled (use 'none')");
    }
    return {
      mode: 'series',
      x,
      ...(seriesKey !== undefined ? { seriesKey } : {}),
      upsert,
      downsample,
    };
  }
  err(`${base}/mode`, `data mode must be 'rows' or 'series': '${mode}'`);
  return undefined;
}

function declarations(
  list: unknown,
  base: string,
  err: Err,
  check: (decl: Json, path: string) => void
): ValueDeclaration[] {
  const out: ValueDeclaration[] = [];
  if (list === undefined) {
    return out;
  }
  if (!Array.isArray(list)) {
    err(base, 'must be an array');
    return out;
  }
  const seen = new Set<string>();
  list.forEach((decl: unknown, i) => {
    const path = `${base}/${String(i)}`;
    if (!isObject(decl)) {
      err(path, 'must be an object');
      return;
    }
    check(decl, path);
    const id = text(decl, 'id');
    if (seen.has(id)) {
      err(`${path}/id`, `duplicate id: ${id}`);
    }
    seen.add(id);
    out.push(decl as unknown as ValueDeclaration);
  });
  return out;
}

function option(decl: Json, path: string, err: Err): void {
  onlyKeys(decl, path, ['id', 'type', 'default', 'minimum', 'maximum', 'values', 'title'], err);
  const id = text(decl, 'id');
  if (!SLOT.test(id)) {
    err(`${path}/id`, `option id must match [a-zA-Z][a-zA-Z0-9]*: '${id}'`);
  }
  typedValueRules(decl, path, OPTION_TYPES, err);
}

function setting(decl: Json, path: string, packId: string, err: Err): void {
  onlyKeys(
    decl,
    path,
    ['id', 'type', 'default', 'minimum', 'maximum', 'values', 'title', 'scopes'],
    err
  );
  const id = text(decl, 'id');
  if (!id.startsWith(`${packId}.`) || id.length === packId.length + 1) {
    err(`${path}/id`, `a pack setting id must be '${packId}.<name>': '${id}'`);
  }
  typedValueRules(decl, path, SETTING_TYPES, err);
  const scopes = decl['scopes'];
  if (!Array.isArray(scopes) || scopes.length === 0) {
    err(`${path}/scopes`, 'a setting needs at least one scope');
  } else {
    for (const s of scopes) {
      if (typeof s !== 'string' || !SETTING_SCOPES.has(s)) {
        err(`${path}/scopes`, `unknown scope: ${JSON.stringify(s)}`);
      }
    }
  }
}

function typedValueRules(decl: Json, path: string, allowed: ReadonlySet<string>, err: Err): void {
  const type = text(decl, 'type');
  if (!allowed.has(type)) {
    err(`${path}/type`, `type '${type}' is not allowed here`);
    return;
  }
  for (const bound of ['minimum', 'maximum']) {
    const b = decl[bound];
    if (b !== undefined && typeof b !== 'number') {
      err(`${path}/${bound}`, `${bound} must be a number`);
    }
  }
  const min = decl['minimum'];
  const max = decl['maximum'];
  if (typeof min === 'number' && typeof max === 'number' && min > max) {
    err(path, 'minimum is greater than maximum');
  }
  const values = decl['values'];
  if (type === 'enum' && (!Array.isArray(values) || values.length === 0)) {
    err(`${path}/values`, "an enum needs a non-empty 'values'");
  }
  const dflt = decl['default'];
  if (dflt !== undefined && dflt !== null && !valueMatchesDeclaration(asValueRule(decl), dflt)) {
    err(`${path}/default`, 'the default is not a valid value for this declaration');
  }
}

/** The fields of a raw declaration the value rule reads, narrowed as the interpreter narrows them. */
export function asValueRule(
  decl: Json | ValueDeclaration
): Pick<SettingDeclaration, 'type' | 'values' | 'minimum' | 'maximum'> {
  const d = decl as Json;
  const finite = (v: unknown): number | undefined =>
    typeof v === 'number' && Number.isFinite(v) ? v : undefined;
  return {
    type: (typeof d['type'] === 'string' ? d['type'] : '') as SettingDeclaration['type'],
    values: Array.isArray(d['values']) ? (d['values'] as unknown[]) : undefined,
    minimum: finite(d['minimum']),
    maximum: finite(d['maximum']),
  };
}

function onlyKeys(node: Json, base: string, allowed: readonly string[], err: Err): void {
  for (const key of Object.keys(node)) {
    if (!allowed.includes(key)) {
      err(`${base}/${key}`, `unknown key '${key}'`);
    }
  }
}
