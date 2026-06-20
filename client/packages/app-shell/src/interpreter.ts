/**
 * Application Definition interpreter (doc 05 §Metadata-driven app shell; doc 07). Turns the
 * validated metadata JSON the server serves (via METADATA_GET) into the shell's typed, queryable
 * model: the app info, the tables by id, the view catalog by id, and the menus. The server has
 * already validated references/types at publish time, so this trusts the document and reads it
 * leniently (unknown fields ignored, sensible defaults) — forward-compatible with additive changes.
 */
import type {
  ColumnGroup,
  CommandDefinition,
  EditBinding,
  FieldDeclaration,
  GridSortSpec,
  ParamType,
  SoundDeclaration,
  TableColumnConfig,
  TableViewConfig,
} from '@soliscode/components';

export interface AppInfo {
  id: string;
  version: string;
  title: string;
  requiredRoles: string[];
}

export interface ColumnModel {
  id: string;
  type: string;
}

export interface TableModel {
  id: string;
  kind: 'source' | 'virtual';
  columns: ColumnModel[];
  key: string[];
  requiredRoles: string[];
}

/** A column as configured in a view (a ref into the bound table's schema, plus presentation). */
export interface ViewColumn {
  ref: string;
  format?: string;
  flashOnChange: boolean;
  pinned?: string;
}

export interface SortSpec {
  column: string;
  dir: 'asc' | 'desc';
}

export interface ViewModel {
  id: string;
  title: string;
  panelType: string;
  /** The bound table id (table panels). */
  table?: string;
  /** The bound command id (form panels). */
  command?: string;
  columns: ViewColumn[];
  defaultSort: SortSpec[];
  /**
   * The normalized grid configuration for `table` panels (columns, groups, hierarchy, editable,
   * filter/search), parsed from the view's `config` block. Undefined for non-table panels. The
   * legacy `columns`/`defaultSort` above remain for the v1 grid until SolisGrid v2 consumes this.
   */
  tableConfig?: TableViewConfig;
  requiredRoles: string[];
}

export interface MenuItem {
  type: string;
  view?: string;
  action?: string;
}

export interface MenuModel {
  id: string;
  title: string;
  items: MenuItem[];
}

/** The shell's interpreted view of an Application Definition. */
export interface AppModel {
  app: AppInfo;
  tables: Map<string, TableModel>;
  views: Map<string, ViewModel>;
  /** Commands by id, compiled for the forms engine (params + deadline + guidance). */
  commands: Map<string, CommandDefinition>;
  /** Per-event-class sound declarations (defaults + customizability) for the sound engine. */
  sounds: SoundDeclaration[];
  menus: MenuModel[];
}

interface Json {
  [key: string]: unknown;
}

function obj(value: unknown): Json {
  return typeof value === 'object' && value !== null ? (value as Json) : {};
}

function arr(value: unknown): unknown[] {
  return Array.isArray(value) ? value : [];
}

function str(value: unknown, fallback = ''): string {
  return typeof value === 'string' ? value : fallback;
}

function roles(value: unknown): string[] {
  return arr(value).filter((r): r is string => typeof r === 'string');
}

function num(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) ? value : undefined;
}

function alignOf(value: unknown): 'left' | 'right' | 'center' | undefined {
  return value === 'left' || value === 'right' || value === 'center' ? value : undefined;
}

function pinnedOf(value: unknown): 'left' | 'right' | undefined {
  return value === 'left' || value === 'right' ? value : undefined;
}

/** Parse a `{param: from}` map of strings, dropping non-string/empty entries; undefined when empty. */
function strRecord(value: unknown): Record<string, string> | undefined {
  const entries = Object.entries(obj(value))
    .map(([k, v]) => [k, str(v)] as const)
    .filter(([, v]) => v !== '');
  return entries.length > 0 ? Object.fromEntries(entries) : undefined;
}

/** Parses the Application Definition JSON into the shell's {@link AppModel}. */
export function interpret(json: string): AppModel {
  const root = obj(JSON.parse(json));
  const appNode = obj(root['app']);
  const app: AppInfo = {
    id: str(appNode['id']),
    version: str(appNode['version']),
    title: str(appNode['title'], str(appNode['id'])),
    requiredRoles: roles(appNode['requiredRoles']),
  };

  const tables = new Map<string, TableModel>();
  for (const raw of arr(root['tables'])) {
    const t = obj(raw);
    const id = str(t['id']);
    if (!id) {
      continue;
    }
    tables.set(id, {
      id,
      kind: t['type'] === 'virtual' ? 'virtual' : 'source',
      columns: arr(t['columns'])
        .map(obj)
        .filter((c) => str(c['id']) !== '')
        .map((c) => ({ id: str(c['id']), type: str(c['type']) })),
      key: roles(t['key']),
      requiredRoles: roles(t['requiredRoles']),
    });
  }

  const views = new Map<string, ViewModel>();
  for (const raw of arr(root['views'])) {
    const v = obj(raw);
    const id = str(v['id']);
    if (!id) {
      continue;
    }
    views.set(id, interpretView(id, v));
  }

  const commands = new Map<string, CommandDefinition>();
  for (const raw of arr(root['commands'])) {
    const c = obj(raw);
    const id = str(c['id']);
    if (!id) {
      continue;
    }
    commands.set(id, {
      id,
      title: str(c['title']) || undefined,
      timeoutMs: typeof c['timeoutMs'] === 'number' ? c['timeoutMs'] : 0,
      unknownOutcomeGuidance: str(c['unknownOutcomeGuidance']) || undefined,
      // Keep every declared param, even an unrecognised type: the field contract validates it as
      // "unsupported type", so a required newer-than-client param fails the form closed (forms-engine.md
      // failure modes) rather than being silently dropped and submitted incomplete.
      params: arr(c['params']).map(obj).map(interpretParam).filter((p) => p.id !== ''),
    });
  }

  // sounds[] (doc 07): { event, default, userCustomizable } → SoundDeclaration. userCustomizable is true
  // unless explicitly false (the sound map treats absent as customizable).
  const sounds: SoundDeclaration[] = arr(root['sounds'])
    .map(obj)
    .map((s) => ({
      eventClass: str(s['event']),
      asset: str(s['default']),
      userCustomizable: s['userCustomizable'] !== false,
    }))
    .filter((s) => s.eventClass !== '' && s.asset !== '');

  const menus: MenuModel[] = arr(root['menus'])
    .map(obj)
    .filter((m) => str(m['id']) !== '')
    .map((m) => ({
      id: str(m['id']),
      title: str(m['title'], str(m['id'])),
      items: arr(m['items'])
        .map(obj)
        .map((item) => ({
          type: str(item['type']),
          view: str(item['view']) || undefined,
          action: str(item['action']) || undefined,
        })),
    }));

  return { app, tables, views, commands, sounds, menus };
}

function bound(value: unknown): number | string | undefined {
  return typeof value === 'number' || typeof value === 'string' ? value : undefined;
}

/** Interpret one command parameter declaration into a {@link FieldDeclaration} for the forms engine. */
function interpretParam(p: Json): FieldDeclaration {
  return {
    id: str(p['id']),
    type: str(p['type']) as ParamType,
    required: p['required'] === true,
    values: arr(p['values']).filter((x): x is string => typeof x === 'string'),
    minimum: bound(p['minimum']),
    maximum: bound(p['maximum']),
    title: str(p['title']) || undefined,
    placeholder: str(p['placeholder']) || undefined,
    help: str(p['help']) || undefined,
    sensitive: p['sensitive'] === true,
    default: p['default'],
  };
}

function interpretView(id: string, v: Json): ViewModel {
  const config = obj(v['config']);
  const table = str(v['table']) || undefined;
  // Columns are a presentation overlay from the view config. An empty list means "render every
  // column from the runtime SUBSCRIBED schema" — which is also the only correct default for virtual
  // tables (their schema is derived from the pipeline, not a static `columns` list, doc 07).
  const columns: ViewColumn[] = arr(config['columns'])
    .map(obj)
    .filter((c) => str(c['ref']) !== '')
    .map((c) => ({
      ref: str(c['ref']),
      format: str(c['format']) || undefined,
      flashOnChange: c['flashOnChange'] === true,
      pinned: str(c['pinned']) || undefined,
    }));

  const defaultSort: SortSpec[] = arr(config['defaultSort'])
    .map(obj)
    .filter((s) => str(s['column']) !== '')
    .map((s) => ({ column: str(s['column']), dir: s['dir'] === 'desc' ? 'desc' : 'asc' }));

  return {
    id,
    title: str(v['title'], id),
    panelType: str(v['panelType']),
    table,
    command: str(config['command']) || str(v['command']) || undefined,
    columns,
    defaultSort,
    tableConfig: str(v['panelType']) === 'table' ? interpretTableConfig(config) : undefined,
    requiredRoles: roles(v['requiredRoles']),
  };
}

/** Parse a table panel's `config` block into the normalized {@link TableViewConfig} (grid v2). */
function interpretTableConfig(config: Json): TableViewConfig {
  const columns: TableColumnConfig[] = arr(config['columns'])
    .map(obj)
    .filter((c) => str(c['ref']) !== '')
    .map((c) => ({
      ref: str(c['ref']),
      title: str(c['title']) || undefined,
      format: str(c['format']) || undefined,
      width: num(c['width']),
      align: alignOf(c['align']),
      flashOnChange: c['flashOnChange'] === true,
      pinned: pinnedOf(c['pinned']),
      searchable: c['searchable'] === true,
    }));

  const columnGroups: ColumnGroup[] = arr(config['columnGroups'])
    .map(obj)
    .filter((g) => str(g['title']) !== '')
    .map((g) => ({
      title: str(g['title']),
      children: arr(g['children']).map((c) => str(c)).filter((c) => c !== ''),
    }));

  const editable: EditBinding[] = arr(config['editable'])
    .map(obj)
    .filter((e) => str(e['column']) !== '' && str(e['command']) !== '' && str(e['valueParam']) !== '')
    .map((e) => ({
      column: str(e['column']),
      command: str(e['command']),
      valueParam: str(e['valueParam']),
      params: strRecord(e['params']),
    }));

  const parentKey = str(obj(config['hierarchy'])['parentKey']);

  const defaultSort: GridSortSpec[] = arr(config['defaultSort'])
    .map(obj)
    .filter((s) => str(s['column']) !== '')
    .map((s) => ({ column: str(s['column']), dir: s['dir'] === 'desc' ? 'desc' : 'asc' }));

  return {
    columns,
    columnGroups,
    hierarchy: parentKey !== '' ? { parentKey } : undefined,
    editable,
    userFilter: config['userFilter'] === true,
    search: config['search'] === true,
    updateCadenceMs: num(config['updateCadenceMs']),
    defaultSort,
  };
}

/** The view catalog: every view, in document order (what menus + a catalog UI list). */
export function viewCatalog(model: AppModel): ViewModel[] {
  return [...model.views.values()];
}
