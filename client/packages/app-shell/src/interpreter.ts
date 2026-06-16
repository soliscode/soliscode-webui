/**
 * Application Definition interpreter (doc 05 §Metadata-driven app shell; doc 07). Turns the
 * validated metadata JSON the server serves (via METADATA_GET) into the shell's typed, queryable
 * model: the app info, the tables by id, the view catalog by id, and the menus. The server has
 * already validated references/types at publish time, so this trusts the document and reads it
 * leniently (unknown fields ignored, sensible defaults) — forward-compatible with additive changes.
 */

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
    views.set(id, interpretView(id, v, tables));
  }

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

  return { app, tables, views, menus };
}

function interpretView(id: string, v: Json, tables: Map<string, TableModel>): ViewModel {
  const config = obj(v['config']);
  const table = str(v['table']) || undefined;
  // Columns come from the view config; if omitted, default to the bound table's full schema.
  const configured = arr(config['columns']).map(obj);
  const columns: ViewColumn[] =
    configured.length > 0
      ? configured.map((c) => ({
          ref: str(c['ref']),
          format: str(c['format']) || undefined,
          flashOnChange: c['flashOnChange'] === true,
          pinned: str(c['pinned']) || undefined,
        }))
      : ((table ? tables.get(table)?.columns : undefined)?.map((c) => ({
          ref: c.id,
          flashOnChange: false,
        })) ?? []);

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
    requiredRoles: roles(v['requiredRoles']),
  };
}

/** The view catalog: every view, in document order (what menus + a catalog UI list). */
export function viewCatalog(model: AppModel): ViewModel[] {
  return [...model.views.values()];
}
