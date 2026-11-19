/**
 * Application Definition interpreter (doc 05 §Metadata-driven app shell; doc 07). Turns the
 * validated metadata JSON the server serves (via METADATA_GET) into the shell's typed, queryable
 * model: the app info, the tables by id, the view catalog by id, and the menus. The server has
 * already validated references/types at publish time, so this trusts the document and reads it
 * leniently (unknown fields ignored, sensible defaults) — forward-compatible with additive changes.
 */
import type {
  ChartSeries,
  ChartType,
  ChartViewConfig,
  ChartXAxis,
  ColumnGroup,
  CommandDefinition,
  EditBinding,
  FieldDeclaration,
  FormLayout,
  GridSortSpec,
  IconRef,
  ParamType,
  SoundDeclaration,
  TableColumnConfig,
  TableViewConfig,
} from '@soliscode/components';
import {
  INTL_DATE_KEYS,
  INTL_EXTRA_KEYS,
  INTL_NUMBER_KEYS,
  COLUMN_TYPE,
  checkIntlOptions,
  isRenderableFormat,
  isRoundingMode,
  isSafeAssetRef,
  loadIconSet,
  type BuiltinIcon,
  type ColumnFormat,
  type FormatGrammar,
  type IntlColumnFormat,
} from '@soliscode/components';
import { formatActionId } from '@soliscode/protocol';
import { compile, memberPathsOf, referencesRoot, type CompiledExpr } from '@soliscode/expr';
import {
  SOUND_DEFAULT_SENTINEL,
  SOUND_OVERRIDE_WIDGET,
  valueMatchesDeclaration,
} from '@soliscode/settings';
import type { Scope, SettingDeclaration, SettingType } from '@soliscode/settings';
import { coreViewTypeSince } from './core-view-types.js';
import { DEFAULT_COLOR_LIGHT, DEFAULT_DENSITY, type ThemeDefinition } from '@soliscode/theme';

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

/**
 * Where a chart bound to a `last`-aggregate virtual table can read that table's PAST rows (#136).
 *
 * A single-stage `aggregate` pipeline whose aggregates are all `last` publishes, per group, the most
 * recent input row projected through `{id → of}`. So the input table's rows ARE that table's history,
 * by construction — which is why this is derived from the pipeline the document already declares
 * rather than from a `historySource` field a definition could point at a table that disagrees with.
 * Absent unless every one of those conditions holds; a consumer must still check that the columns it
 * needs are in {@link columnOf} and that its grouping matches {@link groupBy}.
 */
interface HistorySource {
  /** The aggregate's input table — one row per group per observation. */
  table: string;
  /** The aggregate's group-by columns; a chart's `seriesKey` must be the single one of these. */
  groupBy: string[];
  /** Output column id → the input column it is the `last` of (often, but not always, the same name). */
  columnOf: Record<string, string>;
  /** The shared `by` column every `last` orders on — the input's own time column. */
  orderBy: string;
}

export interface TableModel {
  id: string;
  kind: 'source' | 'virtual';
  columns: ColumnModel[];
  key: string[];
  requiredRoles: string[];
  /** Present only for a virtual table that is a pure single-stage `last` aggregate (#136). */
  historySource?: HistorySource;
  /**
   * The framework PULLS this table: it is a source table declaring `mode: "snapshot"` (1.16+).
   *
   * <p>One derived boolean with one definition, because it decides whether a control exists: false
   * for a push table and for every virtual table (whose inputs are not reachable from a refresh —
   * ADR-0035 slice 5), and false means the control is ABSENT rather than rendered-and-refused.
   */
  pull: boolean;
  /**
   * The table's declared SOURCE params (1.14+, ADR-0035) — empty for an unparameterised table.
   *
   * <p>The client needs these to tell a view param that feeds a SOURCE from one that is an ordinary
   * predicate: the first must travel as `Subscribe.params`, the second stays a filter clause. Without
   * it every view param would be folded into the filter, which is where a source never sees it.
   */
  params: TableParamModel[];
}

/**
 * One declared source param, as the client needs it.
 *
 * `column` is the join key, never `id`. A view param declares which COLUMN it scopes, and a table
 * param's column defaults to its id but need not equal it — so matching on the name would silently
 * mis-map a view param called `process` that scopes `pid`, leaving it a filter and never scoping the
 * source at all. The value then travels back under `id`, which is the name the source knows.
 */
export interface TableParamModel {
  id: string;
  column: string;
  required: boolean;
}

/**
 * Read a column's `format` (ADR-0034 §2): a bare ICU pattern, or the object form.
 *
 * Anything else — a number, an array, an object with no `pattern` — becomes `undefined` rather than an
 * error, and the column renders by its type. The client has no publish step and can meet a document
 * from a newer minor than it knows, so a format it cannot read degrades to correct-and-plain.
 */
function readColumnFormat(
  raw: unknown,
  gated: boolean,
  grammarOf: (kind: string) => FormatGrammar | undefined,
  declaredColumnType: number | undefined
): ColumnFormat | undefined {
  if (!gated) {
    return undefined; // pre-1.13: the field exists but the grammar does not (see SchemaGates.v113)
  }
  const source =
    typeof raw === 'string'
      ? { pattern: raw }
      : typeof raw === 'object' && raw !== null && !Array.isArray(raw)
        ? (raw as Record<string, unknown>)
        : undefined;
  if (source === undefined) {
    return undefined;
  }
  const intlNode = source['intl'];
  const pattern = str(source['pattern']);
  if (pattern === '' && (typeof intlNode !== 'object' || intlNode === null)) {
    return undefined;
  }
  if (source['pattern'] !== undefined && intlNode !== undefined) {
    // Exactly one shape. Tested by PRESENCE, not by a non-empty pattern: `{ pattern: "", intl: … }`
    // is still a document carrying both, and publish refuses it.
    return undefined;
  }
  // The GRAMMAR, decided HERE and carried — never re-derived at render time from the runtime type,
  // which is a question a pattern cannot answer honestly (`#,##0.00` is also a perfectly valid
  // all-literal LDML pattern, so a retyped column raises no contradiction to detect). ADR-0034 §6.
  const grammar = grammarOf(str(source['kind']));
  if (grammar === undefined) {
    return undefined; // nothing in the document can say; the column renders its type default
  }
  if (typeof intlNode === 'object' && intlNode !== null && !Array.isArray(intlNode)) {
    const intlFormat = readIntlFormat(
      intlNode as Record<string, unknown>,
      grammar,
      source,
      declaredColumnType
    );
    // Through the SAME renderability check the pattern shape takes at the bottom of this function.
    // Returning early skipped it, so an option combination `Intl` refuses — `style: 'unit'` with no
    // `unit` — survived interpretation and threw while painting a cell.
    return intlFormat !== undefined && isRenderableFormat(intlFormat) ? intlFormat : undefined;
  }
  const spec: ColumnFormat = { via: 'pattern', grammar, pattern };
  const mode = str(source['roundingMode']);
  if (mode !== '' && isRoundingMode(mode)) {
    spec.roundingMode = mode;
  }
  const currency = str(source['currency']);
  if (currency !== '') {
    spec.currency = currency;
  }
  const timeZone = str(source['timeZone']);
  if (timeZone !== '') {
    spec.timeZone = timeZone;
  }
  // A format that survives interpretation is one that will RENDER. Keeping a pattern that does not
  // parse in the grammar it was resolved as would leave the interpreted model disagreeing with the
  // screen, where it would be dropped anyway — and a model that says a column is formatted when it
  // is not is the sort of thing a later reader trusts.
  return isRenderableFormat(spec) ? spec : undefined;
}

/**
 * Read the `intl` shape (ADR-0034 §2) — the escape hatch for what a fixed pattern cannot say.
 *
 * Every key is checked against the allow-list for its GRAMMAR, so a date option on a numeric column
 * is refused here rather than handed to a constructor that would throw while painting a cell. An
 * unknown key drops the whole format rather than being ignored: a format that half-applies is a
 * column rendering something nobody asked for, and the type default is the honest answer.
 */
function readIntlFormat(
  intlNode: Record<string, unknown>,
  grammar: FormatGrammar,
  source: Record<string, unknown>,
  columnType: number | undefined
): ColumnFormat | undefined {
  const allowed = grammar === 'time' ? INTL_DATE_KEYS : INTL_NUMBER_KEYS;
  const options: Record<string, string | number | boolean> = {};
  for (const [key, value] of Object.entries(intlNode)) {
    if (INTL_EXTRA_KEYS.includes(key)) {
      continue; // ours, read below
    }
    if (!allowed.includes(key)) {
      return undefined;
    }
    if (typeof value !== 'string' && typeof value !== 'number' && typeof value !== 'boolean') {
      return undefined;
    }
    options[key] = value;
  }
  if (Object.keys(options).length === 0) {
    return undefined; // an `intl` shape that asks for nothing is not a format
  }
  // The same VALUE rules publish applies, so the client is never the more permissive of the two: a
  // document the server would refuse must not render here as something nobody asked for. `Intl`
  // itself is no help — it renders `ZZZ 1.00` for a currency that does not exist, because it only
  // checks the shape.
  if (!checkIntlOptions(options, columnType)) {
    return undefined;
  }
  // Nothing may sit BESIDE `intl` but `kind`, which publish also requires — the options are nested
  // precisely so that no key means different things depending on a sibling, and reading a top-level
  // `prefix` would reintroduce exactly that. Publish rejects such a document; the client must not
  // render it.
  for (const key of Object.keys(source)) {
    if (key !== 'intl' && key !== 'kind') {
      return undefined;
    }
  }
  const spec: IntlColumnFormat = { via: 'intl', grammar, options };
  const withExtras: Record<string, unknown> = { ...spec };
  for (const key of ['prefix', 'suffix'] as const) {
    const value = intlNode[key];
    if (value === undefined) {
      continue;
    }
    if (typeof value !== 'string' || value === '') {
      return undefined; // publish rejects a non-string; skipping it here would be more permissive
    }
    withExtras[key] = value;
  }
  const scale = intlNode['scale'];
  if (scale !== undefined) {
    if (typeof scale !== 'number' || !Number.isFinite(scale)) {
      return undefined;
    }
    if (columnType === COLUMN_TYPE.decimal) {
      return undefined; // a multiply is the one operation a decimal column exists to avoid (§6)
    }
    withExtras['scale'] = scale;
  }
  return withExtras as unknown as ColumnFormat;
}

/**
 * The column's declared type as a protocol ordinal, or `undefined` where the document cannot say.
 *
 * The `intl` rules that turn on a column being `DECIMAL` (§6's exactness refusals) need the type as
 * the renderer names it, not as the document spells it.
 */
function declaredTypeOf(table: TableModel | undefined, ref: string): number | undefined {
  const type = table?.kind === 'source' ? table.columns.find((c) => c.id === ref)?.type : undefined;
  switch (type) {
    case 'int64':
      return COLUMN_TYPE.int64;
    case 'float64':
      return COLUMN_TYPE.float64;
    case 'decimal':
      return COLUMN_TYPE.decimal;
    case 'timestamp':
      return COLUMN_TYPE.timestamp;
    default:
      return undefined;
  }
}

/**
 * Which grammar a column's `format` is written in, from the bound table (ADR-0034 §6).
 *
 * A **source** table declares the column's type, and that answers it — except on `int64`, where
 * epoch microseconds in an integer column is a real thing and the type genuinely does not say, so
 * `kind: "time"` is the author's override. A **virtual** table's output schema is derived, so nobody
 * can infer it and `kind` is required; the client trusts what publish demanded.
 *
 * `undefined` means "nothing here can say", and the column falls back to its type default rather
 * than to a guess. This is the same route `validateGauge` and the chart history source already take
 * to a declared column type, which is why no field needs stamping onto the wire.
 */
function grammarResolver(
  table: TableModel | undefined,
  ref: string
): (kind: string) => FormatGrammar | undefined {
  return (kind) => {
    const declared = kind === 'number' || kind === 'time' ? kind : undefined;
    if (table === undefined) {
      return undefined;
    }
    if (table.kind === 'virtual') {
      return declared; // only `kind` can answer, and publish requires it
    }
    const type = table.columns.find((c) => c.id === ref)?.type;
    if (type === undefined) {
      return undefined; // a ref that does not resolve
    }
    // `int64` is the one type where a `kind` adds something the declaration does not carry: epoch
    // microseconds in an integer column is real, and the type genuinely does not say.
    if (type === 'int64') {
      return declared === undefined || declared === 'time' ? (declared ?? 'number') : undefined;
    }
    // Anywhere else a `kind` is refused rather than ignored, because publish refuses it — and the
    // client being the MORE permissive of the two is the drift that matters: a document the server
    // would never accept would render here, and whatever it rendered would be nobody's intent. A
    // contradicting `kind` reaching this point is a document out of contract, so the column falls
    // back to its type default.
    if (declared !== undefined) {
      return undefined;
    }
    if (type === 'timestamp') {
      return 'time';
    }
    if (type === 'float64' || type === 'decimal') {
      return 'number';
    }
    return undefined; // a string/bool/enum/bytes column
  };
}

/** A column as configured in a view (a ref into the bound table's schema, plus presentation). */
export interface ViewColumn {
  ref: string;
  format?: ColumnFormat;
  flashOnChange: boolean;
  pinned?: string;
}

export interface SortSpec {
  column: string;
  dir: 'asc' | 'desc';
}

/** A panel-linking emit rule (ADR-0016): on `trigger`, broadcast `type` built from `fields` (ctxPath ← column). */
export interface EmitRule {
  /** MVP: `'selection'` (user row/point selection). */
  trigger: string;
  /** The FDC3 / app-declared context type to broadcast (`fdc3.*` | `org.soliscode.*`). */
  type: string;
  /** Context-path ← table-column map (e.g. `{ 'id.ticker': 'symbol' }`). */
  fields: Record<string, string>;
}

/** A panel-linking consume rule (ADR-0016): on an incoming `type`, apply `reaction` over `fields`. */
export interface ConsumeRule {
  type: string;
  /**
   * How the view reacts to the context.
   *
   * `filter`/`resubscribe`/`highlight` are non-persistent overlays over the view's own data. The
   * fourth, `parameter` (ADR-0033), writes the view's declared {@link ViewModel.params} instead —
   * which is why its `fields` map reads in a different NAMESPACE, and why the reaction name is what
   * says so.
   */
  reaction: 'filter' | 'resubscribe' | 'highlight' | 'parameter';
  /**
   * Target ← context-path.
   *
   * The left-hand side is a table COLUMN for the three overlay reactions (`{ 'symbol': 'id.ticker' }`)
   * and a declared PARAM name for `parameter` (`{ 'pid': 'id.pid' }`). Same direction, different
   * namespace; publish-time validation checks each against the right one.
   */
  fields: Record<string, string>;
  /**
   * `'keep'` when cutting the panel's last source of this type leaves the overlay showing its last
   * scope (ADR-0050, 1.25). Present only where publish accepts it — a `resubscribe` rule of a chart or
   * pack view in a 1.25+ document — so an absent value is `clear`, today's behaviour.
   */
  onUnlink?: 'keep';
}

/**
 * One declared view PARAMETER (ADR-0033; on a table view from 1.15, ADR-0035): named state that
 * scopes the view's subscription.
 *
 * `scopes` names a column on the view's own bound table; the param's value scopes the subscription
 * to `<column> = <value>`, as a source param or a filter clause on a fresh SUBSCRIBE
 * (`splitViewScope`), never a `SUBSCRIBE_UPDATE`. There is deliberately no `default`: an arbitrary
 * starting row is a wrong answer that looks like a right one. A control (`params.<name>.control`)
 * arrives at metadataVersion 1.12, and renders on record and scoped table views (#323).
 */
export interface ViewParam {
  scopes: string;
  /**
   * The control that lets a user set this param directly (ADR-0033 §2, metadataVersion 1.12).
   *
   * Absent ⇒ the param is **link-driven only**, which is a legitimate panel: the detail view that
   * follows a list and offers no local choice.
   */
  control?: ParamControl;
}

/**
 * A view parameter's user-facing control (ADR-0033 §2).
 *
 * It writes the SAME slot a `parameter` reaction writes and renders that slot's value, which is what
 * makes "an incoming link moves the dropdown" a consequence rather than a feature — see
 * {@link ViewParam}.
 */
interface ParamControl {
  kind: 'dropdown';
  label: string;
  /** Where the choices come from: a column of a table, which need not be the view's own. */
  from: ParamChoiceSource;
}

/**
 * A control's choice list, read from a table column.
 *
 * `orderBy` and `limit` are REQUIRED, not optional with defaults: this is a real subscription, the
 * data layer has no column projection so its rows arrive whole, and an unbounded list over a
 * 10 000-row table is a data-plane cost hidden inside a UI control. Requiring both makes the cost
 * authored rather than defaulted.
 */
export interface ParamChoiceSource {
  table: string;
  /** The column supplying each option's VALUE — what the param is set to. */
  value: string;
  /** The column supplying each option's LABEL — what the user reads. */
  label: string;
  orderBy: { column: string; direction: 'asc' | 'desc' };
  limit: number;
}

/** A view's panel-linking bindings (ADR-0016): what it emits and how it consumes context. */
export interface LinkBinding {
  emits: EmitRule[];
  consumes: ConsumeRule[];
}

/** A top-level app-declared custom context type (`org.soliscode.*`) and its field types (doc 07). */
export interface ContextTypeDecl {
  type: string;
  fields: Record<string, string>;
}

/**
 * A VIEW: one typed content widget (table/form/chart/…) bound to a table/command, living inside a
 * panel's layout. `id` is unique WITHIN its panel (it keys the view's persisted state + linking).
 */
export interface ViewModel {
  id: string;
  /** The content type: table | form | chart | editor | custom (was the old top-level `panelType`). */
  type: string;
  /** The bound table id (table views). */
  table?: string;
  /**
   * The bound table's declared KEY columns (table views), resolved at interpret time.
   *
   * Carried on the view because the emitter needs it and cannot reach a `TableModel`: `mountPanel`
   * and `mountViewContent` receive a `PanelModel` and a `ViewModel`, never the app model. A panel
   * event reports `row.fields` — the key columns paired with their values — because `row.key` is a
   * server-internal encoding (ADR-0032), and knowing WHICH columns form the key is the only way to
   * read one back.
   */
  keyColumns?: readonly string[];
  /**
   * The bound table's declared SOURCE params (ADR-0035), carried onto the view so the mount can tell
   * a view param that feeds a SOURCE from one that is an ordinary predicate.
   *
   * Copied here for the same reason {@link keyColumns} is: the mount has a view, not the table map,
   * and a view param that quietly stayed a filter would leave the source never told what to load —
   * a scope that looks applied and is not.
   */
  sourceParams?: readonly TableParamModel[];
  /** The bound command id (form views). */
  command?: string;
  /** A form view's 1.34 config (ADR-0055 D5-D7); absent below 1.34 and on other view types. */
  form?: FormViewConfig;
  columns: ViewColumn[];
  defaultSort: SortSpec[];
  /**
   * The normalized grid configuration for `table` views (columns, groups, hierarchy, editable,
   * filter/search), parsed from the view's `config` block. Undefined for non-table views.
   */
  tableConfig?: TableViewConfig;
  /**
   * The normalized chart configuration for `chart` views (chart type, series bindings, x-axis,
   * history/cadence), parsed from the view's `config` block. Undefined for non-chart views.
   */
  chartConfig?: ChartViewConfig;
  /**
   * The view's DECLARED display title, undefined when the metadata declares none (#131). Its
   * presence IS the caption predicate: a multi-view panel captions each leaf that has one
   * (layout-and-windowing T15–T19), and the view `id` is never shown to the user. Diagnostics
   * that need a name for every view read `title ?? id`. A blank or non-string title parses as
   * undefined, mirroring the server's publish reject (doc 07).
   */
  title?: string;
  /**
   * The view's declared PARAMETERS (ADR-0033, metadataVersion 1.11) — named state that scopes this
   * view's subscription, written by a `parameter` consume reaction (and, from 1.12, by a control).
   *
   * `record` views only, which is a publish-time rule and a parse-time one: a param on a `table`
   * view would have to compose with that view's user filter, its search box and its link overlays,
   * and the composition is deliberately not specified until something needs it (ADR-0033 §5).
   */
  params?: Record<string, ViewParam>;
  /** Panel-linking bindings (ADR-0016): emit/consume context. Undefined when the view declares none. */
  linking?: LinkBinding;
  /**
   * Where this chart can read its own past points (#136), resolved from the bound table's
   * {@link HistorySource}. Present only when the backfill is provably the same series — see
   * {@link chartHistoryBinding}. Undefined ⇒ the chart accrues points live, exactly as before.
   */
  chartHistory?: ChartHistoryBinding;
  /**
   * 1.22 (ADR-0045 D5, #273): a PACK view's slot → column map. Non-string entries are dropped (publish
   * refuses them). The shell applies it, so the pack reads slots, never columns.
   */
  bind?: Readonly<Record<string, string>>;
  /** 1.22: a PACK view's raw `config` (option id → value); defaults and checks come from its declaration. */
  options?: Readonly<Record<string, unknown>>;
  /** 1.22 (D7): the author's defaults for settings this view consumes; resolved per PANEL. */
  settingDefaults?: Readonly<Record<string, unknown>>;
  /**
   * A DECLARED core view (ADR-0052 D4): its type is a declared core type and the document is at or above
   * that type's `since`. It then takes `bind`/`options` and mounts on the pack path; below `since` the
   * type is unknown to this client.
   */
  coreDeclared?: true;
  /**
   * 1.23 (ADR-0048 D2, #299): a PACK view's command mappings, by intent. Each maps one of the view
   * type's declared intents to an application command, binding the command's params with expressions
   * over the one root `intent`. A malformed entry is dropped (that intent is then unavailable).
   */
  commands?: Readonly<Record<string, PackCommandMapping>>;
}

/** A form view's sections, `onSuccess`, and the row it edits (1.34, ADR-0055 D5-D7). */
interface FormViewConfig {
  /** Sections and columns; absent when undeclared or malformed (the default layout, D10). */
  readonly layout?: FormLayout;
  /** `keep` (default) | `reset` | `close`; an unknown value, or `close` on a shared panel, is `keep`. */
  readonly onSuccess: 'keep' | 'reset' | 'close';
  /** A form that edits one row: command param → the column it loads from. */
  readonly load?: Readonly<Record<string, string>>;
  /**
   * Present when the row binding (`table`, `params`, `load`) is partial or malformed: the view renders a
   * problem, never an empty amend form (D10).
   */
  readonly invalidRowBinding?: string;
}

/** One intent's mapping onto an application command (ADR-0048 D2). */
interface PackCommandMapping {
  readonly command: string;
  /** Command param → expression over `intent`. */
  readonly bind: Readonly<Record<string, CompiledExpr>>;
}

/**
 * A chart's resolved history backfill (#136): which table to read once, how to order it, and which of
 * ITS columns carry the chart's x, its seriesKey, and each series' y. Resolved at interpret time
 * because that is where the chart config and the table declarations are both in scope; the mount just
 * reads it.
 */
export interface ChartHistoryBinding {
  table: string;
  /** Sort this DESC to take the NEWEST rows within the server's viewport cap. */
  orderColumn: string;
  /** The history column carrying the chart's x value. */
  xColumn: string;
  /** The history column carrying the seriesKey value (the aggregate's group-by). */
  seriesKeyColumn: string;
  /** Chart series column → the history column carrying it. */
  columnFor: Record<string, string>;
}

/**
 * A panel's intra-panel arrangement of views, fixed by the app (the user docks panels but can't
 * rearrange views within one). A leaf holds one view; a split lays children out in a row/column with
 * relative {@link SizedNode.size} weights. Rendered as a non-interactive nested flex layout.
 */
export type LayoutNode =
  | { kind: 'view'; view: ViewModel }
  | { kind: 'split'; direction: 'row' | 'column'; children: SizedNode[] };

export interface SizedNode {
  /** Relative flex weight within the parent split (default 1). */
  size: number;
  node: LayoutNode;
}

/** A PANEL: the user-dockable unit (one Dockview panel). Its layout of views is app-arranged. */
export interface PanelModel {
  id: string;
  title: string;
  /** Catalog presentation (ADR-0022): registry token / safe asset ref, shown by the catalog dialog. */
  icon?: IconRef;
  /** Catalog presentation (ADR-0022): hover text in the catalog dialog. */
  description?: string;
  layout: LayoutNode;
  requiredRoles: string[];
  /**
   * FDC3 `listensFor` (ADR-0016 Phase 2, #69): the intent names this panel services. The intent resolver
   * opens a handler panel when its name is raised. A plain name list for the MVP (context-type filtering is
   * a documented follow-up) — a later version can widen an entry to `{ name, contexts }` without a break.
   */
  intents: string[];
}

/**
 * Where an {@link ActionModel} points (ADR-0019). `openPanel`/`builtin` navigate/run a framework function;
 * a `command` target opens the command's form prefilled from `bind` (B5a, `mode: "form"` only — `submit`
 * is deferred and dropped). `bulk: "per-row"` fans the command out over the selection (one call per row,
 * B4a-2); `bulk: "array"` (#67 slice 3) binds the selection into one command's `list` param and opens that
 * command's form prefilled (one submission, not N); absent = single-target. An unknown bulk mode fails
 * closed. An `intent` target dispatches through the in-app intent resolver
 * (ADR-0016 Phase 2, #69): the FDC3 `raiseIntent` operation over the panels that declare they handle it.
 */
export type ActionTarget =
  | { kind: 'builtin'; action: string }
  | { kind: 'openPanel'; panel: string }
  | {
      kind: 'command';
      command: string;
      bind?: Record<string, CompiledExpr>;
      bulk?: 'per-row' | 'array';
      /**
       * How the command is invoked (ADR-0019; ADR-0029 §9b): `form` opens the command's form prefilled
       * from `bind`, `submit` binds and submits directly.
       *
       * Normalised, never absent — an omitted `mode` is `form`, which is what every published document
       * has meant so far.
       */
      mode: 'form' | 'submit';
      /**
       * A confirmation question shown before a `submit` (ADR-0029 §9b), with `{selection.count}` /
       * `{row.key}` / `{row.<column-id>}` placeholders resolved against the invocation snapshot.
       *
       * `submit` only: under `form` it would gate opening the form rather than submitting the command,
       * which is a question in front of a question. Publish rejects that, and so does this.
       */
      confirm?: string;
      /**
       * A dropdown's chosen param (ADR-0029 §3): the ONE param the user supplies by picking a value.
       * Present only for `control: "dropdown"`, and validated against the command's declaration —
       * the param must exist, be `enum`-typed with a non-empty `values[]`, and be the only one the
       * action leaves unbound.
       */
      param?: string;
    }
  | { kind: 'intent'; intent: string; context?: IntentContext }
  /**
   * A settings-backed toggle (ADR-0029 §2). Metadata declares **no** `target` for one of these —
   * flipping the setting is the whole action — but the MODEL carries a real target anyway, so every
   * consumer keeps an exhaustive `target.kind` switch and nothing has to handle a targetless action.
   * The metadata rule is about authoring; the model is about totality.
   */
  | {
      kind: 'setting';
      setting: string;
      /**
       * The scope the toggle reads and writes, RESOLVED at interpret time from the scope the action was
       * declared at (see `settingScopeForAction`). Carried on the target so the dispatcher needs neither
       * the action's scope nor a wider signature — and so a row-scope settings toggle, which has no
       * scope to resolve to, cannot exist as a model at all.
       */
      scope: Scope;
    };

/**
 * FDC3 Context Data attached to an `intent` target (ADR-0016 Phase 2, #69) — a typed structured-clone-safe
 * object carried verbatim (never a compiled expression). FDC3 requires a non-empty string `type` discriminator
 * (`fdc3.instrument`, `org.soliscode.*`, …); a "no context" intent simply omits it. Delivery of the context
 * INTO the resolved view is a deferred follow-up; the MVP resolves + opens + audits it (never silently drops).
 */
export interface IntentContext {
  type: string;
  [field: string]: unknown;
}

/** A view/row action's selection requirement (ADR-0019, Phase B): how many rows must be selected. */
export interface SelectionSpec {
  mode: 'single' | 'multi';
  min?: number;
  max?: number;
}

/**
 * A scoped affordance (ADR-0019): a top-level/panel/view/row `actions[]` entry, or an action the
 * framework lowers a `menus[]` item into. Carries a total presentation (`label` + optional
 * `icon`/`description`) so any surface renders it through the `LabeledAction` primitive. Phase B adds
 * the compiled `enabledWhen`/`visibleWhen` guards (a parse error drops the action) + presentation hints.
 */
/** The control types an action may render as (ADR-0029 §1). */
type ActionControl = 'button' | 'toggle' | 'dropdown';

/**
 * Where a toggle reads its current state (ADR-0029 §2). Exactly one form, and the form determines
 * whether a `target` is required: flipping a setting **is** the whole action, so a settings-backed
 * toggle declares no target, while a data-backed one must.
 *
 * Slice 1a implements the `setting` form only; `when` and `table` are parsed and their actions dropped
 * until 1b, so a document declaring them degrades to a missing control rather than a dead one.
 */
type ToggleState =
  | { kind: 'setting'; setting: string }
  | { kind: 'when'; when: CompiledExpr }
  | {
      kind: 'table';
      table: string;
      key: CompiledExpr;
      column: string;
      /**
       * The table's single declared key column, resolved here so the runtime never re-derives it —
       * the same derivation the gauge's single-value binding already does, and for the same reason:
       * the membership filter IS the binding, so the column it filters on cannot be a guess.
       */
      keyColumn: string;
    };

export interface ActionModel {
  id: string;
  /**
   * The SCOPE-QUALIFIED id this action is known by on the wire (ADR-0029 §7) — e.g.
   * `row:panel.prices/view0#row-order`. Absent when the action, its panel or its view cannot be
   * spelled unambiguously under the shared grammar, or for a menu-lowered action.
   */
  scopedId?: string;
  /**
   * The table of the view that DECLARES this action, for a view- or row-scoped one. It is what a §7
   * request must name: the server proves a selection's table against the declaring view's, so sending
   * anything else — including nothing, alongside selection keys — is refused.
   */
  subjectTable?: string;
  label: string;
  icon?: IconRef;
  description?: string;
  target: ActionTarget;
  /** Compiled guard (`@soliscode/expr`): the affordance is enabled only when it evaluates truthy. */
  enabledWhen?: CompiledExpr;
  /** Compiled guard: the affordance is shown only when it evaluates truthy. */
  visibleWhen?: CompiledExpr;
  /** View/row scope selection requirement. */
  selection?: SelectionSpec;
  /**
   * The control this action renders as (ADR-0029 §1). Absent ⇒ `button`, so every action declared
   * before this existed keeps its meaning.
   *
   * **Only a button collects parameters.** A toggle carries its state and a dropdown its selected
   * value, so neither ever opens a form — which is what keeps each control type from needing its own
   * invocation model, and turns "this toggle's command has an unfilled required param" into a publish
   * error rather than a runtime dead end.
   */
  control?: ActionControl;
  /**
   * A data-backed toggle's state source (ADR-0029 §2). Absent on a button, a dropdown, and a
   * settings-backed toggle — the last reads and writes through its `setting` target instead, so a
   * second copy here would be two places to disagree about one value.
   */
  state?: ToggleState;
  /**
   * A dropdown's declared value set (ADR-0029 §3), resolved from the target command's `param` at
   * interpret time. Present exactly when `control === 'dropdown'` — the interpreter drops any
   * dropdown whose param is unusable, so an empty or absent set here is not a state a surface has to
   * handle.
   */
  choiceValues?: string[];
  /**
   * A dropdown that asks the SERVER what its values are, when it opens (ADR-0029 §3/§7).
   *
   * It replaces the value set shown to the user for that opening, never the param's declared TYPE —
   * so `choiceValues` above is still required and still what publish-time `bind` validation checks
   * against. A deployment whose server does not advertise the capability falls back to it.
   */
  optionsFromServer?: boolean;
  /**
   * A toggle's two glyphs (ADR-0029 §4). Exclusive with {@link icon} **by control type**: a toggle
   * declares `icons`, a button or dropdown declares `icon`, and using the wrong one drops the action
   * rather than silently rendering one glyph in both states.
   */
  icons?: { on: IconRef; off: IconRef };
  /**
   * Where a surface places the affordance. `menu | context | row-inline` at every version, plus the
   * retired `toolbar | overflow` in a =<1.8 document — those two are dropped at 1.9, where `toolbars`
   * replaces them.
   */
  placement?: string;
  /**
   * A `/`-separated menu path (e.g. `Market/Blotter`), REQUIRED from metadataVersion 1.9.
   *
   * Position and identity, never the rendered text: `label` is the string a user reads on every
   * surface. ADR-0019's own example had the two disagreeing, which is how a field acquires two
   * spellings one of which the renderer ignores (ADR-0029 §5 as gated).
   */
  menuLocation?: string;
  /** 1.9+: the sort key an item groups under; groups sort lexicographically, ungrouped last. */
  menuGroup?: string;
  /** 1.9+: the sort position within a group; unordered items sort last, then by nearest scope. */
  menuOrder?: number;
  /** Promote to a visible button vs the overflow menu. Retired at 1.9; dropped from a 1.9 document. */
  primary?: boolean;
  /**
   * Per-container toolbar membership (ADR-0029 §6), 1.9+. Both states make the action **pinnable** in
   * that container — which is what the pin editor offers — and `pinned` additionally seeds the
   * container's emitted default list. Absent means not pinnable there, which is the default.
   */
  toolbars?: Readonly<Record<string, 'pinned' | 'available'>>;
  /**
   * True when this action came from a metadataVersion 1.9+ document, so the pin model governs its
   * toolbar membership and `menuLocation` no longer bars it from a surface.
   *
   * Carried on the MODEL rather than read from the document at each surface deliberately: `toolbarSlot`
   * and `showsInRowMenu` are pure functions of a ScopedAction, used from three call sites, and threading
   * a version flag to each is how one surface ends up gated and another does not.
   */
  pinModel?: boolean;
  /**
   * Roles the user must have for this action (#68). A CLIENT-SIDE HIDE HINT only, carried for symmetry — it
   * is NOT used to filter here: the server entitlement-filters metadata DELIVERY so a non-permitted action
   * never reaches the client (doc 09; the server response is authoritative). Absent ⇒ any authenticated user.
   */
  requiredRoles?: string[];
}

/**
 * Where an action is declared (ADR-0019). `global`/`panel`/`view`/`row` form the surface inheritance
 * chain (row ▷ view ▷ panel ▷ global); `menu` is the internal bucket for `menus[]`-lowered actions,
 * which are **menu-only** and never inherited into a panel/view/row surface.
 */
export type ActionScope =
  | { kind: 'global' }
  | { kind: 'menu' }
  | { kind: 'panel'; panelId: string }
  | { kind: 'view'; panelId: string; viewId: string }
  | { kind: 'row'; panelId: string; viewId: string };

function scopeKey(scope: ActionScope): string {
  switch (scope.kind) {
    case 'global':
    case 'menu':
      return scope.kind;
    case 'panel':
      return `panel:${scope.panelId}`;
    case 'view':
      return `view:${scope.panelId}/${scope.viewId}`;
    case 'row':
      return `row:${scope.panelId}/${scope.viewId}`;
  }
}

/** The scopes a surface at `scope` inherits, nearest first (row ▷ view ▷ panel ▷ global); menu inherits nothing. */
function inheritanceChain(scope: ActionScope): ActionScope[] {
  switch (scope.kind) {
    case 'global':
      return [{ kind: 'global' }];
    case 'menu':
      return [];
    case 'panel':
      return [scope, { kind: 'global' }];
    case 'view':
      return [scope, { kind: 'panel', panelId: scope.panelId }, { kind: 'global' }];
    case 'row':
      return [
        scope,
        { kind: 'view', panelId: scope.panelId, viewId: scope.viewId },
        { kind: 'panel', panelId: scope.panelId },
        { kind: 'global' },
      ];
  }
}

/**
 * The scoped action catalog (ADR-0019). Built per-model by the interpreter from the top-level/panel/view/
 * row `actions[]` and the lowered `menus[]` items. Registration is **first-wins per scope** (a duplicate
 * id within a scope is dropped — the server validator rejects it; the client drops defensively). A surface
 * reads {@link resolve} — the inherited union up its scope chain, nearest-scope-winning on a duplicate id.
 */
export class ActionRegistry {
  private readonly byScope = new Map<string, ActionModel[]>();
  // `menu`- and `global`-scope ids share no namespace (`legacy-menu:` is reserved), so a flat id lookup
  // is unambiguous — it backs the menu bar's `get(actionId)` resolution.
  private readonly byId = new Map<string, ActionModel>();
  /**
   * Every registration, in order, and the all-scopes `scopedId` index.
   *
   * `byId` above deliberately holds only menu- and global-scope ids, which is right for the menu bar and
   * useless for a pin list: a pin entry names an action at ANY scope, by its scope-qualified wire id.
   * Resolving one through a surface's `resolveWithScope` map instead would be worse than useless —
   * that map is keyed by BARE id with nearest-scope winning, so a pin naming a panel action could
   * silently bind to a different, nearer action of the same name and invoke another command.
   */
  private readonly registrations: { scope: ActionScope; action: ActionModel }[] = [];
  private readonly byScopedId = new Map<string, { scope: ActionScope; action: ActionModel }>();

  /** Register `action` at `scope`; returns false (keeping the incumbent) if that id is already at that scope. */
  register(scope: ActionScope, action: ActionModel): boolean {
    const key = scopeKey(scope);
    const list = this.byScope.get(key) ?? [];
    if (list.some((a) => a.id === action.id)) {
      return false;
    }
    list.push(action);
    this.byScope.set(key, list);
    this.registrations.push({ scope, action });
    if (action.scopedId !== undefined) {
      this.byScopedId.set(action.scopedId, { scope, action });
    }
    if (scope.kind === 'menu' || scope.kind === 'global') {
      this.byId.set(action.id, action);
    }
    return true;
  }

  /** Resolve a menu-lowered or top-level global action by id (used to render a menu item). */
  get(id: string): ActionModel | undefined {
    return this.byId.get(id);
  }

  /**
   * Resolve by EXACT scope-qualified wire id, across every scope — what a pin entry names.
   *
   * Exact is the whole point: an entry matches one action identity, and where a nearer same-name action
   * has shadowed it on some surface the entry is skipped there, never re-bound to the shadow.
   */
  getScoped(scopedId: string): { scope: ActionScope; action: ActionModel } | undefined {
    return this.byScopedId.get(scopedId);
  }

  /** Every registration, in document order — the source for each container's default pin list. */
  all(): readonly { scope: ActionScope; action: ActionModel }[] {
    return this.registrations;
  }

  /** Actions declared exactly at `scope`, in document order. */
  atScope(scope: ActionScope): ActionModel[] {
    return this.byScope.get(scopeKey(scope)) ?? [];
  }

  /**
   * The actions a surface at `scope` shows, each TAGGED with the scope it was declared at — the inherited
   * union up the chain, nearest-scope winning on a duplicate id. A surface uses the tag to place inherited
   * vs own-scope actions (e.g. a toolbar shows its own view actions but only explicitly-placed inherited
   * ones). Excludes menu-lowered actions (they render only in the menu bar).
   */
  resolveWithScope(scope: ActionScope): { action: ActionModel; scope: ActionScope['kind'] }[] {
    const seen = new Set<string>();
    const out: { action: ActionModel; scope: ActionScope['kind'] }[] = [];
    for (const s of inheritanceChain(scope)) {
      for (const action of this.atScope(s)) {
        if (!seen.has(action.id)) {
          seen.add(action.id);
          out.push({ action, scope: s.kind });
        }
      }
    }
    return out;
  }

  /** The inherited-union actions for a surface at `scope` (see {@link resolveWithScope}), tags dropped. */
  resolve(scope: ActionScope): ActionModel[] {
    return this.resolveWithScope(scope).map((entry) => entry.action);
  }
}

export interface MenuItem {
  /** `builtin` | `separator` | (unknown → not rendered; `open-panel` items are dropped, ADR-0022). */
  type: string;
  /** For an actionable item, the id of its lowered action (resolve via {@link AppModel.actions}); undefined for separators / unrenderable items. */
  actionId?: string;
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
  /** Panels by id (the dockable units); each holds a layout of views. */
  panels: Map<string, PanelModel>;
  /** Commands by id, compiled for the forms engine (params + deadline + guidance). */
  commands: Map<string, CommandDefinition>;
  /** Per-event-class sound declarations (defaults + customizability) for the sound engine. */
  sounds: SoundDeclaration[];
  /** App-declared setting declarations (doc 07 top-level `settings[]`); registered with SettingsService. */
  settings: SettingDeclaration[];
  menus: MenuModel[];
  /** The global action catalog (ADR-0019): metadata `actions[]` + the actions lowered from menu items. */
  actions: ActionRegistry;
  /** App-defined color/density themes (overlay the built-in base sets); registered with the engine. */
  themes: ThemeDefinition[];
  /** App-designated default theme ids per axis (doc 07 `defaultThemes`); fall back to built-ins. */
  defaultThemes: { light?: string; dark?: string; density?: string };
  /** App-declared custom context types for panel linking (`org.soliscode.*`; ADR-0016, doc 07). */
  contextTypes: ContextTypeDecl[];
  /**
   * 1.24 (ADR-0049): what a user's FIRST RUN opens, and the direct links it seeds. Undefined when the
   * app declares none (a first run then opens nothing, as before).
   */
  defaultWorkspace?: DefaultWorkspace;
  /** 1.24 (ADR-0049): the app asked for the framework's panel-event log (`chrome.eventLog`). */
  eventLog: boolean;
}

/** A first run's panels (in order) and its direct links, `{ sink: [source, …] }` (ADR-0049 D1). */
interface DefaultWorkspace {
  readonly panels: readonly string[];
  readonly links: Readonly<Record<string, readonly string[]>>;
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

/** True for a whitespace-only (or empty) string — mirrors the server's `isBlank()` so the client's
 *  fail-closed drops match the server's rejects on unvalidated/local metadata (#69). */
function isBlank(value: string): boolean {
  return value.trim() === '';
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

// `action` (ADR-0023) is deliberately ABSENT: it is framework-only — a metadata-declared action
// would be a second action mechanism outside ADR-0019 — so app settings[] declaring it drop here
// (and reject at publish from 1.2).
const SETTING_TYPES: ReadonlySet<string> = new Set<SettingType>([
  'string',
  'integer',
  'number',
  'decimal',
  'boolean',
  'enum',
  'color',
  'duration',
  'soundRef',
]);
const SETTING_SCOPES: ReadonlySet<string> = new Set<Scope>(['global', 'app', 'panel', 'view']);

/** One app-declared setting (doc 07 top-level `settings[]`) → a {@link SettingDeclaration}, or null when
 *  unrenderable: a blank id, an unrecognized `type`, or no valid `scopes`. Unlike command params (kept
 *  and failed-closed), a bad setting declaration has no widget/scope, so it is simply dropped. */
function interpretSettingDecl(s: Json): SettingDeclaration | null {
  const id = str(s['id']);
  const type = str(s['type']);
  // A NUL in the id would corrupt the value-store key separator (SettingsService); reject it here since
  // server-side settings validation doesn't cover this yet.
  if (id === '' || id.includes('\u0000') || !SETTING_TYPES.has(type)) {
    return null;
  }
  const scopes = arr(s['scopes']).filter(
    (x): x is Scope => typeof x === 'string' && SETTING_SCOPES.has(x)
  );
  if (scopes.length === 0) {
    return null;
  }
  const ui = interpretSettingUi(s['ui']);
  const values = Array.isArray(s['values']) ? s['values'] : undefined;
  const minimum = num(s['minimum']);
  const maximum = num(s['maximum']);
  return {
    id,
    title: str(s['title'], id),
    type: type as SettingType,
    default: settingDefault({ type: type as SettingType, values, minimum, maximum }, s['default']),
    values,
    minimum,
    maximum,
    scopes,
    sensitive: s['sensitive'] === true ? true : undefined,
    ui,
  };
}

/**
 * A declaration's `default`, or `undefined` when it is absent, null, or not a value its declaration
 * accepts (#271; below). A `soundRef` default is checked as an asset ref instead (ADR-0026, #141):
 *
 * This is the one metadata-supplied asset that does NOT reach its sink through a guarded seam. An icon
 * goes through `resolveIcon` and a declared sound through `createSoundMap`, both of which apply the rule
 * themselves; but a `soundRef` DEFAULT is returned by `SettingsService` as the effective value when no
 * scope holds an override, and the settings widget plays it with `new Audio()` — and `@soliscode/settings`
 * does not depend on `@soliscode/components`, so the sink cannot import the rule without a new package
 * dependency or a second copy of it. Both are worse than checking here.
 *
 * So the boundary is: guard at the sink where the sink can see the rule; guard at the parse boundary
 * where it cannot. Dropping the default leaves the setting renderable and simply unset, which is what a
 * declaration with no `default` already means.
 *
 * §4 deferred a user's own override VALUE; §6 (#143) closed it, so both are now checked — the value
 * through an injected validator on `SettingsService`, the default here. They stay separate on
 * purpose: this one is metadata, arriving before any user exists, and is dropped silently as
 * malformed metadata; a user's own value is rejected at the write with the widget showing why.
 */
function settingDefault(
  decl: Pick<SettingDeclaration, 'type' | 'values' | 'minimum' | 'maximum'>,
  value: unknown
): unknown {
  if (value === undefined || value === null) {
    return undefined;
  }
  if (decl.type === 'soundRef') {
    return typeof value === 'string' && isSafeAssetRef(value) ? value : undefined;
  }
  // #271 (ADR-0045 D7): every other default must be a value its own declaration accepts, by the ONE
  // value rule (`valueMatchesDeclaration`, pinned by metadata/vectors/setting-values). The server refuses
  // such a document at publish; this is the mirroring drop for one that reached the client anyway, so a
  // view never resolves a default of the wrong type (an integer setting answering "abc"). Dropping
  // leaves the setting unset, which is what no `default` already means.
  return valueMatchesDeclaration(decl, value) ? value : undefined;
}

/**
 * The framework-emitted per-event-class sound overrides (ADR-0027, #145).
 *
 * One `sound.<eventClass>` per DECLARED and customizable sound, derived from `sounds[]` rather than
 * declared by apps, so the controls cannot drift from the event classes that exist — the same shape
 * as `chrome.<container>.labelStyle` and `dialog.<id>.presentation`.
 *
 * A `userCustomizable: false` declaration emits NOTHING: `SoundMap` ignores an override for a locked
 * class, so a control there would be a switch wired to nothing, which is worse than no switch.
 *
 * The setting's `default` is the `'default'` SENTINEL, not the declaration's asset: defaulting to the
 * asset made "no override" indistinguishable from "an override equal to it", so the control could not
 * render its own state. Declarations whose asset fails the #141 rule are dropped above, so an unsafe
 * ref reaches neither the sound map nor a setting; whatever the user types is checked by the settings
 * service (#143).
 *
 * The type is `soundRef` because there is no published asset list to enumerate (ADR-0027 §2), and
 * `ui.widget` selects the tri-state control: Default stores the `'default'` sentinel, Silent stores
 * `'none'`, Custom keeps the path input. The stock soundRef control would render `default` as a file path and try to fetch
 * `/none` on preview.
 */
function soundOverrideSettings(sounds: SoundDeclaration[]): SettingDeclaration[] {
  return sounds
    .filter((s) => s.userCustomizable !== false)
    .map((s) => ({
      id: `${SOUND_SETTING_PREFIX}${s.eventClass}`,
      title: s.eventClass,
      type: 'soundRef' as const,
      // The `'default'` SENTINEL, not the declaration's asset. Defaulting to the asset made "no
      // override" indistinguishable from "an override that happens to equal the declaration", so the
      // control could not render its own state: a fresh setting showed as Custom. `SoundMap` already
      // reads `'default'` as "fall back to the declaration", so this is its existing vocabulary.
      default: SOUND_DEFAULT_SENTINEL,
      scopes: ['global', 'app'] as Scope[],
      ui: { group: 'Sounds', widget: SOUND_OVERRIDE_WIDGET },
    }));
}

/** The optional UI hints on a setting declaration; undefined when none are set. */
function interpretSettingUi(value: unknown): SettingDeclaration['ui'] {
  const u = obj(value);
  const ui = {
    group: str(u['group']) || undefined,
    widget: str(u['widget']) || undefined,
    help: str(u['help']) || undefined,
    order: num(u['order']),
  };
  const hasAny =
    ui.group !== undefined ||
    ui.widget !== undefined ||
    ui.help !== undefined ||
    ui.order !== undefined;
  return hasAny ? ui : undefined;
}

/** Reserved prefix for the framework-emitted chrome label-style settings; app `settings[]` may not use it. */
const CHROME_SETTING_PREFIX = 'chrome.';
/** Reserved prefix for the framework-emitted theme/density selection settings (#89); app `settings[]` may not use it. */
const THEME_SETTING_PREFIX = 'theme.';
/** Reserved prefix for the framework-emitted dialog presentation settings (ADR-0022). */
const DIALOG_SETTING_PREFIX = 'dialog.';
/** Reserved prefix for the framework-emitted per-event-class sound overrides (ADR-0027, #145). */
const SOUND_SETTING_PREFIX = 'sound.';
/**
 * The setting-id grammar, mirroring the Java `MetadataValidator.ID`
 * (`^[A-Za-z][A-Za-z0-9]*([._-][A-Za-z0-9]+)*$`) — alphanumeric segments joined by single `.`, `_`
 * or `-`, the first starting with a letter.
 *
 * Written as a split rather than that regex on purpose: transcribed directly it trips
 * `security/detect-unsafe-regex` (#139) for its nested quantifiers. Splitting on the separators makes
 * the check linear by construction, and each segment is then matched by a single character class.
 */
function isSettingId(value: string): boolean {
  const segments = value.split(/[._-]/);
  return (
    segments.length > 0 &&
    segments.every((segment) => segment !== '' && /^[A-Za-z0-9]+$/.test(segment)) &&
    /^[A-Za-z]/.test(segments[0] ?? '')
  );
}

// ── Dialog framework (ADR-0022) ────────────────────────────────────────────────────────────────
/** Dialog presentations in CANONICAL order — default resolution + fallbacks walk this order. */
export const DIALOG_PRESENTATIONS = ['floating', 'drawer-right', 'drawer-left', 'window'] as const;
export type DialogPresentation = (typeof DIALOG_PRESENTATIONS)[number];
/**
 * The framework-fixed dialog table: id → presentation ceiling + framework default. MUST stay in step
 * with the server validator's KNOWN_DIALOGS (MetadataValidator.java) — `metadata/vectors/dialogs/`
 * pins both sides. `dialog.sc-*` ids are framework-reserved (doc 07).
 */
export const KNOWN_DIALOGS: Record<
  string,
  {
    title: string;
    ceiling: readonly DialogPresentation[];
    default: DialogPresentation;
    /**
     * Presentations whose host exists FOR THIS DIALOG, when that is narrower than
     * {@link HOSTED_PRESENTATIONS}. Absent means "whatever the framework hosts".
     *
     * A per-dialog gate is needed because hosting is not uniform: every framework dialog can be a
     * drawer, but a detached `window` needs a body the dialog-window shell can actually build, and
     * that shell has no `CommandTracker` (ADR-0029 §9 — the window case is its own slice).
     */
    hosted?: readonly DialogPresentation[];
  }
> = {
  'dialog.sc-panel-catalog': {
    title: 'Panel catalog',
    ceiling: ['floating', 'drawer-right', 'drawer-left'],
    default: 'drawer-right',
  },
  'dialog.sc-settings': { title: 'Settings', ceiling: DIALOG_PRESENTATIONS, default: 'floating' },
  'dialog.sc-themes': { title: 'Themes', ceiling: DIALOG_PRESENTATIONS, default: 'floating' },
  // ADR-0029 §9. ONE dialog for every command parameter form, not one per action: the setting is
  // addressed by dialog id, so a per-action allowed set would have nowhere to live — and a settings
  // row that silently does not apply to some actions is worse than one that applies to all.
  // The CEILING keeps all four so the `dialogs` block can still name `window` and a stored choice
  // survives; `hosted` is what stops it being offered until that host exists.
  'dialog.sc-command-params': {
    title: 'Command parameters',
    ceiling: DIALOG_PRESENTATIONS,
    default: 'floating',
    hosted: ['floating', 'drawer-right', 'drawer-left'],
  },
};
/**
 * Titles for framework dialogs that are deliberately NOT in {@link KNOWN_DIALOGS} (#156).
 *
 * That map does double duty: it names a dialog's header AND emits its `<id>.presentation` setting.
 * A dialog that must not offer a "present as" choice therefore cannot live in it — a blocking gate
 * on a command is not a surface the user picks a shape for (ADR-0029 §9b) — but it still has to be
 * NAMED. Absent both, the header fell back to the raw id and rendered `dialog.sc-confirm-action`
 * above the question.
 *
 * Separate map rather than an optional field on `KNOWN_DIALOGS`, because membership there is what
 * emits the setting: a `presentation: false` flag would make one map mean two things, and the next
 * dialog would be added to it for its title and get a switcher nobody wanted.
 */
const FRAMEWORK_DIALOG_TITLES: Record<string, string> = {
  'dialog.sc-confirm-action': 'Confirm',
};

/**
 * A dialog's displayed name — the ONE resolver, used by every surface that shows one.
 *
 * There were two: `DialogHost` for the in-page header and `dialog-window-shell` for the detached
 * window's header and `document.title`, each spelling `KNOWN_DIALOGS[id]?.title ?? id`. Fixing the
 * raw-id fallback in one of them would have left the other showing `dialog.sc-…` for any framework
 * dialog that becomes window-presentable — the shape where a rule with two writers drifts at the one
 * nobody re-reads.
 *
 * Falling through to the id is a BUG rather than a default, so it warns. The dialog still opens: a
 * missing title is not a reason to deny the user the dialog.
 */
export function dialogTitle(id: string): string {
  const declared = KNOWN_DIALOGS[id]?.title ?? FRAMEWORK_DIALOG_TITLES[id];
  if (declared !== undefined) {
    return declared;
  }
  console.warn(
    `[dialogs] "${id}" has no title — declare one in KNOWN_DIALOGS if it is user-presentable ` +
      '(that also emits its `presentation` setting), or in FRAMEWORK_DIALOG_TITLES if it is not'
  );
  return id;
}

/**
 * Host-gating (ADR-0022 §Delivery): a presentation joins the emitted enums only once its host
 * exists. All four are hosted from slice 4 (the DialogHost's in-page surfaces + the detached
 * window boot mode); the gate stays as the mechanism for any future presentation.
 */
const HOSTED_PRESENTATIONS: readonly DialogPresentation[] = [
  'floating',
  'drawer-right',
  'drawer-left',
  'window',
];
// Dialogs whose HOST exists (slice 2: themes + settings; the catalog dialog lands in slice 3).
// An unhosted dialog's declaration still emits (persists + cascades) but stays hidden in the
// settings surface — no dead rows (ADR-0022 delivery discipline).
const HOSTED_DIALOGS: ReadonlySet<string> = new Set([
  'dialog.sc-settings',
  'dialog.sc-themes',
  'dialog.sc-panel-catalog',
  'dialog.sc-command-params',
]);

/**
 * Framework-emitted per-dialog presentation settings (ADR-0022): one `dialog.<id>.presentation` enum
 * per known dialog. Effective allowed set = (metadata `dialogs[<id>].presentations` ∩ ceiling, else
 * the ceiling) ∩ hosted presentations; effective default = metadata `default` if allowed, else the
 * framework default if allowed, else the first allowed entry in canonical order. The server validated
 * the block (non-empty subset, ≥1 non-window, default ∈ presentations); the intersections here are
 * defensive, and host-gating means the emitted enum never offers a presentation with nothing
 * behind it.
 */
function dialogPresentationSettings(root: Json): SettingDeclaration[] {
  const dialogs = obj(root['dialogs']);
  return Object.entries(KNOWN_DIALOGS).map(([id, known]): SettingDeclaration => {
    const declared = obj(dialogs[id]);
    const narrowed = arr(declared['presentations'])
      .map((p) => str(p))
      .filter((p): p is DialogPresentation => (known.ceiling as readonly string[]).includes(p));
    // A narrowing must keep ≥1 non-window entry (doc 07 — the popup-block fallback needs an
    // in-page presentation to land on). A server-rejected window-only narrowing that reaches a
    // tolerant client is treated as INVALID and ignored: fall back to the ceiling (corpus-pinned).
    const narrowedValid = narrowed.length > 0 && narrowed.some((p) => p !== 'window');
    const allowedFull = narrowedValid ? narrowed : [...known.ceiling];
    // Per-dialog hosting narrows the framework-wide gate, never widens it: a presentation must be
    // hosted by the framework AND by this dialog to be offered.
    const hostedFor = known.hosted ?? HOSTED_PRESENTATIONS;
    const hosted = DIALOG_PRESENTATIONS.filter(
      (p) => allowedFull.includes(p) && HOSTED_PRESENTATIONS.includes(p) && hostedFor.includes(p)
    );
    // Host-gating can never empty the set (`floating` is always hosted); the degrade arm is
    // defensive only.
    const allowed = hosted.length > 0 ? hosted : (['floating'] as DialogPresentation[]);
    const metaDefault = str(declared['default']);
    const dflt = allowed.includes(metaDefault as DialogPresentation)
      ? metaDefault
      : allowed.includes(known.default)
        ? known.default
        : allowed[0];
    return {
      // The dialog id already carries the reserved `dialog.` prefix (dialog.sc-*), so the setting id
      // is `<dialogId>.presentation` — e.g. `dialog.sc-panel-catalog.presentation`.
      id: `${id}.presentation`,
      title: `${known.title} dialog presentation`,
      type: 'enum',
      default: dflt,
      values: [...allowed],
      scopes: ['global', 'app'],
      ui: { group: 'Dialogs', ...(HOSTED_DIALOGS.has(id) ? {} : { hidden: true }) },
    };
  });
}

/**
 * The framework-emitted, GLOBAL-scoped theme + density selection settings (#89): the durable, cross-window
 * home of a user's `theme.color` / `theme.density` pick (the theme switcher writes them; the shell applies
 * them to the engine on load). They are STRING (not enum) — theme ids are dynamic (user/app themes load
 * asynchronously), and an enum would DISCARD a persisted id that isn't in `values` at load. `hidden`, since
 * the switcher is their UI. Defaults are the app's designated light/normal ids (built-in fallback).
 */
function themeAxisSettings(defaults: { light?: string; density?: string }): SettingDeclaration[] {
  // Visible from ADR-0023 (they were `hidden` while the hardcoded switcher was their only UI):
  // they row in the Appearance group through shell-registered engine-driven widgets — still
  // STRING-typed (theme ids are runtime-dynamic; an enum would discard a not-yet-loaded id, #89).
  return [
    {
      id: 'theme.color',
      title: 'Color theme',
      type: 'string',
      default: defaults.light ?? DEFAULT_COLOR_LIGHT,
      scopes: ['global'],
      ui: { group: 'Appearance', widget: 'theme-color' },
    },
    {
      id: 'theme.density',
      title: 'Density',
      type: 'string',
      default: defaults.density ?? DEFAULT_DENSITY,
      scopes: ['global'],
      ui: { group: 'Appearance', widget: 'theme-density' },
    },
  ];
}

/** Framework-pinnable ids (ADR-0023) — the only non-app ids `chrome.topbar.pins` may reference. */
export const FRAMEWORK_PINNABLE_IDS = ['theme.color', 'theme.density', 'chrome.themes'] as const;

/**
 * The framework-emitted Themes-editor launcher (ADR-0023): an `action` item — no value, never
 * persisted; the shell supplies its handler (opens `dialog.sc-themes`). Scopes govern tab
 * placement only (Global).
 */
function chromeThemesAction(): SettingDeclaration {
  return {
    id: 'chrome.themes',
    title: 'Themes',
    type: 'action',
    default: undefined,
    scopes: ['global'],
    // `satisfies`: this declaration is FRAMEWORK-authored and defaults into the topbar via
    // FRAMEWORK_PINNABLE_IDS, so it is chrome drawn before the shell connects. `SettingDeclaration`
    // types `ui.icon` as a plain string — correctly, since an APP's declaration may name anything in
    // the open set — which leaves the framework's own literal unfenced without this (ADR-0030).
    ui: {
      group: 'Appearance',
      icon: 'palette' satisfies BuiltinIcon,
      help: 'Edit and switch themes',
    },
  };
}

/** The framework's own "move this panel elsewhere" action (#119). Reserved namespace: `chrome.`. */
export const MOVE_TO_WINDOW_ACTION = 'chrome.move-to-window';

/** The framework "Link to" panel control (ADR-0031/#173): press it, then click the panel to follow. */
const LINK_PANEL_ACTION = 'chrome.link-panel';

/**
 * The by-name route to the same edge (#173). Exported because the shell resolves ITS list — the
 * pick button beside it carries no list, which is why its own id went back to module-private.
 */
export const LINK_PANEL_FROM_LIST_ACTION = 'chrome.link-panel-from-list';

/**
 * The framework "Unlink" panel control (ADR-0031): cut every edge touching this panel.
 *
 * Module-private, unlike its sibling: nothing outside needs to name it. The shell dispatches it by
 * its TARGET (`builtin: 'unlink-panel'`) rather than its id, and tests that need to subtract the
 * framework's own actions from a document's read {@link FRAMEWORK_ACTION_IDS}, which lists it.
 */
const UNLINK_PANEL_ACTION = 'chrome.unlink-panel';
const REFRESH_ACTION = 'chrome.refresh';
const SEARCH_ACTION = 'chrome.search';
const COLUMNS_ACTION = 'chrome.columns';

/**
 * Every action the FRAMEWORK registers of its own accord.
 *
 * Exported for tests that assert what a DOCUMENT produces: they have to subtract these, and
 * subtracting the whole `chrome.` prefix instead would also swallow an app-declared `chrome.*` that
 * leaked past the reserved-namespace drop — hiding the regression the reservation exists to catch.
 */
export const FRAMEWORK_ACTION_IDS: readonly string[] = [
  MOVE_TO_WINDOW_ACTION,
  LINK_PANEL_ACTION,
  LINK_PANEL_FROM_LIST_ACTION,
  UNLINK_PANEL_ACTION,
  REFRESH_ACTION,
  SEARCH_ACTION,
  COLUMNS_ACTION,
];

/**
 * The framework-emitted **Move to window…** control (#119) — the accessible counterpart to the
 * cross-window tab drag, which until now was the only way to move a panel to an EXISTING window.
 *
 * Registered at **global** scope, which is what makes one declaration serve every panel: a container
 * is addressable from a scope at or below it ({@link containerInScope}), so a global action opting
 * into `panel-header` inherits into every header, and its pin entry is the single
 * `action:global:#chrome.move-to-window` rather than one per panel id.
 *
 * `menuLocation` is load-bearing rather than decorative: from 1.9 a header whose members carry the
 * pin model renders its overflow through `buildMenu`, which keeps out any action declaring no menu
 * path — without one this control would be pinnable and otherwise unreachable, which is the opposite
 * of what #119 asks for. Its values are resolved locally by the shell (the live windows), so it
 * declares neither `choiceValues` nor `optionsFromServer`: there is no round trip and none of §7's
 * busy/deadline/disable-on-empty semantics apply.
 */
function moveToWindowAction(schema19: boolean): ActionModel {
  return {
    id: MOVE_TO_WINDOW_ACTION,
    scopedId: formatActionId({ kind: 'global' }, MOVE_TO_WINDOW_ACTION),
    label: 'Move to window',
    // `satisfies`: framework chrome drawn before the shell connects, so it must be a built-in and
    // not merely a valid `IconRef` (ADR-0030).
    icon: 'window' satisfies BuiltinIcon,
    description: 'Move this panel to another window',
    // A framework target, deliberately NOT in `BUILTIN_ACTION_DEFAULTS`: that map is the set an app
    // may name from `menus[]`, and a "move this panel" item in the MENU BAR would have no panel to
    // move. The shell dispatches this one from the surface that has a panel.
    target: { kind: 'builtin', action: 'move-to-window' },
    control: 'dropdown',
    menuLocation: 'Move to window',
    toolbars: { 'panel-header': 'available' },
    // Only where there IS a panel to move. A global action is visible to every global surface —
    // the menu bar among them — and "move this panel" in a menu bar has no subject: the control
    // would render, list the windows, and refuse the pick. A guard says that in the model rather
    // than in a special case inside one surface, and it fails closed by construction: reading
    // `panel.id` where no `panel` exists is a runtime type error, which a guard resolves to false.
    visibleWhen: compile('panel.id'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * The framework-emitted **Link to** control (ADR-0031, reshaped by #173) — press it, then click the
 * panel this one should follow.
 *
 * A **button**, not a dropdown. It was a dropdown whose list carried a "Pick on screen…" entry, which
 * put the gesture the feature exists for three clicks deep behind the secondary one and spent header
 * width on a list. Pressing this starts pick mode directly: two clicks, press then point.
 *
 * Registered at **global** scope for the same reason the move control is: a container is addressable
 * from a scope at or below it, so one declaration inherits into every panel header and pins once
 * (`action:global:#chrome.link-panel`) rather than once per panel id.
 *
 * Pinned by default: this is the control the whole feature exists for, and a user reaching for it
 * mid-analysis should not have to open a menu first. It stays unpinnable like any other pin.
 *
 * Picking from a NAMED LIST is still supported and is the right route to a panel that is not on
 * screen — a background tab in another group, a window that is minimised — which a pointer gesture
 * cannot reach, and it is the keyboard route. That is {@link linkPanelFromListAction}, a sibling in
 * the overflow menu.
 *
 * Pressing this again is not how a pick is cancelled, and there is deliberately no "Cancel" entry
 * anywhere: during a pick this button is under the overlay and `inert`, in every window including
 * the one that started it. Cancel is a control INSIDE the overlay, because that is the only
 * interactive surface a pick leaves. (ADR-0031 originally justified the same conclusion by saying
 * the trigger was a dropdown whose press merely opened a list — a reason that dies with #173, while
 * the conclusion stands on the `inert` argument it always really rested on.)
 */
function linkPanelAction(schema19: boolean): ActionModel {
  return {
    id: LINK_PANEL_ACTION,
    scopedId: formatActionId({ kind: 'global' }, LINK_PANEL_ACTION),
    label: 'Link to',
    // `satisfies`: framework chrome is drawn before the shell connects, so the icon must be a
    // built-in rather than merely a valid IconRef (ADR-0030).
    icon: 'link' satisfies BuiltinIcon,
    description: 'Press, then click the panel to follow',
    target: { kind: 'builtin', action: 'link-panel' },
    control: 'button',
    menuLocation: 'Link to',
    toolbars: { 'panel-header': 'pinned' },
    // Only where there IS a panel to link. A global action is visible to every global surface, and
    // "link this panel" in a menu bar has no subject; reading `panel.id` where no panel exists is a
    // runtime type error, which a guard resolves to false — so this fails closed by construction.
    visibleWhen: compile('panel.id'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * Linking by NAME (#173): the candidate list, as a sibling of the pick button.
 *
 * `available` rather than `pinned` — the list is the secondary route, and pinning it was the mistake
 * this action exists to correct. It is not decoration, though, and must not be read as a fallback:
 *
 * - it is the only route to a panel that is **not on screen** — a background tab in another group,
 *   a window that is minimised — which a pointer gesture cannot reach at all;
 * - it is the **keyboard** route. Pick mode is inherently a pointer gesture, so without this there
 *   would be no way to draw a link without a mouse. ADR-0031 rejected a click-to-pick-only control
 *   for exactly that reason, and this is what keeps that rejection honest now that the pick is
 *   primary: reachable by Tab to the overflow trigger, then arrow keys (`buildMenu` renders it as a
 *   submenu, arrow-reachable since #119).
 *
 * It carries its OWN builtin target rather than sharing the button's and branching on whether a
 * choice arrived: two actions indistinguishable at the dispatch boundary is the kind of coupling
 * that reads fine until one of them grows a second behaviour.
 *
 * Its choices are the open panels, resolved locally by the shell from the live window registry — so
 * it declares neither `choiceValues` nor `optionsFromServer`, and none of §7's busy/deadline
 * semantics apply.
 */
function linkPanelFromListAction(schema19: boolean): ActionModel {
  return {
    id: LINK_PANEL_FROM_LIST_ACTION,
    scopedId: formatActionId({ kind: 'global' }, LINK_PANEL_FROM_LIST_ACTION),
    // A distinct LABEL is what tells the two apart in the overflow menu: a leaf `menuLocation`
    // segment is never rendered — the menu shows `action.label` — so near-identical labels would
    // read as duplicate rows.
    label: 'Link to panel by name',
    icon: 'list' satisfies BuiltinIcon,
    description: 'Choose a panel to follow from a list',
    target: { kind: 'builtin', action: 'link-panel-from-list' },
    control: 'dropdown',
    menuLocation: 'Link to panel by name',
    toolbars: { 'panel-header': 'available' },
    visibleWhen: compile('panel.id'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * The framework-emitted **Unlink** control (ADR-0031): cut every edge touching this panel, in both
 * directions, so the panel is genuinely inert rather than still driving three others.
 *
 * `available` rather than `pinned`: it lives in the panel header's overflow menu and is promotable
 * by anyone who wants it. That is where the request's "in the settings menu, unpinned by default"
 * lands — not the settings gear, which renders settings DECLARATIONS (ADR-0029 keeps it "a sibling
 * of that menu, not an item in it") and has no way to spell "unlink this panel".
 *
 * `menuLocation` is load-bearing rather than decorative: from 1.9 a header renders its overflow
 * through `buildMenu`, which omits any action declaring no menu path — so without one an
 * unpinned control would be unreachable, which is the opposite of what is being asked for.
 */
function unlinkPanelAction(schema19: boolean): ActionModel {
  return {
    id: UNLINK_PANEL_ACTION,
    scopedId: formatActionId({ kind: 'global' }, UNLINK_PANEL_ACTION),
    label: 'Unlink',
    icon: 'link-break' satisfies BuiltinIcon,
    description: 'Stop this panel following others, and others following it',
    target: { kind: 'builtin', action: 'unlink-panel' },
    control: 'button',
    menuLocation: 'Unlink',
    toolbars: { 'panel-header': 'available' },
    visibleWhen: compile('panel.id'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * The framework-emitted **Refresh** control (ADR-0035 slice 4d): re-read this view's data now.
 *
 * Registered at **view** scope, not panel — the same targeting the data-state badge uses, and for
 * the same reason: a panel can hold two views on two tables, so a panel-level refresh is a claim
 * about whichever one the shell happened to ask. A one-view panel folds its view toolbar into its
 * header (#158), so the common case still reads as a panel-header button.
 *
 * `visibleWhen: view.refreshable` is an AFFORDANCE, not a permission — the server refuses a refresh
 * it should not serve whatever a client rendered. What the guard buys is that a control which cannot
 * do anything is absent rather than present-and-refusing: false for a push table, for every virtual
 * table, and for a server that does not advertise the capability.
 *
 * `menuLocation` for the same reason the unlink control has one: from 1.9 a header renders its
 * overflow through `buildMenu`, which omits an action declaring no menu path — so an unpinned
 * control without one is unreachable.
 */
function refreshAction(schema19: boolean): ActionModel {
  return {
    id: REFRESH_ACTION,
    scopedId: formatActionId({ kind: 'global' }, REFRESH_ACTION),
    label: 'Refresh',
    icon: 'refresh' satisfies BuiltinIcon,
    description: 'Re-read this view’s data from its source now',
    target: { kind: 'builtin', action: 'refresh' },
    control: 'button',
    menuLocation: 'Refresh',
    // PINNED, unlike the other framework controls: those are occasional (move a panel, unlink it)
    // and live in the overflow, while this is the affordance a user reaches for when the data looks
    // old. A refresh three clicks deep is a refresh nobody uses.
    toolbars: { 'view-toolbar': 'pinned' },
    visibleWhen: compile('view.refreshable'),
    // Disabled while its own request is in flight — a second click cannot join the read it would be
    // waiting on anyway (it may predate the click), so it would only spend the scope's floor and
    // come back RATE_LIMITED. The control says so by being unavailable rather than by refusing.
    enabledWhen: compile('!view.refreshing'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * The framework-emitted **Search** control (#223) — the entry point to the server-side full-text
 * search, which had none: the box was always-on and the only find with an affordance searched the
 * loaded window, which is not much use against windowed data.
 *
 * Modelled on {@link refreshAction}, and PINNED for the same reason: this is what a user reaches for
 * when they are looking for a row, and a search three clicks deep is a search nobody uses. It carries
 * a `menuLocation` because from 1.9 a header renders its overflow through `buildMenu`, which omits an
 * action declaring no menu path — so an unpinned control without one is unreachable.
 *
 * `visibleWhen: view.searchable` is an AFFORDANCE, not a permission: a view that declares no `search`,
 * has no searchable text column, or is hierarchical cannot answer a search, so the control is ABSENT
 * rather than rendered-and-inert.
 *
 * No `enabledWhen` twin to refresh's `!view.refreshing`: opening a search box is local and idempotent,
 * so there is no in-flight state a second press could collide with. The debounce lives in the grid.
 */
function searchAction(schema19: boolean): ActionModel {
  return {
    id: SEARCH_ACTION,
    scopedId: formatActionId({ kind: 'global' }, SEARCH_ACTION),
    label: 'Search',
    icon: 'search' satisfies BuiltinIcon,
    description: 'Search this view’s data on the server',
    target: { kind: 'builtin', action: 'search' },
    control: 'button',
    menuLocation: 'Search',
    toolbars: { 'view-toolbar': 'pinned' },
    visibleWhen: compile('view.searchable'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * The framework-emitted **Columns** control (#230) — the column chooser, reached from the view toolbar.
 *
 * The same shape as {@link searchAction}: global registration, a button pinned to the view toolbar, a
 * `menuLocation` (from 1.9 a header renders its overflow through `buildMenu`, which omits an action
 * declaring no menu path — an unpinned control without one would be unreachable), and dispatch through
 * a per-view registry so the shell never learns a grid.
 *
 * <p><b>Not the panel settings gear</b>, which tables.md T11 named before ADR-0028 existed. That
 * popover renders setting DECLARATIONS filtered to what the panel consumes; column layout is per-panel
 * view STATE, so hosting the chooser there would mean a carve-out in a surface whose whole design is
 * "render the declarations that apply". T11 is amended rather than quietly diverged from.
 *
 * <p>No `enabledWhen`: opening a chooser is local and idempotent, so there is no in-flight state a
 * second press could collide with.
 */
function columnsAction(schema19: boolean): ActionModel {
  return {
    id: COLUMNS_ACTION,
    scopedId: formatActionId({ kind: 'global' }, COLUMNS_ACTION),
    label: 'Columns',
    icon: 'columns' satisfies BuiltinIcon,
    description: 'Show, hide, reorder and pin this view’s columns',
    target: { kind: 'builtin', action: 'columns' },
    control: 'button',
    menuLocation: 'Columns',
    toolbars: { 'view-toolbar': 'pinned' },
    visibleWhen: compile('view.columnsChoosable'),
    ...(schema19 ? { pinModel: true } : {}),
  };
}

/**
 * The topbar pin list (ADR-0023 §1): one ordered, hidden, JSON-array-in-a-string framework
 * setting. Default = the metadata `chrome.topbar.pins` (honored only at metadataVersion 1.2+,
 * entries validated against app settings whose scopes include `global` plus the framework ids;
 * invalid entries dropped defensively) else the framework default — today's topbar.
 */
function chromeTopbarPinsSetting(
  root: Json,
  schema12: boolean,
  appSettings: SettingDeclaration[],
  actions: ActionRegistry
): SettingDeclaration {
  let dflt: string[] = [...FRAMEWORK_PINNABLE_IDS];
  const pinsNode = obj(obj(root['chrome'])['topbar'])['pins'];
  // PRESENCE matters: an explicit [] means "no default pins" (a deliberately bare topbar); only
  // an ABSENT field falls back to the framework trio. Invalid entries drop defensively.
  if (schema12 && Array.isArray(pinsNode)) {
    const globalAppIds = new Set(
      appSettings.filter((d) => d.scopes.includes('global')).map((d) => d.id)
    );
    dflt = [
      ...new Set(
        pinsNode
          .map((entry) => str(entry))
          .filter(
            (id) =>
              globalAppIds.has(id) || (FRAMEWORK_PINNABLE_IDS as readonly string[]).includes(id)
          )
      ),
    ];
  }
  // Settings pins FIRST, in their declared order, then `toolbars.topbar: "pinned"` actions. Every
  // ADR-0023 document's topbar is therefore visually unchanged and action pins append, rather than
  // interleaving into a list users have already arranged.
  return {
    id: 'chrome.topbar.pins',
    title: 'Top bar pins',
    type: 'string',
    default: JSON.stringify([...dflt, ...containerPinDefaults(actions, 'topbar')]),
    scopes: ['global', 'app'],
    ui: { hidden: true }, // its UI is the per-row pin affordance, never a raw text row
  };
}

/**
 * How specific a scope is, for the default ORDER of a container's pin list (ADR-0029 §6):
 * view before panel before global. It matches the intuition every other surface already follows — the
 * nearest declaration is the most relevant — and it is deterministic, which a set union is not.
 */
const PIN_SCOPE_RANK: Record<string, number> = { view: 0, panel: 1, global: 2 };

/**
 * A container's DEFAULT pin list: the actions declaring `toolbars.<container>: "pinned"`, as
 * `action:`-prefixed scope-qualified ids.
 *
 * `"available"` is deliberately absent — it makes an action **pinnable** (offerable in the editor), not
 * pinned. An action with no spellable wire id is skipped: it could not be stored, so a default naming
 * it would be an entry that never resolves.
 */
function containerPinDefaults(actions: ActionRegistry, container: ToolbarContainer): string[] {
  const matched = actions
    .all()
    .filter(
      ({ scope, action }) =>
        action.scopedId !== undefined &&
        action.toolbars?.[container] === 'pinned' &&
        containerInScope(container, scope.kind)
    )
    .map(({ scope, action }, index) => ({
      id: `${ACTION_PIN_PREFIX}${String(action.scopedId)}`,
      rank: PIN_SCOPE_RANK[scope.kind] ?? 3,
      index,
    }));
  matched.sort((a, b) => (a.rank === b.rank ? a.index - b.index : a.rank - b.rank));
  return matched.map((m) => m.id);
}

/**
 * The two action-only pin lists (ADR-0029 §6). Hidden, like the topbar's, and **app-scope only**: a
 * global list is shared by every app, and these hold nothing app-invariant, so a global copy written in
 * one app would shadow another app's emitted default with ids that do not resolve there.
 */
function containerPinsSetting(
  container: ToolbarContainer,
  title: string,
  actions: ActionRegistry
): SettingDeclaration {
  return {
    id: `chrome.${container}.pins`,
    title,
    type: 'string',
    default: JSON.stringify(containerPinDefaults(actions, container)),
    scopes: ['app'],
    ui: { hidden: true }, // its UI is the pin editor, never a raw text row
  };
}

// Chrome containers whose label-style is user-customizable (ADR-0019). Each emits a
// `chrome.<id>.labelStyle` setting the surface reads: `topbar` (Themes/Settings), `menubar` (the menu +
// lowered actions), `panel-header` (B3c), `view-toolbar` (B3), and `row` (the row action menu, B4b-2).
// MUST stay in step with the server validator's CHROME_CONTAINERS (MetadataValidator.java) — the shared
// `metadata/vectors/actions-framework/` fixtures pin both sides.
const CHROME_CONTAINERS = [
  { id: 'topbar', title: 'Top bar' },
  { id: 'menubar', title: 'Menu bar' },
  { id: 'panel-header', title: 'Panel header' },
  { id: 'view-toolbar', title: 'View toolbar' },
  { id: 'row', title: 'Row menu' },
] as const;
const LABEL_STYLES = ['icon', 'text', 'both'] as const;
const FRAMEWORK_LABEL_STYLE = 'both';

/**
 * Framework-emitted per-container label-style settings (ADR-0019 amendment): one
 * `chrome.<container>.labelStyle` enum setting per known container, its default taken from the app's
 * `chrome` block (falling back to the framework default). Registered through the settings framework so the
 * user can override it per global/app scope — the container set is framework-fixed, only the DEFAULT is
 * metadata-driven, which is why these are emitted here rather than declared in app `settings[]`.
 */
function chromeLabelStyleSettings(root: Json): SettingDeclaration[] {
  const chrome = obj(root['chrome']);
  return CHROME_CONTAINERS.map((container): SettingDeclaration => {
    const declared = str(obj(chrome[container.id])['labelStyle']);
    const fallback = (LABEL_STYLES as readonly string[]).includes(declared)
      ? declared
      : FRAMEWORK_LABEL_STYLE;
    return {
      id: `${CHROME_SETTING_PREFIX}${container.id}.labelStyle`,
      title: `${container.title} label style`,
      type: 'enum',
      default: fallback,
      values: [...LABEL_STYLES],
      scopes:
        // ADR-0028: the panel-header container is per-PANEL chrome, so its label style is the one
        // framework setting a panel may override for itself — and the only genuinely consumed
        // setting that makes the panel settings menu demonstrable. The other containers are window
        // chrome and stay global/app.
        container.id === 'panel-header' ? ['global', 'app', 'panel'] : ['global', 'app'],
      ui: { group: 'Chrome' },
    };
  });
}

/** Parse a `{param: from}` map of strings, dropping non-string/empty entries; undefined when empty. */
function strRecord(value: unknown): Record<string, string> | undefined {
  const entries = Object.entries(obj(value))
    .map(([k, v]) => [k, str(v)] as const)
    .filter(([, v]) => v !== '');
  return entries.length > 0 ? Object.fromEntries(entries) : undefined;
}

/**
 * The {@link HistorySource} of a table declaration, or undefined when it is not one (#136).
 *
 * Deliberately strict — every condition below is what makes "the input's rows are this table's past
 * rows" TRUE rather than merely plausible, so a table that fails any of them yields no backfill and
 * a chart that behaves exactly as it did before:
 * - `type: virtual` with EXACTLY ONE pipeline stage, and that stage an `aggregate`. A second stage
 *   could filter, derive or join, so the input rows would no longer map onto the output.
 * - EVERY aggregate is `last`. One `sum` or `count` means the output is computed from the whole
 *   group rather than carried from one row, so no input row is a past output row.
 * - Every `last` orders `by` the SAME column. `last` with no `by` is arrival-ordered (unspecified
 *   across a reseed), and two different orderings would mean the output row is a mix of inputs
 *   drawn from different instants — not any single past row.
 *
 * One limit this cannot check, and does not claim: if two rows of a group TIE on `by`, the server
 * breaks the tie by arrival sequence, which the client cannot reconstruct — so the point seeded at
 * that x is one of the tied observations rather than necessarily the one the derived table
 * published. Every seeded point is still a real observed value at its own x; what a tie costs is the
 * guarantee that the seeded series is IDENTICAL to the one the chart would have accumulated. Keying
 * a history row by `(group, by)` — as the demo's `sampleId` does — makes ties impossible.
 */
function historySourceOf(t: Json): HistorySource | undefined {
  if (t['type'] !== 'virtual') {
    return undefined;
  }
  const pipeline = arr(t['pipeline']);
  if (pipeline.length !== 1) {
    return undefined;
  }
  const stage = obj(pipeline[0]);
  const table = str(stage['input']);
  if (stage['op'] !== 'aggregate' || table === '') {
    return undefined;
  }
  const groupBy = roles(stage['groupBy']);
  const aggregates = arr(stage['aggregates']).map(obj);
  if (groupBy.length === 0 || aggregates.length === 0) {
    return undefined;
  }
  const columnOf: Record<string, string> = {};
  let orderColumn: string | undefined;
  for (const a of aggregates) {
    const id = str(a['id']);
    const of = str(a['of']);
    const by = str(a['by']);
    if (a['fn'] !== 'last' || id === '' || of === '' || by === '') {
      return undefined;
    }
    if (orderColumn !== undefined && by !== orderColumn) {
      return undefined;
    }
    orderColumn = by;
    columnOf[id] = of;
  }
  if (orderColumn === undefined) {
    return undefined; // unreachable (aggregates is non-empty and every `by` is checked), but typed
  }
  return { table, groupBy, columnOf, orderBy: orderColumn };
}

/** Metadata-minor feature gates, bundled so they cannot be transposed at a call site. */
interface SchemaGates {
  /** 1.3+: the gauge binding (#123). */
  v13: boolean;
  /** 1.4+: the pie binding (#124). */
  v14: boolean;
  /** 1.5+: `titlePosition` (#132). */
  v15: boolean;
  /** 1.7+: the x-axis range (#137). */
  v17: boolean;
  /** 1.8+: the selectable x-axis range list (#137 T24). */
  v18: boolean;
  /** 1.9+: the pin model — `toolbars` replaces `primary`/`placement: toolbar|overflow` (ADR-0029 §6). */
  v19: boolean;
  /** 1.11+: the `record` view type, `params`, and the `parameter` reaction (ADR-0033, #180). */
  v111: boolean;
  /** 1.12+: a param's `control` — the dropdown and its table-backed choice list (ADR-0033 §2). */
  v112: boolean;
  /** 1.13+: a column `format` as an ICU decimal pattern (ADR-0034, #182). */
  v113: boolean;
  /** 1.14+: a SOURCE table may declare `params` — the scope a subscription carries (ADR-0035). */
  v114: boolean;
  /** 1.15+: a `table` view may declare `params` too, not only a `record` view (ADR-0035, #184). */
  v115: boolean;
  /** 1.16+: a source table's `mode` — whether the framework PULLS it (ADR-0035 §4). */
  v116: boolean;
  /** 1.20+: a view column may declare `hidden` — available in the chooser, off by default (#230). */
  v120: boolean;
  /** 1.22+: pack view types, `bind`, and `settingDefaults` (ADR-0045, #273). */
  v122: boolean;
  /** 1.23+: a pack view's `commands` (ADR-0048, #299). */
  v123: boolean;
  /** 1.24+: `defaultWorkspace` and `chrome.eventLog` (ADR-0049, #282). */
  v124: boolean;
  /** 1.25+: a consume rule's `onUnlink` (ADR-0050, #314). */
  v125: boolean;
  /** 1.27+: a hierarchy table view may not be scoped by params (#324). */
  v127: boolean;
  /** 1.30+: the scatter and histogram chart types, stacked series and a second y axis (#280). */
  v130: boolean;
  /** 1.31+: the heatmap chart type (#126). */
  v131: boolean;
  /**
   * The document's metadata MINOR within major 1 (-1 when absent or unparseable), for a gate whose
   * version is data rather than a field here: a declared core type's `since` (ADR-0052 D4).
   */
  minor: number;
}

/** Duration suffixes a `time` axis range accepts, in milliseconds (features/charts.md T22). */
const RANGE_UNITS_MS: Record<string, number> = { s: 1000, m: 60_000, h: 3_600_000, d: 86_400_000 };

/**
 * Normalize a declared `xAxis.range` into the span the chart clips by (T22/#137), in the AXIS's own
 * units — millis for `time` (the converted unit the buffers hold), the x column's own numbers for
 * `value`. Returns an empty object when there is nothing usable, so the caller can spread it.
 *
 * The client is LENIENT where the server rejects (ADR-0015 N±1 skew, the pie-limit precedent): an
 * unparseable or non-positive range is DROPPED — a chart that shows everything is a working chart,
 * whereas a thrown error or a zero-width window is a broken one. A `category` axis takes no range at
 * all: its x values never reach a series buffer (`PanelStore.series` coerces x through `toNum`), so
 * a span would clip against numbers that do not exist.
 */
function rangeSpanOf(raw: unknown, axisType: ChartXAxis['type']): { rangeSpan?: number } {
  if (raw === undefined || raw === null || axisType === 'category') {
    return {};
  }
  if (axisType === 'value') {
    const span = num(raw);
    return span !== undefined && span > 0 ? { rangeSpan: span } : {};
  }
  // No trim: the server's pattern is anchored and does not allow surrounding space either, and a
  // grammar the two sides disagree about is worse than a strict one.
  const match = /^([1-9]\d*)([smhd])$/.exec(typeof raw === 'string' ? raw : '');
  const count = Number(match?.[1] ?? '0');
  const unit = RANGE_UNITS_MS[match?.[2] ?? ''];
  if (unit === undefined || !(count > 0)) {
    return {};
  }
  // FINITE, matching the server: the grammar admits any digit count, so an absurd duration
  // overflows to Infinity — and an infinite span is not a window, it is the absence of one.
  const span = count * unit;
  return Number.isFinite(span) ? { rangeSpan: span } : {};
}

/**
 * The SELECTABLE ranges (T24/#137), normalized to spans in the axis's own units and de-duplicated —
 * the control carries a resolved span, so two labels for one span (`60s` and `1m`) cannot round-trip
 * through it. Order is the author's. Client-lenient like {@link rangeSpanOf}: unparseable entries are
 * dropped rather than breaking the chart, and a list that ends up empty yields no control at all.
 */
function rangeSpansOf(raw: unknown, axisType: ChartXAxis['type']): { rangeSpans?: number[] } {
  if (!Array.isArray(raw) || axisType === 'category') {
    return {};
  }
  const spans: number[] = [];
  for (const entry of raw) {
    const span = rangeSpanOf(entry, axisType).rangeSpan;
    if (span !== undefined && !spans.includes(span)) {
      spans.push(span);
    }
  }
  return spans.length > 0 ? { rangeSpans: spans } : {};
}

/**
 * The one route from a served Application Definition to a live {@link AppModel}.
 *
 * It awaits the complete icon set (ADR-0030 / #162) before parsing. That ordering is an **invariant,
 * not a hint**: the built-in glyphs ship in the main bundle and the rest of Phosphor is a separate
 * chunk, so a metadata-named icon resolved before the chunk lands would render the `unknown`
 * placeholder for a frame and then correct itself — indistinguishable, on screen, from a mistyped
 * name.
 *
 * The invariant is enforced by the shape rather than by discipline. {@link parseAppModel} — the pure
 * parser, which knows nothing about icons — is **not exported from the package**, so no application
 * can reach an `AppModel` without having awaited this, including through the ETag-cached path that
 * arrives at interpretation with no network wait at all.
 */
export async function interpret(json: string): Promise<AppModel> {
  await loadIconSet();
  return parseAppModel(json);
}

/**
 * Parses the Application Definition JSON into the shell's {@link AppModel}.
 *
 * Package-internal on purpose — see {@link interpret}, which is the exported route and the one that
 * carries the icon-set ordering guarantee. Exported from this module only so the interpreter's own
 * tests can exercise parsing without the chunk.
 */
export function parseAppModel(json: string): AppModel {
  const root = obj(JSON.parse(json));
  // Schema-version gate (doc 07 §Versioning, ADR-0022 extending ADR-0015): tolerate an unknown
  // MINOR within a known major (interpret with the rules we know — additive metadata is inert);
  // hard-error only on a MAJOR mismatch (the shell shows the incompatibility screen). A missing or
  // unparseable version is treated as 1.x (legacy documents predate the field's enforcement).
  const versionParts = /^(\d+)\.(\d+)/.exec(str(root['metadataVersion']));
  const versionMajor = versionParts?.[1];
  if (versionMajor !== undefined && versionMajor !== '1') {
    throw new Error(
      `unsupported metadataVersion major ${versionMajor} (this client interprets major 1)`
    );
  }
  // Fields validated from a given minor are HONORED only from it (ADR-0023: `chrome.topbar.pins`
  // is 1.2+; in an older document the field is ignored — publish tolerates unknown chrome
  // subfields there, so honoring it would mean acting on unvalidated data).
  const schema12 = versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 2;
  // The gauge binding is 1.3+ (#123) and the pie binding 1.4+ (#124): same rule — an older
  // KNOWN minor never honors them.
  const schema13 = versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 3;
  const schema14 = versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 4;
  const schema15 = versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 5;
  // The x-axis range is 1.7+ (#137). Bundled rather than threaded as a fourth positional boolean:
  // four same-typed params in a row is a transposition waiting to happen.
  const gates: SchemaGates = {
    v13: schema13,
    v14: schema14,
    v15: schema15,
    v17: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 7,
    v18: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 8,
    // 1.9 (ADR-0029 §6): `toolbars` replaces `primary` and the two toolbar placements.
    v19: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 9,
    // 1.11 (ADR-0033): `record`, `params`, `parameter`. NUMERIC compare, as every gate here does —
    // `'1.10' < '1.9'` lexically, which #158 already paid for once.
    v111: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 11,
    v112: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 12,
    // 1.13 (ADR-0034): a column `format`. The field is OLDER than the version — it was parsed and
    // ignored before — so an un-gated reader would start honouring a pattern in a document that
    // predates the grammar, which publish rejects and which may well hold a pre-1.13 value meaning
    // something else entirely.
    v113: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 13,
    // 1.14 (ADR-0035): a source table's `params`. Gated for the reason 1.13 is — publish rejects the
    // field before this version, so an un-gated reader would honour a scope in a document publish
    // would refuse, and send `Subscribe.params` for it. The field being older than the version is
    // exactly the case a gate exists for.
    v114: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 14,
    // 1.15 (ADR-0035): params widen to `table` views. Gated for the same reason 1.13 is — the field
    // is older than the version, so an un-gated reader would scope a subscription from a document
    // written when publish rejected the very thing it is now acting on.
    v115: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 15,
    // 1.16 (ADR-0035 §4): a source table's `mode`. Read for the first time here (slice 4d) — the
    // definition has carried it since 1.16 and the client simply never looked, which is why this is
    // a model field and not a metadata version bump.
    v116: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 16,
    // 1.20 (#230): a view column's `hidden`. Gated because an OLDER document that happens to carry
    // the key means nothing by it — publish did not validate it then, so reading it would make a
    // column vanish from a view that has rendered it for a year.
    v120: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 20,
    v122: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 22,
    v123: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 23,
    v124: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 24,
    v125: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 25,
    v127: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 27,
    v130: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 30,
    v131: versionMajor === '1' && Number(versionParts?.[2] ?? '0') >= 31,
    minor: versionMajor === '1' ? Number(versionParts?.[2] ?? '-1') : -1,
  };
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
    const history = historySourceOf(t);
    tables.set(id, {
      id,
      kind: t['type'] === 'virtual' ? 'virtual' : 'source',
      columns: arr(t['columns'])
        .map(obj)
        .filter((c) => str(c['id']) !== '')
        .map((c) => ({ id: str(c['id']), type: str(c['type']) })),
      key: roles(t['key']),
      requiredRoles: roles(t['requiredRoles']),
      params: gates.v114 ? interpretTableParams(t['params']) : [],
      // Whether the FRAMEWORK re-materialises this table (ADR-0035 §4). The client needs it for one
      // thing: not offering a refresh where there is nothing to re-read.
      pull: gates.v116 && t['type'] !== 'virtual' && str(t['mode']) === 'snapshot',
      ...(history === undefined ? {} : { historySource: history }),
    });
  }

  // Commands are indexed BEFORE the panels, because an action's publish-mirroring drops need them:
  // ADR-0029 §1 makes a dropdown's chosen param and a toggle's unbound-required-param rule properties
  // of the TARGET COMMAND, not of the action alone. Interpreting actions first would have left the
  // interpreter unable to see the very declaration the rule is about — and a rule that cannot be
  // evaluated is a rule the server enforces alone, which is the drift the shared vectors exist to
  // catch. Nothing here depends on panels, so the move is order-only.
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
      // ADR-0029 §9. Only `true` counts: anything else (absent, a string "true", a number) leaves the
      // form on its declared static defaults, which is the behaviour every document has today.
      ...(c['defaultsFromServer'] === true ? { defaultsFromServer: true } : {}),
      // Keep every declared param, even an unrecognised type: the field contract validates it as
      // "unsupported type", so a required newer-than-client param fails the form closed (forms-engine.md
      // failure modes) rather than being silently dropped and submitted incomplete.
      params: arr(c['params'])
        .map(obj)
        .map((p) => interpretParam(p, gates.minor >= 34))
        .filter((p) => p.id !== ''),
    });
  }

  // The scoped action registry is populated as panels are interpreted (panel/view/row `actions[]`), then
  // completed with the top-level global actions + the lowered menu items (buildActions, below).
  const actions = new ActionRegistry();
  const actionDeps: ActionDeps = { commands, tables, schema19: gates.v19 };
  const panels = new Map<string, PanelModel>();
  for (const raw of arr(root['panels'])) {
    const p = obj(raw);
    const id = str(p['id']);
    if (!id) {
      continue;
    }
    panels.set(id, interpretPanel(id, p, actions, tables, gates, actionDeps));
  }

  // sounds[] (doc 07): { event, default, userCustomizable } → SoundDeclaration. userCustomizable is true
  // unless explicitly false (the sound map treats absent as customizable).
  const seenEventClasses = new Set<string>();
  const sounds: SoundDeclaration[] = arr(root['sounds'])
    .map(obj)
    .map((s) => ({
      eventClass: str(s['event']),
      asset: str(s['default']),
      userCustomizable: s['userCustomizable'] !== false,
    }))
    .filter((s) => s.eventClass !== '' && s.asset !== '')
    // The asset must be checked HERE, not only where the sound map loads declarations (#141). Since
    // ADR-0027 the declaration has a SECOND consumer: it becomes the emitted `sound.<event>` setting's
    // `default`, and a declaration default is not a stored value, so nothing downstream validates it.
    // Left unchecked, an unsafe ref from a server that never validated it would reach the settings
    // dialog and its preview — around both of #141's guards.
    .filter((s) => isSafeAssetRef(s.asset))
    // ADR-0027: an event class becomes a `sound.<event>` SETTING id, so one that is not a well-formed
    // id would emit an unusable control. Duplicates are dropped rather than last-wins because the map
    // IS last-wins: keeping both would let a locked declaration and a customizable one disagree about
    // whether the emitted control does anything. Both are publish-rejected server-side; these are the
    // defensive drops for a document that reached a client anyway.
    .filter((s) => {
      if (!isSettingId(s.eventClass)) {
        return false;
      }
      if (seenEventClasses.has(s.eventClass)) {
        return false;
      }
      seenEventClasses.add(s.eventClass);
      return true;
    });

  const themes = interpretThemes(root);
  const dt = obj(root['defaultThemes']);
  const defaultThemes = {
    light: str(dt['light']) || undefined,
    dark: str(dt['dark']) || undefined,
    density: str(dt['density']) || undefined,
  };

  // Global actions register LAST, and each container's default pin list is derived from every
  // registered action — so the registry has to be complete before the settings below are built.
  const menus = buildActions(root, actions, actionDeps);
  // The framework's own actions join the registry here, after the document's and before the pin
  // defaults are derived from it — a pin list naming an action the registry does not hold is pruned,
  // so an emission after this point would be dropped from the very list it belongs in.
  actions.register({ kind: 'global' }, moveToWindowAction(gates.v19));
  actions.register({ kind: 'global' }, linkPanelAction(gates.v19));
  actions.register({ kind: 'global' }, linkPanelFromListAction(gates.v19));
  actions.register({ kind: 'global' }, unlinkPanelAction(gates.v19));
  // Registered at GLOBAL scope like the rest, which is what makes one declaration serve every view:
  // a container is addressable from a scope at or below it, so a global action opting into
  // `view-toolbar` inherits into every view's bar. Its guard then decides where it appears.
  actions.register({ kind: 'global' }, refreshAction(gates.v19));
  actions.register({ kind: 'global' }, searchAction(gates.v19));
  actions.register({ kind: 'global' }, columnsAction(gates.v19));

  // settings[] (doc 07): app-declared setting declarations; invalid ones (bad type / no valid scope /
  // blank id / the framework-only `action` type) are dropped, and `chrome.*` / `theme.*` / `dialog.*`
  // ids are framework-reserved (dropped). The framework-emitted chrome label-style, dialog
  // presentation, theme/density (visible Appearance rows from ADR-0023), Themes action, and topbar
  // pin-list settings are appended. All register with SettingsService.
  const appSettings = arr(root['settings'])
    .map(obj)
    .map(interpretSettingDecl)
    .filter((d): d is SettingDeclaration => d !== null)
    .filter(
      (d) =>
        !d.id.startsWith(CHROME_SETTING_PREFIX) &&
        !d.id.startsWith(THEME_SETTING_PREFIX) &&
        !d.id.startsWith(DIALOG_SETTING_PREFIX) &&
        !d.id.startsWith(SOUND_SETTING_PREFIX) &&
        // `action:` joins the reserved namespaces at 1.9 (ADR-0029 §6): one pin list holds both
        // settings ids and `action:` entries, and a setting named like one would make a single
        // stored string mean two things. The server rejects it; this is the mirroring DROP, which
        // every other rule in this slice has and which this one was missing.
        !(gates.v19 && d.id.startsWith(ACTION_PIN_PREFIX))
    );
  const settings: SettingDeclaration[] = [
    ...appSettings,
    ...soundOverrideSettings(sounds),
    ...chromeLabelStyleSettings(root),
    ...dialogPresentationSettings(root),
    ...themeAxisSettings(defaultThemes),
    chromeThemesAction(),
    chromeTopbarPinsSetting(root, schema12, appSettings, actions),
    ...(gates.v19
      ? [
          containerPinsSetting('panel-header', 'Panel header pins', actions),
          containerPinsSetting('view-toolbar', 'View toolbar pins', actions),
        ]
      : []),
  ];

  // Resolve chart time-axis units (issue #111): a `time` x-axis over a wire `timestamp` column
  // carries epoch MICROSECONDS (the FieldValue contract), while ECharts' time axis expects epoch
  // millis — flag the axis so the series pump divides by 1000. An int64 x column an app already
  // populates with millis is untouched, as is a chart over a table with no declared column for
  // the ref (a pipeline-derived virtual table declares none, so its schema is only known at
  // runtime — chart-view.tsx keeps the SUBSCRIBED-schema fallback for those).
  //
  // A `last`-aggregate virtual table is the case the fallback should NOT have to handle (#136): its
  // x column is carried unchanged from a SOURCE table that DOES declare a type, so it resolves
  // statically here. That matters beyond tidiness — the runtime fallback amends the config and
  // re-inits the chart, and until it lands the first points are pumped unconverted, so a chart that
  // could resolve statically would otherwise paint one frame 1000× off and then rebuild its series.
  const axisColumnType = (tableRef: string, column: string): string | undefined => {
    const table = tables.get(tableRef);
    const declared = table?.columns.find((c) => c.id === column);
    if (declared !== undefined) {
      return declared.type;
    }
    const source = table?.historySource;
    if (source === undefined) {
      return undefined;
    }
    const inputColumn = source.columnOf[column];
    return inputColumn === undefined
      ? undefined
      : tables.get(source.table)?.columns.find((c) => c.id === inputColumn)?.type;
  };
  for (const panel of panels.values()) {
    const resolveChartAxes = (node: LayoutNode): void => {
      if (node.kind === 'split') {
        for (const child of node.children) {
          resolveChartAxes(child.node);
        }
        return;
      }
      const cc = node.view.chartConfig;
      if (cc !== undefined && cc.xAxis.type === 'time' && node.view.table !== undefined) {
        if (axisColumnType(node.view.table, cc.xAxis.column) === 'timestamp') {
          cc.xAxis.microsToMillis = true;
        }
      }
    };
    resolveChartAxes(panel.layout);
  }

  // Top-level app-declared custom context types (panel linking, ADR-0016 / doc 07).
  const contextTypes: ContextTypeDecl[] = arr(root['contextTypes'])
    .map(obj)
    .filter((t) => str(t['type']) !== '')
    .map((t) => ({ type: str(t['type']), fields: strRecord(t['fields']) ?? {} }));

  return {
    app,
    tables,
    panels,
    commands,
    sounds,
    settings,
    menus,
    actions,
    themes,
    defaultThemes,
    contextTypes,
    ...(gates.v124 ? interpretFirstRun(root) : { eventLog: false }),
  };
}

/**
 * 1.24 (ADR-0049): `defaultWorkspace` and `chrome.eventLog`. Lenient (ADR-0015): publish refuses a
 * malformed one; should it reach the client anyway, the strings it finds are kept and anything else is
 * dropped. An id naming no panel is skipped at open time, as it always was.
 */
function interpretFirstRun(root: Json): Pick<AppModel, 'defaultWorkspace' | 'eventLog'> {
  const chrome = obj(root['chrome']);
  const log = chrome['eventLog'];
  const eventLog = typeof log === 'object' && log !== null && !Array.isArray(log);
  const raw = root['defaultWorkspace'];
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return { eventLog };
  }
  const node = raw as Json;
  const panels = arr(node['panels']).filter((p): p is string => typeof p === 'string');
  const links: Record<string, string[]> = {};
  const rawLinks = node['links'];
  if (typeof rawLinks === 'object' && rawLinks !== null && !Array.isArray(rawLinks)) {
    for (const [sink, sources] of Object.entries(rawLinks as Json)) {
      if (Array.isArray(sources)) {
        links[sink] = sources.filter((x): x is string => typeof x === 'string');
      }
    }
  }
  return { eventLog, defaultWorkspace: { panels, links } };
}

/** Reserved id namespace for actions the framework lowers from `menus[]`; a metadata `name` may not use it. */
const LEGACY_MENU_PREFIX = 'legacy-menu:';

// Framework builtins the shell dispatches (ADR-0019 Phase A). This map is the single source of the
// **supported** builtin set (chrome owns the matching dispatch) plus each one's default label + icon, so a
// lowered `builtin` menu item renders sensibly. A `builtin` target naming anything else fails closed (the
// action is dropped) rather than rendering a dead no-op button.
// `BuiltinIcon`, not `IconRef`. These are framework-authored glyphs on the topbar — chrome the shell
// draws before it connects — so naming one that lives only in the lazy chunk would paint the unknown
// placeholder until it landed (ADR-0030). `IconRef` is `string | {asset}` and would accept it.
const BUILTIN_ACTION_DEFAULTS: Record<
  string,
  { label: string; icon: BuiltinIcon; description?: string }
> = {
  notifications: { label: 'Notifications', icon: 'bell' },
  settings: { label: 'Settings', icon: 'settings' },
  // Opens the panel-catalog dialog (ADR-0022 slice 3) — the topbar's fixed affordance is this
  // same builtin, and dispatchAction routes it to dialog.sc-panel-catalog.
  'add-panel': { label: 'Add Panel', icon: 'plus', description: 'Add a panel to the layout' },
};

/** Parse an icon ref (doc 07): a non-empty named token, or a `{ asset }` object; else undefined. */
function iconRef(value: unknown): IconRef | undefined {
  if (typeof value === 'string') {
    return value || undefined;
  }
  const asset = str(obj(value)['asset']);
  return asset ? { asset } : undefined;
}

/** A `builtin` target for a **supported** framework builtin, or null (fail-closed) for anything else. */
function supportedBuiltinTarget(action: string): ActionTarget | null {
  return action in BUILTIN_ACTION_DEFAULTS ? { kind: 'builtin', action } : null;
}

/** The presence-discriminated target keys (doc 07). `command`/`intent` are Phase B; both count for arity. */
const TARGET_KEYS = ['openPanel', 'builtin', 'command', 'intent'] as const;

/**
 * Interpret a presence-discriminated action `target` (doc 07). A target must declare **exactly one** of
 * the keys — a mixed/multi-target object (e.g. `{ openPanel, command }`) fails closed rather than silently
 * resolving its Phase-A key. Phase A resolves `openPanel` and a **supported** `builtin`; a `command`/
 * `intent` (Phase B), unsupported builtin, empty value, or malformed target returns null (dropped).
 */
function actionTarget(value: unknown): ActionTarget | null {
  const t = obj(value);
  const declared = TARGET_KEYS.filter((k) => Object.hasOwn(t, k));
  if (declared.length !== 1) {
    return null; // no target, or more than one (ambiguous / mixes a Phase-B target) → fail closed
  }
  const key = declared[0];
  if (key === 'openPanel') {
    const panel = str(t['openPanel']);
    return panel !== '' ? { kind: 'openPanel', panel } : null;
  }
  if (key === 'builtin') {
    const action = str(t['builtin']);
    return action !== '' ? supportedBuiltinTarget(action) : null;
  }
  if (key === 'command') {
    return commandTarget(t);
  }
  return intentTarget(t);
}

/**
 * Interpret an `intent` action target (ADR-0016 Phase 2, #69): a non-empty intent name + an optional FDC3
 * {@link IntentContext}. If a `context` is present it must be a non-null, non-array object with a non-empty
 * string `type` (FDC3 requires it); anything else fails closed (drops the action) rather than dispatching an
 * intent with a broken payload. Handler resolution is by intent name in the MVP (context-type filtering is a
 * documented Phase-2 follow-up).
 */
function intentTarget(t: Json): ActionTarget | null {
  const intent = str(t['intent']);
  if (isBlank(intent)) {
    return null;
  }
  const rawContext = t['context'];
  if (rawContext === undefined) {
    return { kind: 'intent', intent };
  }
  if (typeof rawContext !== 'object' || rawContext === null || Array.isArray(rawContext)) {
    return null; // a context must be a JSON object
  }
  const ctx = rawContext as Record<string, unknown>;
  const type = typeof ctx['type'] === 'string' ? ctx['type'] : '';
  if (isBlank(type)) {
    return null; // FDC3 Context requires a non-empty string `type`
  }
  return { kind: 'intent', intent, context: { ...ctx, type } };
}

/**
 * Interpret a `command` action target (ADR-0019 B5a): the command id, an optional `bind` map (each value
 * is an **action-expression string** evaluated against the surface's context to prefill a command param —
 * a literal is a quoted expression, e.g. `"'BUY'"`), and `mode` (`form` only; `submit` is deferred, so a
 * non-`form` mode fails closed). Returns null (dropping the action) on any malformed part: empty command,
 * non-`form` mode, a non-string bind source, or a bind expression that won't parse.
 */
function commandTarget(t: Json): ActionTarget | null {
  const command = str(t['command']);
  if (command === '') {
    return null;
  }
  // ABSENT means `form`; PRESENT-but-not-one-of-the-two fails closed, including a non-string and an
  // empty string. `str()` flattens `{}`, `42` and `""` to '', so without the presence check a
  // malformed mode would silently mean `form` — the publish check refuses it for the same reason.
  const modeDeclared = t['mode'] !== undefined && t['mode'] !== null;
  const rawMode = modeDeclared ? str(t['mode']) : 'form';
  if (rawMode !== 'form' && rawMode !== 'submit') {
    return null; // an unknown invocation mode fails closed, as an unknown bulk mode does
  }
  const rawBulk = t['bulk'];
  if (rawBulk !== undefined && rawBulk !== 'per-row' && rawBulk !== 'array') {
    return null; // an unknown bulk mode fails closed
  }
  const target: {
    kind: 'command';
    command: string;
    bind?: Record<string, CompiledExpr>;
    bulk?: 'per-row' | 'array';
    param?: string;
    mode: 'form' | 'submit';
    confirm?: string;
  } = { kind: 'command', command, mode: rawMode };
  const confirm = str(t['confirm']);
  if (confirm !== '') {
    if (rawMode !== 'submit') {
      // A confirm under `form` mode would gate OPENING the form, not submitting the command. Publish
      // rejects it; dropping the action here rather than silently ignoring the confirm keeps the two
      // sides agreeing about what the document means.
      return null;
    }
    target.confirm = confirm;
  }
  // Kept verbatim; whether it is REQUIRED, and whether it names a usable param, is a control-type
  // question and so belongs with the control rules in `interpretAction`, which can see the command.
  const param = str(t['param']);
  if (param !== '') {
    target.param = param;
  }
  if (rawBulk === 'per-row' || rawBulk === 'array') {
    target.bulk = rawBulk; // `array` (#67 slice 3) collects a `list` param from the selection into one command
  }
  const rawBind = t['bind'];
  if (rawBind === undefined) {
    return target;
  }
  if (typeof rawBind !== 'object' || rawBind === null || Array.isArray(rawBind)) {
    return null;
  }
  const bind: Record<string, CompiledExpr> = {};
  for (const [param, source] of Object.entries(rawBind)) {
    if (typeof source !== 'string') {
      return null; // a bind source must be an action-expression string
    }
    try {
      bind[param] = compile(source);
    } catch {
      return null; // a bind expression that won't parse drops the whole action (fail-closed)
    }
  }
  target.bind = bind;
  return target;
}

/**
 * Compile an optional action guard (`@soliscode/expr`). An absent/empty guard is undefined; a
 * present-but-non-string value (e.g. `enabledWhen: 42`) or a source that won't parse **throws**, so
 * `interpretAction` drops the whole action (fail-closed — a malformed guard never renders unguarded).
 */
function guard(value: unknown): CompiledExpr | undefined {
  if (value === undefined || value === null) {
    return undefined;
  }
  if (typeof value !== 'string') {
    throw new TypeError('action guard must be a string');
  }
  const src = value.trim();
  return src === '' ? undefined : compile(src);
}

/** Interpret a view/row `selection` requirement; undefined when absent. */
function selectionSpec(value: unknown): SelectionSpec | undefined {
  if (typeof value !== 'object' || value === null) {
    return undefined;
  }
  const s = obj(value);
  const mode = s['mode'] === 'single' ? 'single' : 'multi';
  const min = num(s['min']);
  const max = num(s['max']);
  return { mode, ...(min !== undefined ? { min } : {}), ...(max !== undefined ? { max } : {}) };
}

/**
 * Interpret one `actions[]` entry (doc 07) into an ActionModel; null if unnamed, reserved-namespace, a
 * Phase B target (`command`/`intent`), or a guard that fails to parse (fail-closed — a malformed
 * `enabledWhen`/`visibleWhen` drops the whole action rather than rendering it always-enabled).
 */
const ACTION_CONTROLS = new Set<ActionControl>(['button', 'toggle', 'dropdown']);

/**
 * The settings scope a settings-backed toggle reads and writes, from the scope the ACTION is declared
 * at (ADR-0029 §2).
 *
 * Derived rather than declared, because the intuitive reading is the only defensible one: a toggle in a
 * panel header changes *that panel*, and one in the app menu changes the app. A field would let a
 * document say "a panel toggle that silently changes every panel", which is the class of surprise this
 * framework keeps having to un-ship.
 *
 * `row` returns null — settings have no row scope, so a row-scope settings toggle is a drop (and a
 * publish error), not a write that lands somewhere unexpected.
 */
function settingScopeForAction(scope: ActionScope['kind']): Scope | null {
  switch (scope) {
    case 'panel':
      return 'panel';
    case 'view':
    case 'row':
      // No store routes these. `withPanelScope` (#146) handles `panel` only, and `view`/`row` fall
      // through to the connection store, whose `scopePathId` throws — so a view-scope toggle would
      // publish, render, and be unable to write: the exact "moves and springs back" failure this
      // slice exists to prevent. Found in MR review. `view` persistence is its own slice; `row` has
      // no settings scope at all.
      return null;
    default:
      return 'app'; // global, and the internal `menu` bucket
  }
}

/**
 * Parse `control` (ADR-0029 §1). Absent ⇒ `button`; an UNKNOWN value returns null so the caller drops
 * the action — never a guess at a surface, matching how `placement` already fails closed.
 */
function actionControl(value: unknown): ActionControl | null | undefined {
  if (value == null) {
    return undefined; // absent (undefined OR null) — the button default, no `control` on the model
  }
  const control = str(value);
  return ACTION_CONTROLS.has(control as ActionControl) ? (control as ActionControl) : null;
}

/**
 * Parse a toggle's `state` (ADR-0029 §2): exactly ONE of `setting` / `when` / `table`, else null.
 *
 * Zero sources and several are both errors for the same reason — a toggle that cannot say what it
 * reflects renders a state it does not have. `when` additionally requires a scope whose context can
 * supply the data; that check needs the scope and so lives in {@link interpretAction}.
 */
function toggleState(value: unknown): ToggleState | null {
  const raw = obj(value);
  const setting = str(raw['setting']);
  const hasWhen = raw['when'] !== undefined;
  const table = str(raw['table']);
  const sources = [setting !== '', hasWhen, table !== ''].filter(Boolean).length;
  if (sources !== 1) {
    return null;
  }
  if (setting !== '') {
    return { kind: 'setting', setting };
  }
  if (hasWhen) {
    try {
      const when = guard(raw['when']);
      return when ? { kind: 'when', when } : null;
    } catch {
      return null; // an unparseable state expression → drop, like any other guard
    }
  }
  const column = str(raw['column']);
  if (str(raw['key']) === '' || column === '') {
    return null;
  }
  try {
    const key = guard(raw['key']);
    // `keyColumn` is filled in by `boundStateUsable`, which is the step that proves the table has
    // exactly one — parsing cannot know it, and a placeholder that survived validation would be a
    // filter on the empty column.
    return key ? { kind: 'table', table, key, column, keyColumn: '' } : null;
  } catch {
    return null; // an unparseable key expression → drop, like any other action expression
  }
}

/**
 * Whether a bound toggle's `state.table` can actually observe what it claims (ADR-0029 §2, slice 1b-2).
 *
 * Three rules, each mirrored by a publish rejection:
 *
 *  - the **table** is declared, has exactly ONE key column, and the named `column` is a declared
 *    `bool` column of it. A single key column is what makes `state.key` resolve to an identity at all;
 *    the gauge already requires the same thing, after an unfiltered subscribe once sat behind a
 *    forever-awaiting dial. (A virtual table has no static schema, so its columns are not checked —
 *    the same carve-out every other column rule takes.)
 *  - the **key expression** may not read `selection.rows`. That is the ADR's one settled rule and the
 *    reason this slice exists: `selection.rows` carries values frozen at the last selection-set
 *    change, so keying a live subscription off it rebuilds the staleness one layer down. A key must
 *    be an IDENTITY — `row.key`, `selection.keys`, a literal — never a snapshot.
 *  - `row.*` resolves only at **row** scope, because no other context carries a row.
 *
 * The `selection` check FAILS CLOSED on an unanalysable use: `memberPathsOf` answers `undefined` when
 * it cannot resolve how `selection` is read, and an expression that cannot be proven not to read
 * `rows` is not proven safe.
 */
function boundStateUsable(
  state: Extract<ToggleState, { kind: 'table' }>,
  scope: ActionScope['kind'],
  deps: ActionDeps
): boolean {
  const table = deps.tables.get(state.table);
  if (!table || table.key.length !== 1) {
    return false;
  }
  state.keyColumn = table.key[0] ?? '';
  if (table.kind === 'source') {
    const column = table.columns.find((c) => c.id === state.column);
    if (!column || column.type !== 'bool') {
      return false;
    }
  }
  const readsRow = referencesRoot(state.key, 'row');
  if (readsRow && scope !== 'row') {
    return false;
  }
  const selectionPaths = memberPathsOf(state.key, 'selection');
  if (
    referencesRoot(state.key, 'selection') &&
    (selectionPaths === undefined || selectionPaths.has('rows'))
  ) {
    return false;
  }
  return true;
}

/** The declared params of a command target, or `[]` when the command is not declared. */
function paramsOf(
  target: Extract<ActionTarget, { kind: 'command' }>,
  deps: ActionDeps
): FieldDeclaration[] {
  return deps.commands.get(target.command)?.params ?? [];
}

/**
 * The command's REQUIRED params that the action neither binds nor (for a dropdown) collects.
 *
 * "Unbound" is computed against `target.bind`, exactly as ADR-0029 §1 specifies. A command the
 * document does not declare yields `[]` rather than "everything unbound": the missing-command case is
 * its own error, and reporting it as a fistful of unbound params would bury it.
 */
function unboundRequired(
  target: Extract<ActionTarget, { kind: 'command' }>,
  deps: ActionDeps
): string[] {
  const bound = new Set(Object.keys(target.bind ?? {}));
  if (target.param !== undefined) {
    bound.add(target.param);
  }
  return paramsOf(target, deps)
    .filter((p) => p.required === true && !bound.has(p.id))
    .map((p) => p.id);
}

/**
 * The param a dropdown collects, when the declaration is usable (ADR-0029 §3).
 *
 * All four conditions are the same rule seen from different sides — *the user picks one value, from a
 * known set, for a param nothing else supplies*:
 *  - `target.param` is declared, and names a param of the target command;
 *  - that param is `enum`-typed and carries a non-empty `values[]`, so there is something to show
 *    (server-supplied option lists are §7 and arrive with slice 6);
 *  - `bind` does not already supply it — a bound param is not the user's to choose;
 *  - it is the ONLY param left unbound, so picking a value completes the command.
 */
function dropdownParam(
  target: Extract<ActionTarget, { kind: 'command' }>,
  deps: ActionDeps
): FieldDeclaration | undefined {
  const name = target.param;
  if (name === undefined || Object.hasOwn(target.bind ?? {}, name)) {
    return undefined;
  }
  const params = paramsOf(target, deps);
  const chosen = params.find((p) => p.id === name);
  if (!chosen || chosen.type !== 'enum' || (chosen.values ?? []).length === 0) {
    return undefined;
  }
  const bound = new Set(Object.keys(target.bind ?? {}));
  const unbound = params.filter((p) => !bound.has(p.id));
  return unbound.length === 1 ? chosen : undefined;
}

/** The two placements the pin model retired at 1.9 (ADR-0029 §6). */
const RETIRED_PLACEMENTS = new Set(['toolbar', 'overflow']);

/**
 * The prefix distinguishing an action entry from a settings id in one ordered pin list (ADR-0029 §6).
 * Defined here rather than in `pin-policy` because the interpreter builds the DEFAULT lists and
 * `pin-policy` already depends on this module — the constant travels the way the dependency does.
 */
export const ACTION_PIN_PREFIX = 'action:';

/** The chrome containers that are toolbars, and therefore pinnable. Mirrors the Java TOOLBAR_CONTAINERS. */
export const TOOLBAR_CONTAINERS = ['topbar', 'panel-header', 'view-toolbar'] as const;
export type ToolbarContainer = (typeof TOOLBAR_CONTAINERS)[number];

/**
 * How deep a container's surface sits, against ActionScope: global 0, panel 1, view 2, row 3.
 *
 * Maps rather than object literals because both are looked up by a plain `string` — an unvalidated
 * container name out of a document. A `Record<ToolbarContainer, number>` would need a cast at the
 * lookup, and that cast would assert the key exists, quietly turning the `undefined` check below into
 * dead code the compiler then flags as unnecessary. The Map's `get` is honestly partial.
 */
const CONTAINER_DEPTH = new Map<string, number>([
  ['topbar', 0],
  ['panel-header', 1],
  ['view-toolbar', 2],
]);
const SCOPE_DEPTH = new Map<string, number>([
  ['global', 0],
  ['panel', 1],
  ['view', 2],
  ['row', 3],
  ['menu', 0],
]);

/**
 * A container is addressable from a scope when it sits at or BELOW it — how a panel-scope action
 * reaches every view toolbar beneath it (ADR-0029 §6). Row scope gets its answer for free: ROW is
 * deeper than every container, so it addresses none.
 */
export function containerInScope(container: string, scope: string): boolean {
  const depth = CONTAINER_DEPTH.get(container);
  return depth !== undefined && depth >= (SCOPE_DEPTH.get(scope) ?? 0);
}

/**
 * Parse an action's `toolbars` map, dropping anything the server rejects — an unknown container, an
 * unknown state, a non-object. The publish rules are the authority; this is the mirroring DROP, so a
 * document that slipped past validation renders nothing rather than something invented.
 */
function toolbarMembership(raw: unknown): Record<string, 'pinned' | 'available'> | undefined {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return undefined;
  }
  const out: Record<string, 'pinned' | 'available'> = {};
  for (const [container, state] of Object.entries(raw as Record<string, unknown>)) {
    if (
      (TOOLBAR_CONTAINERS as readonly string[]).includes(container) &&
      (state === 'pinned' || state === 'available')
    ) {
      out[container] = state;
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

function interpretAction(
  raw: Json,
  scope: ActionScope['kind'],
  deps: ActionDeps
): ActionModel | null {
  const id = str(raw['name']);
  if (id === '' || id.startsWith(LEGACY_MENU_PREFIX) || id.startsWith(CHROME_SETTING_PREFIX)) {
    // Unnamed, squatting the reserved lowered-menu namespace, or squatting the framework's own
    // `chrome.` namespace (#119) → dropped.
    //
    // `chrome.` has been reserved for SETTINGS ids since ADR-0023 and is now reserved for action
    // names too, because the framework emits actions of its own (`chrome.move-to-window`). Surface
    // resolution is nearest-scope-wins, so without this an app could declare a PANEL-scoped action
    // with the framework's global id and shadow it outright — its panel headers would keep the
    // affordance's label and icon while running the app's target instead. The server rejects the
    // prefix (the authority); this is the mirroring drop.
    return null;
  }
  const control = actionControl(raw['control']);
  if (control === null) {
    return null; // an unrecognized control — never render it as something else
  }
  const declaredPlacement = str(raw['placement']);
  const placement =
    declaredPlacement === '' ||
    (deps.schema19 && RETIRED_PLACEMENTS.has(declaredPlacement)) ||
    // `menu` retires at 1.9 (ADR-0029 §5 as gated): every member of a surface is in that surface's
    // menu, so the value describes the default rather than a choice. The server rejects it; this is
    // the mirroring drop of the FIELD, not of the action.
    (deps.schema19 && declaredPlacement === 'menu')
      ? undefined
      : declaredPlacement;
  const toolbars = deps.schema19 ? toolbarMembership(raw['toolbars']) : undefined;
  const isToggle = control === 'toggle';
  // Icons are exclusive BY CONTROL TYPE (§4). A toggle declaring a single `icon` would render the same
  // glyph in both states; a button declaring `icons` would render none. Both are drops, not fallbacks.
  const icons = toggleIcons(raw['icons']);
  // `iconRef(...)`, not `!== undefined`: `icon: null` resolves to no glyph, so it is ABSENT — testing
  // the raw value made a null count as a declared icon and dropped an otherwise-valid toggle. The
  // shared vectors caught it; the Java side uses the same resolves-to-a-glyph test.
  if (isToggle ? icons === undefined || iconRef(raw['icon']) !== undefined : icons !== undefined) {
    return null;
  }
  if (!isToggle && raw['state'] !== undefined && raw['state'] !== null) {
    return null; // `state` belongs to a toggle; on anything else it is dead metadata, and the server
    // rejects it for the same reason — the two sides must agree on what publishes.
  }
  const state = isToggle ? toggleState(raw['state']) : undefined;
  if (isToggle && state === null) {
    return null; // a toggle with zero or several state sources reflects a state it does not have
  }
  // §2: flipping a setting IS the action, so a settings-backed toggle declares no `target` — and a
  // data-backed one must declare one, or the click reaches nothing.
  // `== null` covers undefined AND null: a null target is absent on both sides, not a declared-but-
  // empty one (the same null-as-absent rule the icon check needed).
  if (isToggle && (state?.kind === 'setting') !== (raw['target'] == null)) {
    return null;
  }
  if (state?.kind === 'when' && scope !== 'row') {
    // ADR-0029 §2 as AMENDED: row scope only. The pending rule needs the control to observe the
    // authoritative value, and the grid row is the only surface that does — a view toolbar reads a
    // selection snapshot the grid pushes on selection change, not on a data rebind, so a toggle there
    // would show stale state and pend forever. Rendering *unchecked* anywhere else would claim
    // "known false" about state never read. The server rejects this at publish; this is the
    // defensive half.
    return null;
  }
  if (state?.kind === 'table' && !boundStateUsable(state, scope, deps)) {
    return null;
  }
  let target: ActionTarget | null;
  if (state?.kind === 'setting') {
    const settingScope = settingScopeForAction(scope);
    if (settingScope === null) {
      // Row scope has no settings scope — the cascade is global/app/panel/view. Typed as a drop rather
      // than a runtime guard beside a `Scope` assertion, so it cannot be deleted without a type error.
      return null;
    }
    target = { kind: 'setting', setting: state.setting, scope: settingScope };
  } else {
    target = actionTarget(raw['target']);
  }
  if (target === null) {
    return null;
  }
  // ADR-0029 §1: a toggle and a dropdown both SUBMIT, so everything the command needs must already be
  // bound. An unbound REQUIRED param would publish, render, and then submit a command the server has
  // to reject — a control that works right up until it is used.
  if (control !== undefined && control !== 'button' && target.kind === 'command') {
    if (unboundRequired(target, deps).length > 0) {
      return null;
    }
  }
  let choiceValues: string[] | undefined;
  if (control === 'dropdown') {
    const chosen = target.kind === 'command' ? dropdownParam(target, deps) : undefined;
    if (!chosen) {
      return null;
    }
    if (target.kind === 'command' && target.bulk !== undefined) {
      // A dropdown submits ONE command carrying the picked value (§3); it never fans out, and the
      // invoke path returns before the bulk handling entirely. Declaring `bulk` here would be
      // metadata that says one thing and does another — dropped, and rejected at publish.
      return null;
    }
    // Resolved HERE, once, rather than by each surface at render. The interpreter is the only place
    // that has already proved the param usable, so re-deriving it per surface would be six copies of
    // a rule that has one owner — and would introduce a "surface could not resolve the command"
    // state that cannot actually happen. (§7's server-supplied options replace this set at OPEN
    // time; they do not change where the declared set comes from.)
    choiceValues = [...(chosen.values ?? [])];
  } else if (target.kind === 'command' && target.param !== undefined) {
    return null; // `param` is the dropdown's chosen value; on anything else it is dead metadata
  }
  if (control === 'dropdown' && target.kind === 'command' && target.confirm !== undefined) {
    // A dropdown submits the moment a value is picked, through its own path, so there is nowhere a
    // gate could sit that is not "after the user already chose". Publish rejects this; dropping it
    // here keeps the two sides agreeing rather than rendering a control whose confirmation never runs.
    return null;
  }
  if (control !== 'dropdown' && raw['optionsFromServer'] === true) {
    // Only a dropdown has a value set for the server to replace. On anything else the flag would
    // publish, mean nothing, and leave whoever wrote it believing a round-trip happens.
    return null;
  }
  if ((state?.kind === 'when' || state?.kind === 'table') && target.kind !== 'command') {
    // A data-backed toggle SETS a value — BOTH forms — and only a command target carries one. An
    // intent, an `openPanel` or a builtin would publish cleanly and then refuse every click, because
    // the submit path has no command to send: the "control that publishes cleanly and is then not the
    // control that was declared" failure this framework keeps producing. Rejected at publish, dropped
    // here.
    return null;
  }
  let enabledWhen: CompiledExpr | undefined;
  let visibleWhen: CompiledExpr | undefined;
  try {
    enabledWhen = guard(raw['enabledWhen']);
    visibleWhen = guard(raw['visibleWhen']);
  } catch {
    return null; // a guard that won't parse → drop the action (fail-closed)
  }
  return {
    id,
    label: str(raw['label'], id),
    icon: iconRef(raw['icon']),
    description: str(raw['description']) || undefined,
    target,
    ...(roles(raw['requiredRoles']).length > 0
      ? { requiredRoles: roles(raw['requiredRoles']) }
      : {}),
    ...(enabledWhen ? { enabledWhen } : {}),
    ...(visibleWhen ? { visibleWhen } : {}),
    ...(selectionSpec(raw['selection']) ? { selection: selectionSpec(raw['selection']) } : {}),
    ...(placement !== undefined ? { placement } : {}),
    ...(str(raw['menuLocation']) ? { menuLocation: str(raw['menuLocation']) } : {}),
    ...(deps.schema19 && str(raw['menuGroup']) ? { menuGroup: str(raw['menuGroup']) } : {}),
    ...(deps.schema19 && typeof raw['menuOrder'] === 'number' && Number.isInteger(raw['menuOrder'])
      ? { menuOrder: raw['menuOrder'] }
      : {}),
    // `primary` and the two toolbar placements are publish ERRORS at 1.9 and dropped here, so a
    // document that slipped past an older validator cannot render from a field 1.9 retired.
    ...(!deps.schema19 && raw['primary'] === true ? { primary: true } : {}),
    ...(deps.schema19 ? { pinModel: true } : {}),
    ...(toolbars !== undefined ? { toolbars } : {}),
    ...(control !== undefined ? { control } : {}),
    ...(icons !== undefined ? { icons } : {}),
    ...(state?.kind === 'when' || state?.kind === 'table' ? { state } : {}),
    ...(choiceValues === undefined ? {} : { choiceValues }),
    ...(raw['optionsFromServer'] === true ? { optionsFromServer: true } : {}),
  };
}

/**
 * Parse a toggle's `icons: { on, off }` (ADR-0029 §4) — BOTH glyphs or nothing. A half-declared pair is
 * `undefined` and therefore a drop at the call site, rather than one state silently rendering blank.
 */
function toggleIcons(value: unknown): { on: IconRef; off: IconRef } | undefined {
  if (value === undefined) {
    return undefined;
  }
  const raw = obj(value);
  const on = iconRef(raw['on']);
  const off = iconRef(raw['off']);
  return on !== undefined && off !== undefined ? { on, off } : undefined;
}

/**
 * Complete the {@link ActionRegistry} with the top-level global `actions[]` (the panel/view/row scopes
 * were already registered while interpreting the panels) and build the menu models (ADR-0019). Global
 * actions register at `global` scope; then each **actionable** `menus[]` item lowers into a generated
 * `legacy-menu:<menuId>:<index>` action at the internal `menu` scope (menu-bar only — never inherited
 * into a panel/view/row surface) and references it only on a successful registration. Separators /
 * unknown item types survive as no-action menu entries so menu layout + order are preserved. Duplicate
 * ids are dropped (first-wins; the server validator rejects duplicate metadata names — the client drop
 * is defensive).
 */
function buildActions(root: Json, actions: ActionRegistry, deps: ActionDeps): MenuModel[] {
  for (const raw of arr(root['actions']).map(obj)) {
    const interpreted = interpretAction(raw, 'global', deps);
    // Global actions register through THIS path rather than `registerActions`, and so had never been
    // given the §7 scope-qualified wire id that path mints — a pre-existing gap, harmless while nothing
    // addressed a global action, and load-bearing now that a pin entry names one.
    const scopedId =
      interpreted === null ? undefined : scopedActionId({ kind: 'global' }, interpreted.id);
    const action =
      interpreted === null || scopedId === undefined ? interpreted : { ...interpreted, scopedId };
    if (action && !actions.register({ kind: 'global' }, action)) {
      console.warn(
        `[actions] duplicate action name "${action.id}" — dropping the later declaration`
      );
    }
  }

  return (
    arr(root['menus'])
      .map(obj)
      .filter((m) => str(m['id']) !== '')
      .map((m) => {
        const menuId = str(m['id']);
        const items: MenuItem[] = arr(m['items'])
          .map(obj)
          .map((item, index): MenuItem | null => {
            const type = str(item['type']);
            if (type === 'open-panel') {
              // Removed at metadataVersion 1.1 (ADR-0022); dropped in documents of ANY version so a
              // stored 1.0 document degrades to a thinner menu rather than a broken shell.
              console.error(
                `[menus] menu item type 'open-panel' was removed (ADR-0022) — dropping item ${String(
                  index
                )} of "${menuId}"; panels open via the panel-catalog dialog`
              );
              return null;
            }
            const target = menuItemTarget(type, item);
            if (target === null) {
              return { type }; // separator / unknown → a menu-layout entry with no action
            }
            const id = `${LEGACY_MENU_PREFIX}${menuId}:${String(index)}`;
            const registered = actions.register(
              { kind: 'menu' },
              {
                id,
                label: str(item['label']) || menuItemLabel(target),
                icon: iconRef(item['icon']) ?? menuItemDefaultIcon(target),
                description:
                  str(item['description']) || menuItemDefaultDescription(target) || undefined,
                target,
              }
            );
            // Only reference the action if it actually registered — a collision (e.g. two menus sharing an
            // id) leaves the later item action-less rather than pointing it at the incumbent's action.
            return registered ? { type, actionId: id } : { type };
          })
          .filter((item): item is MenuItem => item !== null);
        return { id: menuId, title: str(m['title'], menuId), items };
      })
      // A menu whose items all dropped (or that only holds separators) would render as an inert
      // heading — omit it, so a legacy 1.0 panel-only menu disappears rather than lingering (#108).
      .filter((menu) => menu.items.some((item) => item.actionId !== undefined))
  );
}

/**
 * The action target a `menus[]` item lowers to; null for a separator / unknown type or a builtin the
 * framework doesn't support (dropped, like the old resolveBuiltin skip) so no dead menu button
 * renders. `open-panel` never reaches here — buildActions drops the whole item (ADR-0022).
 */
function menuItemTarget(type: string, item: Json): ActionTarget | null {
  if (type === 'builtin') {
    const action = str(item['action']);
    return action !== '' ? supportedBuiltinTarget(action) : null;
  }
  return null;
}

/** Default label for a lowered menu item lacking an explicit one: the builtin's default. */
function menuItemLabel(target: ActionTarget): string {
  // A lowered menu item is only ever builtin (menuItemTarget); the other arms are unreachable but
  // kept exhaustive (return the target's own identifier as a defensive fallback).
  if (target.kind === 'builtin') {
    return BUILTIN_ACTION_DEFAULTS[target.action]?.label ?? target.action;
  }
  if (target.kind === 'openPanel') {
    return target.panel;
  }
  if (target.kind === 'command') {
    return target.command;
  }
  return target.kind === 'intent' ? target.intent : target.setting;
}

/** Default icon for a lowered menu item lacking an explicit one: the builtin's glyph. */
function menuItemDefaultIcon(target: ActionTarget): IconRef | undefined {
  return target.kind === 'builtin' ? BUILTIN_ACTION_DEFAULTS[target.action]?.icon : undefined;
}

/** Default description (hover) for a lowered menu item lacking one: the builtin's, if any. */
function menuItemDefaultDescription(target: ActionTarget): string | undefined {
  return target.kind === 'builtin'
    ? BUILTIN_ACTION_DEFAULTS[target.action]?.description
    : undefined;
}

/** Parse `themes[]` into typed theme definitions (provenance 'app'); the server validated them. */
function interpretThemes(root: Json): ThemeDefinition[] {
  return arr(root['themes'])
    .map(obj)
    .filter((t) => str(t['id']) !== '')
    .map((t): ThemeDefinition => {
      const id = str(t['id']);
      if (str(t['kind']) === 'density') {
        return { id, kind: 'density', provenance: 'app', tokens: strRecord(t['tokens']) ?? {} };
      }
      const tokens = obj(t['tokens']);
      const ref = obj(tokens['ref']);
      return {
        id,
        kind: 'color',
        provenance: 'app',
        mode: t['mode'] === 'dark' ? 'dark' : 'light',
        tokens: {
          ref: {
            seeds: strRecord(ref['seeds']) ?? {},
            ramps: strRecord(ref['ramps']) ?? {},
            series: arr(ref['series'])
              .map((s) => str(s))
              .filter((s) => s !== ''),
          },
          semantic: strRecord(tokens['semantic']) ?? {},
          component: strRecord(tokens['component']) ?? {},
          // Top-level `tokens.series` (ADR-0020; doc 07's own example) wins over the legacy
          // `ref.series`, as the resolver reads it (resolve.ts applyColorTiers). It was dropped here
          // before #310, so an app's top-level palette did nothing.
          ...(Array.isArray(tokens['series'])
            ? {
                series: arr(tokens['series'])
                  .map((s) => str(s))
                  .filter((s) => s !== ''),
              }
            : {}),
        },
      };
    });
}

function bound(value: unknown): number | string | undefined {
  return typeof value === 'number' || typeof value === 'string' ? value : undefined;
}

/**
 * A param rule's source as both evaluators read it (ADR-0055 D1): a trimmed, non-empty string; anything
 * else is absent. Honoured only from 1.34, where publish checks it.
 */
function ruleSource(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() !== '' ? value.trim() : undefined;
}

/** Interpret one command parameter declaration into a {@link FieldDeclaration} for the forms engine. */
function interpretParam(p: Json, rules: boolean): FieldDeclaration {
  const rule = (key: string): Partial<FieldDeclaration> => {
    const source = rules ? ruleSource(p[key]) : undefined;
    return source === undefined ? {} : { [key]: source };
  };
  return {
    ...rule('visibleWhen'),
    ...rule('requiredWhen'),
    ...rule('enabledWhen'),
    id: str(p['id']),
    type: str(p['type']) as ParamType,
    // The element scalar type for a `list` param (#67); absent for a scalar. Preserved verbatim so the
    // field contract compiles the per-element rules (a `list` with no `items` validates as unsupported).
    items: (str(p['items']) || undefined) as ParamType | undefined,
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

/**
 * Interpret a panel: its layout of views. A panel declares either `layout` (a split tree) or, as a
 * shorthand for the common single-view case, a bare `view`. An empty/absent layout yields a single
 * empty view leaf (the shell renders an "unsupported" placeholder), keeping the model total.
 */
/** Register a scope's `actions[]` (or a table view's `rowActions[]`), dropping unrenderable entries. */
/**
 * What an action's drops need to see BEYOND the action itself (ADR-0029 §1/§2).
 *
 * Bundled rather than passed as two more positional parameters, so a call site cannot transpose them —
 * the same reasoning `SchemaGates` already carries. Both are read-only indexes built before any action
 * is interpreted: a dropdown's chosen param and a toggle's unbound-required-param rule are properties
 * of the target COMMAND, and a bound toggle's state is a property of a declared TABLE.
 */
interface ActionDeps {
  commands: Map<string, CommandDefinition>;
  tables: Map<string, TableModel>;
  /** metadataVersion 1.9+: the pin model governs toolbar membership (ADR-0029 §6). */
  schema19: boolean;
}

function registerActions(
  actions: ActionRegistry,
  scope: ActionScope,
  raw: unknown[],
  deps: ActionDeps,
  /** The table of the view declaring these actions, for a view/row scope. */
  subjectTable?: string,
  /**
   * Whether the view id in `scope` was DECLARED rather than defaulted. A defaulted one is a client
   * invention: the server's action index deliberately does not reconstruct it, so an action under an
   * id-less view is not addressable and must not be given a wire id that would resolve to nothing.
   */
  viewIdDeclared = true
): void {
  for (const entry of raw.map(obj)) {
    const action = interpretAction(entry, scope.kind, deps);
    if (action) {
      actions.register(scope, {
        ...action,
        // The SCOPE-QUALIFIED wire id (ADR-0029 §7), spelled by the shared grammar rather than a
        // second copy of it: `@soliscode/protocol` owns the syntax and the vectors pin it against the
        // Java `ActionId`. `id` above stays the bare declared name — the scope lives in the registry
        // key, so nothing else in the client had ever needed the two joined.
        //
        // `undefined` when a part cannot be spelled unambiguously, which is not an error: an action
        // that cannot be NAMED on the wire cannot use a feature that has to name it, and the server
        // index leaves it out for the same reason.
        ...(viewIdDeclared && scopedActionId(scope, action.id) !== undefined
          ? { scopedId: scopedActionId(scope, action.id) }
          : {}),
        ...(subjectTable !== undefined && subjectTable !== '' ? { subjectTable } : {}),
      });
    }
  }
}

/** The §7 wire id for an action at `scope`, or undefined when it cannot be spelled. */
function scopedActionId(scope: ActionScope, name: string): string | undefined {
  switch (scope.kind) {
    case 'global':
      return formatActionId({ kind: 'global' }, name);
    case 'panel':
      return formatActionId({ kind: 'panel', panelId: scope.panelId }, name);
    case 'view':
    case 'row':
      return formatActionId(
        { kind: scope.kind, panelId: scope.panelId, viewId: scope.viewId },
        name
      );
    case 'menu':
      return undefined; // a menu-lowered action has no §7 scope of its own
  }
}

function interpretPanel(
  id: string,
  p: Json,
  actions: ActionRegistry,
  tables: Map<string, TableModel>,
  gates: SchemaGates,
  deps: ActionDeps
): PanelModel {
  registerActions(actions, { kind: 'panel', panelId: id }, arr(p['actions']), deps);
  // One monotonic counter across the whole panel: defaulted view ids are unique and follow
  // document order (depth-first), so per-view workspace state keyed `${panelId}/${viewId}` never
  // collides between leaves of nested splits (doc 07). An explicit `id` is used as-is.
  //
  // CAUTION: the counter advances only on the DEFAULTED branch, so mixing an explicit `view0` with
  // id-less siblings under one `layout` collides — the explicit leaf takes `view0` without consuming
  // 0, and the first id-less leaf takes it too. Every `${panelId}/${viewId}` key then aliases. No
  // bundled document mixes them (the two that declare an id are single-`view` panels), and making the
  // counter count leaves instead would change the derived ids of any document that already mixes
  // them — i.e. move persisted workspace state — so it is a migration, not a patch. Declare ids on
  // ALL of a layout's leaves or none.
  let nextLeaf = 0;
  const leaf = (v: Json): LayoutNode => {
    const viewId = str(v['id']) || `view${String(nextLeaf++)}`;
    // A view's `actions[]` scope to that view; a table view's `config.rowActions[]` scope to its rows.
    // The declaring view's own table rides onto every action it declares: a §7 request has to name it,
    // and the shell would otherwise have to rediscover it from the panel at invoke time.
    const viewTable = str(v['table']) || undefined;
    // A DEFAULTED view id (`view0`, `view1`, …) is this client's own numbering. The server's action
    // index does not reconstruct it — deliberately, because a second implementation of the numbering
    // would agree until a nested split made it disagree — so an action under an id-less view has no
    // wire id there, and inventing one here would send an id that resolves to nothing and come back
    // UNKNOWN_ACTION. The two sides agree about what is addressable, or neither does.
    const viewIdDeclared = str(v['id']) !== '';
    registerActions(
      actions,
      { kind: 'view', panelId: id, viewId },
      arr(v['actions']),
      deps,
      viewTable,
      viewIdDeclared
    );
    registerActions(
      actions,
      { kind: 'row', panelId: id, viewId },
      arr(obj(v['config'])['rowActions']),
      deps,
      viewTable,
      viewIdDeclared
    );
    return { kind: 'view', view: interpretView(viewId, v, tables, gates) };
  };
  // Recursively parse a layout node: a split (has a `children` array) or a leaf view.
  const walk = (node: Json): LayoutNode => {
    if (!Array.isArray(node['children'])) {
      return leaf(obj(node['view']));
    }
    return {
      kind: 'split',
      direction: node['direction'] === 'row' ? 'row' : 'column',
      children: arr(node['children']).map((child) => {
        const c = obj(child);
        return { size: num(c['size']) ?? 1, node: walk(c) };
      }),
    };
  };
  const layout = downgradeSharedClose(
    p['layout'] !== undefined ? walk(obj(p['layout'])) : leaf(obj(p['view']))
  );
  return {
    id,
    title: str(p['title'], id),
    icon: iconRef(p['icon']),
    description: str(p['description']) || undefined,
    layout,
    requiredRoles: roles(p['requiredRoles']),
    intents: arr(p['intents']).filter((i): i is string => typeof i === 'string' && !isBlank(i)),
  };
}

/** A layout's leaf views, in document order. */
function leavesOf(node: LayoutNode): ViewModel[] {
  return node.kind === 'view' ? [node.view] : node.children.flatMap((c) => leavesOf(c.node));
}

/**
 * `onSuccess: close` closes the panel, so on a form sharing its panel it would take the other views with
 * it: publish refuses that, and a document it did not check reads it as `keep` (ADR-0055 D6/D10).
 */
function downgradeSharedClose(layout: LayoutNode): LayoutNode {
  if (leavesOf(layout).length === 1) {
    return layout;
  }
  const fix = (node: LayoutNode): LayoutNode => {
    if (node.kind === 'view') {
      return node.view.form?.onSuccess === 'close'
        ? { kind: 'view', view: { ...node.view, form: { ...node.view.form, onSuccess: 'keep' } } }
        : node;
    }
    return { ...node, children: node.children.map((c) => ({ ...c, node: fix(c.node) })) };
  };
  return fix(layout);
}

/**
 * Parse a view's `params` block (ADR-0033) — `record` views only, 1.11+.
 *
 * Lenient like every other parse here: an entry whose `scopes` is missing or blank is dropped, and a
 * block that ends up empty yields undefined rather than an empty map, so "declares none" and
 * "declared some and all were junk" are the same downstream state. The VIEW-TYPE restriction is
 * enforced by the caller, not here, because dropping the params of a `table` view silently is
 * exactly right — the server rejected that document, and a client holding one predates the gate.
 *
 * The key-coverage rule (every key column of the bound table scoped by exactly one param) is a
 * PUBLISH rule and is not re-implemented here: the client cannot fail a document, and a partial
 * re-check would be a second implementation of a rule that must not drift. What the client does with
 * an under-scoped record view is render its empty state, which is what an unmatched scope means
 * anyway.
 */
function interpretViewParams(
  value: unknown,
  gates: SchemaGates
): Record<string, ViewParam> | undefined {
  if (!gates.v111 || value === undefined) {
    return undefined;
  }
  const out: Record<string, ViewParam> = {};
  for (const [name, raw] of Object.entries(obj(value))) {
    const scopes = str(obj(raw)['scopes']);
    if (name !== '' && scopes !== '') {
      const control = gates.v112 ? interpretParamControl(obj(raw)['control']) : undefined;
      out[name] = control === undefined ? { scopes } : { scopes, control };
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

/**
 * Parse a param's `control` (1.12). Dropped — leaving the param link-driven — when anything it needs
 * is missing, because a control with no choice source is a widget that can only mislead: it would
 * render, open, and offer nothing, which reads as "there is nothing to pick" rather than as the
 * malformed declaration it is.
 *
 * `limit` is clamped rather than dropped. The bound is what stops a UI control opening an unbounded
 * subscription, and honouring a smaller one than asked for is strictly safer than honouring none;
 * publish rejects the out-of-range value, so this is what a document predating that gate gets.
 */
function interpretParamControl(raw: unknown): ParamControl | undefined {
  const node = obj(raw);
  if (str(node['kind']) !== 'dropdown') {
    return undefined;
  }
  const from = obj(node['from']);
  const order = obj(from['orderBy']);
  const table = str(from['table']);
  const value = str(from['value']);
  const optionLabel = str(from['label']);
  const orderColumn = str(order['column']);
  const direction = str(order['direction']);
  const limit = Math.trunc(num(from['limit']) ?? 0);
  // `direction` is DROPPED when absent or unrecognised, not defaulted to `asc`. Defaulting it would
  // make the client honour a document the server rejects — and honour it by guessing an order, which
  // is the one property of a bounded list that decides WHICH rows the user is offered. The schema
  // requires the pair; a document carrying half of it is malformed on both sides.
  if (
    table === '' ||
    value === '' ||
    optionLabel === '' ||
    orderColumn === '' ||
    (direction !== 'asc' && direction !== 'desc') ||
    limit <= 0
  ) {
    return undefined;
  }
  return {
    kind: 'dropdown',
    label: str(node['label']) || value,
    from: {
      table,
      value,
      label: optionLabel,
      orderBy: { column: orderColumn, direction },
      limit: Math.min(limit, MAX_PARAM_CHOICES),
    },
  };
}

/** The hard cap on a control's choice list (ADR-0033 §2), mirrored by the publish rule. */
const MAX_PARAM_CHOICES = 1000;

/** The consume reactions; the server validates the authoritative set at publish time. */
const LINK_REACTIONS = new Set(['filter', 'resubscribe', 'highlight', 'parameter']);

/**
 * Parse a view's `linking` block (ADR-0016) into emit/consume rules; undefined when absent or empty.
 * Lenient (the server validated at publish time): drops a rule missing a `type`/`fields`, a consume
 * with an unknown `reaction`, and a rule whose `type` is in the reserved `chrome.` namespace (see
 * {@link isReservedContextType}).
 *
 * It drops the RULE, never the block. A whole-block drop reads as tidier and is not: `linking`
 * becoming undefined also un-keep-mounts the panel and removes it from the link candidate list, so
 * one reserved rule would silently kill a legitimate `fdc3.instrument` link sitting beside it.
 */
function interpretLinking(value: unknown, keepable = false): LinkBinding | undefined {
  if (value === undefined) {
    return undefined;
  }
  const block = obj(value);
  const emits: EmitRule[] = arr(block['emits'])
    .map(obj)
    .filter(
      (e) =>
        str(e['type']) !== '' &&
        !isReservedContextType(str(e['type'])) &&
        strRecord(e['fields']) !== undefined
    )
    .map((e) => ({
      trigger: str(e['trigger'], 'selection'),
      type: str(e['type']),
      fields: strRecord(e['fields']) ?? {},
    }));
  const consumes: ConsumeRule[] = arr(block['consumes'])
    .map(obj)
    .filter(
      (c) =>
        str(c['type']) !== '' &&
        !isReservedContextType(str(c['type'])) &&
        LINK_REACTIONS.has(str(c['reaction'])) &&
        strRecord(c['fields']) !== undefined
    )
    .map((c) => ({
      type: str(c['type']),
      reaction: str(c['reaction']) as ConsumeRule['reaction'],
      fields: strRecord(c['fields']) ?? {},
      // ADR-0050 D1: honoured only where publish accepts it; anything else reads as `clear`. The count
      // and path limits are publish-only — the writer's bounds decide what persists (D3).
      ...(keepable && c['reaction'] === 'resubscribe' && c['onUnlink'] === 'keep'
        ? { onUnlink: 'keep' as const }
        : {}),
    }));
  return emits.length > 0 || consumes.length > 0 ? { emits, consumes } : undefined;
}

/**
 * The `record` view type (ADR-0033, 1.11): one row of a table rendered as label/value pairs.
 *
 * Exported because three places outside the interpreter dispatch on it — the mount, the keep-alive
 * predicate, and the model diff — and a fourth spelling of a string literal is how one view type
 * becomes two.
 */
export const RECORD_VIEW_TYPE = 'record';

/** The framework's reserved context-type prefix (ADR-0032) — named so nothing repeats the literal. */
const RESERVED_CONTEXT_PREFIX = 'chrome.';

/**
 * Whether a view emits framework PANEL EVENTS (ADR-0032).
 *
 * One home for the rule, because slice 3's capability intersection has to answer "does this panel
 * emit `chrome.panel.*`?" and the only truthful answer is *iff it has at least one view that does*.
 * Answering "every panel" there would make a chart-only or form-only panel an offered-but-silent
 * source — the exact defect the intersection exists to remove, and one that looks correct in every
 * unit test.
 *
 * Table views only for now: a chart's selection carries no row key and a form has none at all.
 */
export function viewEmitsPanelEvents(view: ViewModel): boolean {
  return view.type === 'table' && view.table !== undefined;
}

/**
 * The context-type namespace the FRAMEWORK owns (ADR-0032), mirroring `chrome.` for action ids.
 *
 * The server REJECTS a `chrome.`-prefixed entry in `contextTypes[]` at publish, which is sufficient
 * there: a type an app cannot declare is a type it cannot bind, because the validator already
 * refuses any `emits`/`consumes` type that is neither `fdc3.*` nor declared. The client has no
 * publish step and today accepts any non-empty type, so its half is a DROP rather than a rejection —
 * a narrower contract on this side, which is why the shared fixture pins a different expectation per
 * language rather than one rule twice.
 *
 * Module-private until a later slice needs the predicate outside interpretation; exporting it now
 * would be an export with no importer, which `pnpm knip` correctly refuses.
 *
 * Why it matters that the client drops rather than trusts the server: a `consumes` rule bound to a
 * framework type would FIRE. Consume matching is by `type` alone, and a `highlight` reaction
 * resolves the incoming value against the CONSUMING table's column — so a row key minted for one
 * table would be looked up as a field value in another. The server gate is the guarantee; this is
 * the one that holds when a document predates the gate.
 */
function isReservedContextType(type: string): boolean {
  return type.startsWith(RESERVED_CONTEXT_PREFIX);
}

function interpretView(
  id: string,
  v: Json,
  tables: Map<string, TableModel>,
  gates: SchemaGates
): ViewModel {
  const config = obj(v['config']);
  const table = str(v['table']) || undefined;
  // Columns are a presentation overlay from the view config. An empty list means "render every
  // column from the runtime SUBSCRIBED schema" — which is also the only correct default for virtual
  // tables (their schema is derived from the pipeline, not a static `columns` list, doc 07).
  const bound = tables.get(str(v['table']));
  const columns: ViewColumn[] = arr(config['columns'])
    .map(obj)
    .filter((c) => str(c['ref']) !== '')
    .map((c) => ({
      ref: str(c['ref']),
      format: readColumnFormat(
        c['format'],
        gates.v113,
        grammarResolver(bound, str(c['ref'])),
        declaredTypeOf(bound, str(c['ref']))
      ),
      flashOnChange: c['flashOnChange'] === true,
      pinned: str(c['pinned']) || undefined,
    }));

  const defaultSort: SortSpec[] = arr(config['defaultSort'])
    .map(obj)
    .filter((s) => str(s['column']) !== '')
    .map((s) => ({ column: str(s['column']), dir: s['dir'] === 'desc' ? 'desc' : 'asc' }));

  const type = str(v['type']);
  // `record` views always; `table` views from 1.15 (ADR-0035 §7). Every other type, and a `table`
  // view in an older document, is one publish rejects — interpreting its params here would give it
  // a behaviour on the client that publish denies, which is how the two ends of one rule start to
  // disagree.
  const form =
    type === 'form' && gates.minor >= 34 ? interpretFormConfig(v, config, bound?.key) : undefined;
  const params =
    type === RECORD_VIEW_TYPE ||
    (type === 'table' && gates.v115) ||
    (form?.load !== undefined && form.invalidRowBinding === undefined)
      ? interpretViewParams(v['params'], gates)
      : undefined;
  const chartConfig =
    type === 'chart' ? interpretChartConfig(config, table ?? '', tables, gates) : undefined;
  // Trimmed: a declared title is rendered in a nowrap band, where leading space is just a dent.
  const declaredTitle = str(v['title']).trim();
  return {
    id,
    title: declaredTitle === '' ? undefined : declaredTitle,
    type,
    table,
    // The bound table's key columns, for the panel-event emitter (ADR-0032). Resolved HERE because
    // it is the only place with both the view and the tables — a mount has neither. Gated on the
    // view TYPE like its `tableConfig`/`chartConfig` siblings: only a table view emits panel events,
    // so a chart carrying its table's key in `viewContentJson` would be noise the model-diff has to
    // compare on every metadata update.
    ...(type === 'table' && table !== undefined && tables.get(table) !== undefined
      ? { keyColumns: tables.get(table)?.key }
      : {}),
    // Only when the table HAS params: an empty array on every view would be noise the model-diff
    // compares on every metadata update, which is the same reason `keyColumns` is conditional.
    ...(table !== undefined && (tables.get(table)?.params.length ?? 0) > 0
      ? { sourceParams: tables.get(table)?.params }
      : {}),
    // Only a FORM has a command (#290): any other type's `config.command` is its own config, and a
    // pack view type may declare an option named `command`. The same rule as publish's ViewCommand.
    command: type === 'form' ? str(config['command']) || str(v['command']) || undefined : undefined,
    ...(form === undefined ? {} : { form }),
    // A row-editing form carries its table's key, so it can tell which loaded params are the row's
    // identity (read-only and loaded from the scope, ADR-0055 D7).
    ...(form?.load !== undefined && table !== undefined && tables.get(table) !== undefined
      ? { keyColumns: tables.get(table)?.key }
      : {}),
    columns,
    defaultSort,
    params,
    // A `record` view builds one TOO. It resolves the same column model a table view does
    // (ADR-0033 §4: "a column labelled, ordered or hidden one way in a list is the same in a
    // detail") — which it could not, while this line handed it `undefined` and it fell back to raw
    // schema order. That also made every declared `format` on a record view invisible.
    tableConfig: unscopedTree(
      id,
      type === 'table' || type === RECORD_VIEW_TYPE
        ? interpretTableConfig(config, gates, tables.get(str(v['table'])))
        : undefined,
      gates.v127 && type === 'table' && (params !== undefined || (bound?.params.length ?? 0) > 0)
    ),
    chartConfig: chartConfig,
    chartHistory:
      chartConfig === undefined
        ? undefined
        : chartHistoryBinding(chartConfig, tables.get(table ?? '')),
    linking: interpretLinking(
      v['linking'],
      gates.v125 && (type === 'chart' || isPackViewType(type))
    ),
    ...(gates.v122 ? interpretPackKeys(v, type, gates) : {}),
    ...(gates.v123 && isPackViewType(type) ? interpretPackCommands(v, id) : {}),
  };
}

/**
 * A form view's 1.34 config, read leniently (ADR-0055 D10): a malformed `layout` is the default layout, an
 * unknown `onSuccess` is `keep`, and a partial or malformed row binding is a problem the view renders.
 * `close` on a panel shared with other views is downgraded by {@link interpretPanel}, which sees the panel.
 */
function interpretFormConfig(
  v: Json,
  config: Json,
  /** The bound table's key columns, when the table is known: `load` must map every one (D7). */
  key: readonly string[] | undefined
): FormViewConfig {
  const onSuccess = config['onSuccess'];
  const out: {
    layout?: FormLayout;
    onSuccess: FormViewConfig['onSuccess'];
    load?: Record<string, string>;
    invalidRowBinding?: string;
  } = {
    onSuccess: onSuccess === 'reset' || onSuccess === 'close' ? onSuccess : 'keep',
  };
  const layout = interpretFormLayout(config['layout']);
  if (layout !== undefined) {
    out.layout = layout;
  }
  const declared = [v['table'], v['params'], config['load']].filter(
    (x) => x !== undefined && x !== null
  );
  if (declared.length === 0) {
    return out;
  }
  const rawLoad = config['load'];
  const load =
    typeof rawLoad === 'object' && rawLoad !== null && !Array.isArray(rawLoad) ? obj(rawLoad) : {};
  const entries = Object.entries(load).filter(
    (e): e is [string, string] => typeof e[1] === 'string' && e[1] !== ''
  );
  if (
    declared.length < 3 ||
    str(v['table']) === '' ||
    Object.keys(obj(v['params'])).length === 0 ||
    entries.length === 0 ||
    entries.length !== Object.keys(load).length
  ) {
    out.invalidRowBinding =
      "This form's row binding is invalid: it needs 'table', 'params' and 'config.load' together.";
    console.warn(`[metadata] form view: ${out.invalidRowBinding}`);
    return out;
  }
  const loaded = new Set(entries.map(([, column]) => column));
  const unmapped = (key ?? []).filter((column) => !loaded.has(column));
  if (unmapped.length > 0) {
    // Without its whole identity the form could submit a command naming no row, or another one (D7).
    out.invalidRowBinding = `This form's row binding is invalid: 'load' does not map the key column(s) ${unmapped.join(', ')}.`;
    console.warn(`[metadata] form view: ${out.invalidRowBinding}`);
    return out;
  }
  out.load = Object.fromEntries(entries);
  return out;
}

/** A form's `layout.sections`, or undefined when absent or malformed (the default layout, ADR-0055 D10). */
function interpretFormLayout(raw: unknown): FormLayout | undefined {
  if (raw === undefined || raw === null) {
    return undefined;
  }
  const sections = obj(raw)['sections'];
  if (!Array.isArray(sections) || sections.length === 0) {
    console.warn('[metadata] form view: a malformed layout; using the default');
    return undefined;
  }
  const out: { title?: string; columns?: number; fields: string[] }[] = [];
  for (const section of sections.map(obj)) {
    const fields = arr(section['fields']).filter((f): f is string => typeof f === 'string');
    const columns = section['columns'];
    out.push({
      ...(typeof section['title'] === 'string' ? { title: section['title'] } : {}),
      ...(typeof columns === 'number' && Number.isInteger(columns) && columns >= 1 && columns <= 4
        ? { columns }
        : {}),
      fields,
    });
  }
  return { sections: out };
}

/**
 * A scoped table view's config with its hierarchy dropped (#324, 1.27).
 *
 * A tree takes no scope — its membership is its parent/child closure — so SUBSCRIBE refuses a
 * hierarchy over view params or over a table that declares params, and publish refuses the pair from
 * 1.27. A client holding such a document drops the HIERARCHY, never the params: a flat scoped listing
 * is narrower than the document asked for, while dropping the params would serve every scope at once.
 * Below 1.27 both are kept and the panel shows the SUBSCRIBE refusal, which is what publish allowed.
 * Table views only: a record view also builds a table config, but never subscribes as a tree.
 */
function unscopedTree(
  viewId: string,
  config: TableViewConfig | undefined,
  scoped: boolean
): TableViewConfig | undefined {
  if (!scoped || config?.hierarchy === undefined) {
    return config;
  }
  // Said rather than silent: the view renders as an ordinary scoped table (flat, with its user
  // filter, search and link filters back), which is not what the document drew.
  console.warn(
    `[metadata] view "${viewId}": a hierarchy view cannot be scoped by params (1.27, #324); ` +
      'showing it as a flat table'
  );
  return { ...config, hierarchy: undefined };
}

/**
 * 1.23 (ADR-0048 D2): a pack view's `commands`. Lenient per ADR-0015: publish refuses a malformed
 * mapping; should one reach the client anyway it is DROPPED, with a warning, so its intent is unavailable
 * and the panel still mounts. Whether a key is a declared intent is the pack view's to decide, since only
 * it has the declaration.
 */
function interpretPackCommands(v: Json, viewId: string): Pick<ViewModel, 'commands'> {
  const raw = v['commands'];
  if (raw === undefined) {
    return {};
  }
  const out: Record<string, PackCommandMapping> = Object.create(null) as Record<
    string,
    PackCommandMapping
  >;
  const drop = (intent: string, why: string): void => {
    console.warn(`[sc] view '${viewId}': command mapping '${intent}' dropped: ${why}`);
  };
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    drop('*', "'commands' must be an object");
    return {};
  }
  for (const [intent, entry] of Object.entries(raw as Json)) {
    if (typeof entry !== 'object' || entry === null || Array.isArray(entry)) {
      drop(intent, 'not an object');
      continue;
    }
    const e = entry as Json;
    // Exactly `command` and `bind` (round 5): a key a later minor adds may RESTRICT a send (a
    // confirmation, say), so an entry this client does not fully understand is dropped, never half-run.
    const unknown = Object.keys(e).find((k) => k !== 'command' && k !== 'bind');
    if (unknown !== undefined) {
      drop(intent, `unknown key '${unknown}'`);
      continue;
    }
    const command = e['command'];
    const bindNode = e['bind'];
    if (typeof command !== 'string' || command === '') {
      drop(intent, "'command' must be a non-empty string");
      continue;
    }
    if (typeof bindNode !== 'object' || bindNode === null || Array.isArray(bindNode)) {
      drop(intent, "'bind' must be an object");
      continue;
    }
    const bind: Record<string, CompiledExpr> = {};
    let ok = true;
    for (const [param, source] of Object.entries(bindNode as Json)) {
      if (typeof source !== 'string') {
        ok = false;
        break;
      }
      try {
        bind[param] = compile(source);
      } catch {
        ok = false;
        break;
      }
    }
    if (!ok) {
      drop(intent, 'a bind value is not an expression string');
      continue;
    }
    out[intent] = { command, bind };
  }
  return { commands: out };
}

/**
 * The 1.22 view keys (ADR-0045 D5/D7). Lenient per ADR-0015: a malformed entry is dropped, never thrown —
 * publish refuses it, and the pack mount reports what is left unbound in the panel (D8). `bind` and the
 * raw `options` belong to DECLARED types only: a pack type, or a declared core type from its `since`
 * (ADR-0052 D4), which is then marked `coreDeclared`. Any other core type binds through its config.
 * `settingDefaults` belong to any type.
 */
function interpretPackKeys(
  v: Json,
  type: string,
  gates: SchemaGates
): Pick<ViewModel, 'bind' | 'options' | 'settingDefaults' | 'coreDeclared'> {
  const since = coreViewTypeSince(type);
  const coreDeclared = since !== undefined && gates.minor >= since;
  const isPack = isPackViewType(type) || coreDeclared;
  // A plain object only: `obj()` passes an array through, which would read `["t"]` as slot "0".
  const plain = (x: unknown): Json => (Array.isArray(x) ? {} : obj(x));
  const bind = Object.fromEntries(
    Object.entries(plain(v['bind'])).filter((e): e is [string, string] => typeof e[1] === 'string')
  );
  const defaults = plain(v['settingDefaults']);
  return {
    ...(isPack ? { bind, options: { ...plain(v['config']) } } : {}),
    ...(coreDeclared ? { coreDeclared: true as const } : {}),
    ...(Object.keys(defaults).length > 0 ? { settingDefaults: { ...defaults } } : {}),
  };
}

/** A pack-qualified view type, `<packId>.<name>` (ADR-0045 D2); core types are unqualified. */
export function isPackViewType(type: string): boolean {
  return /^[a-z][a-z0-9-]*\.[a-z][a-z0-9-]*$/.test(type);
}

/**
 * Every panel's declared setting defaults (ADR-0045 D7): panel id → setting id → value, from its views'
 * `settingDefaults`. Publish refuses two views in one panel disagreeing; should a document reach the
 * client anyway, the first view in document order wins, so the panel still has ONE value to show.
 */
export function panelSettingDefaults(
  panels: ReadonlyMap<string, PanelModel>
): ReadonlyMap<string, ReadonlyMap<string, unknown>> {
  const out = new Map<string, ReadonlyMap<string, unknown>>();
  for (const [panelId, panel] of panels) {
    const defaults = new Map<string, unknown>();
    for (const view of panelViews(panel)) {
      for (const [id, value] of Object.entries(view.settingDefaults ?? {})) {
        if (!defaults.has(id)) {
          defaults.set(id, value);
        }
      }
    }
    if (defaults.size > 0) {
      out.set(panelId, defaults);
    }
  }
  return out;
}

/**
 * Resolve a chart's history backfill (#136) from its bound table's {@link HistorySource}, or
 * undefined when the backfill would not provably be the SAME series the chart is drawing. Every
 * condition is load-bearing:
 * - the chart fans out by `seriesKey`, and that column is the aggregate's SINGLE group-by. A
 *   multi-column group-by has no one column carrying the series identity, and the non-fan-out paths
 *   (a single static series, gauge, pie) are not seeded by this slice at all.
 * - the chart's x is a `last` output. Otherwise the history rows carry no x to plot them at.
 * - EVERY series' y is a `last` output. A chart whose second series reads a column the aggregate
 *   does not carry would otherwise backfill one series and not the other — a chart that lies more
 *   convincingly than an empty one.
 */
function chartHistoryBinding(
  config: ChartViewConfig,
  table: TableModel | undefined
): ChartHistoryBinding | undefined {
  const source = table?.historySource;
  const seriesKey = config.seriesKey;
  if (source === undefined || seriesKey === undefined) {
    return undefined;
  }
  if (source.groupBy.length !== 1 || source.groupBy[0] !== seriesKey) {
    return undefined;
  }
  const xColumn = source.columnOf[config.xAxis.column];
  if (xColumn === undefined) {
    return undefined;
  }
  const columnFor: Record<string, string> = {};
  for (const series of config.series) {
    const column = series.column;
    if (column === undefined) {
      return undefined;
    }
    const historyColumn = source.columnOf[column];
    if (historyColumn === undefined) {
      return undefined;
    }
    columnFor[column] = historyColumn;
  }
  if (Object.keys(columnFor).length === 0) {
    return undefined;
  }
  return {
    table: source.table,
    orderColumn: source.orderBy,
    xColumn,
    seriesKeyColumn: seriesKey,
    columnFor,
  };
}

/**
 * The chart types this bundle knows, pinned cross-language by `metadata/vectors/charts` (#122).
 * An UNKNOWN declared type is carried on `unsupportedChartType` so the view renders an explicit
 * placeholder naming it (#123) — the old silent default-to-line is retired for declared types;
 * an EMPTY declaration still defaults to `line` (the bare-config case). `candlestick` is no longer one:
 * it moved to the finance pack (`finance.candlestick`, ADR-0045 D9), so it takes the placeholder too.
 */
const CHART_TYPES = new Set([
  'line',
  'area',
  'bar',
  'gauge',
  'pie',
  'scatter',
  'histogram',
  'heatmap',
]);

/** The chart types that take `series[].stack` (features/charts/line-bar-area.md T26). */
const STACKABLE_TYPES = new Set(['line', 'area', 'bar']);

/** The chart types whose series may sit on the right axis (T27). */
const TWO_AXIS_TYPES = new Set(['line', 'area', 'bar', 'scatter']);

/** A row window's bounds (features/charts.md T30). */
const ROW_WINDOW_MAX = 1000;

/** Clamp a declared integer leniently into `[lo, hi]` (the pie `limit` precedent): truncate, then clamp. */
function clampInt(value: unknown, fallback: number, lo: number, hi: number): number {
  return Math.min(hi, Math.max(lo, Math.trunc(num(value) ?? fallback)));
}

/**
 * The histogram binding (features/charts/histogram.md T29), honored only from 1.30. Lenient where the
 * server is strict: `bins` and `limit` clamp, and a fixed range is used only when it is a usable one
 * (both finite, `min < max`, a finite width); otherwise the data extent. Pinned in the charts vectors.
 */
function histogramBindingOf(raw: unknown): ChartViewConfig['histogram'] {
  const h = obj(raw);
  const column = h['column'];
  if (typeof column !== 'string' || column === '') {
    return undefined;
  }
  const min = num(h['min']);
  const max = num(h['max']);
  const range =
    min !== undefined && max !== undefined && min < max && Number.isFinite(max - min)
      ? { min, max }
      : {};
  return {
    column,
    bins: clampInt(h['bins'], 20, 1, 100),
    ...range,
    limit: clampInt(h['limit'], ROW_WINDOW_MAX, 1, ROW_WINDOW_MAX),
  };
}

/**
 * The heatmap binding (features/charts/heatmap.md T31), honored only from 1.31. Lenient where the server
 * is strict, as the histogram is: `limit` clamps, and a fixed scale is used only when it is a usable one.
 * Which categories are timestamps is not decided here: `chart-view` reads it from the SUBSCRIBED schema.
 */
function heatmapBindingOf(raw: unknown): ChartViewConfig['heatmap'] {
  const h = obj(raw);
  const [x, y, value] = [h['x'], h['y'], h['value']];
  if (
    typeof x !== 'string' ||
    x === '' ||
    typeof y !== 'string' ||
    y === '' ||
    typeof value !== 'string' ||
    value === ''
  ) {
    return undefined;
  }
  const min = num(h['min']);
  const max = num(h['max']);
  const range =
    min !== undefined && max !== undefined && min < max && Number.isFinite(max - min)
      ? { min, max }
      : {};
  return { x, y, value, ...range, limit: clampInt(h['limit'], ROW_WINDOW_MAX, 1, ROW_WINDOW_MAX) };
}

/** The axis names (T27), honored only from 1.30; a non-string name is dropped. */
function yAxesOf(raw: unknown): ChartViewConfig['yAxes'] {
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return undefined;
  }
  const node = raw as Json;
  const side = (key: 'left' | 'right'): { name?: string } | undefined => {
    const block = node[key];
    if (typeof block !== 'object' || block === null || Array.isArray(block)) {
      return undefined;
    }
    const name = (block as Json)['name'];
    return typeof name === 'string' ? { name } : {};
  };
  const left = side('left');
  const right = side('right');
  return { ...(left !== undefined ? { left } : {}), ...(right !== undefined ? { right } : {}) };
}

/** Parse a chart view's `config` block into the normalized {@link ChartViewConfig} (doc 07). */
function interpretChartConfig(
  config: Json,
  tableRef: string,
  tables: Map<string, TableModel>,
  gates: SchemaGates
): ChartViewConfig {
  const ct = str(config['chartType']);
  const known = ct === '' || CHART_TYPES.has(ct);
  const chartType = (CHART_TYPES.has(ct) ? ct : 'line') as ChartType;
  // The T16 single-value binding (#123): keyColumn derives from the table's single declared key
  // (the validator guarantees exactly one at publish; the client leniently takes key[0] — a
  // pinned divergence in the charts vectors).
  let gauge: ChartViewConfig['gauge'];
  // Honored only from 1.3 (the schema12 pins precedent): in an older KNOWN minor the binding is
  // unvalidated data — the type still parses (the dial renders awaiting-value; the server rejects
  // such documents at publish anyway, pinned in the charts vectors).
  if (chartType === 'gauge' && gates.v13) {
    const g = obj(config['gauge']);
    const keyValue = str(g['keyValue']);
    const column = str(g['column']);
    const keyColumn = tables.get(tableRef)?.key[0] ?? '';
    if (keyValue !== '' && column !== '' && keyColumn !== '') {
      gauge = {
        keyColumn,
        keyValue,
        column,
        min: num(g['min']) ?? 0,
        max: num(g['max']) ?? 100,
        unit: str(g['unit']) || undefined,
      };
    }
  }

  const isScatter = chartType === 'scatter';
  const isHistogram = chartType === 'histogram';
  const isHeatmap = chartType === 'heatmap';
  // A whole-option type that binds its own block instead of `xAxis`/`series` (T29, T31).
  const ownBinding = isHistogram || isHeatmap;
  // Refused config is closed off HERE, once (components/frontend/charts.md §Client guards): a scatter
  // or histogram never carries seriesKey/seriesCap/maxPoints/range into the model, because at least
  // five consumers read those keys directly (the fan-out controller, the seriesCap window,
  // buildChartOption's isSeriesKeyed, chartHistoryBinding, and the link overlay's repoint skip).
  const rowWindow = isScatter || ownBinding;
  const stackable = gates.v130 && STACKABLE_TYPES.has(chartType);
  const twoAxis = gates.v130 && TWO_AXIS_TYPES.has(chartType);
  const series: ChartSeries[] = ownBinding
    ? []
    : arr(config['series'])
        .map(obj)
        .filter((s) => str(s['id']) !== '')
        .map((s) => {
          const stack = stackable ? str(s['stack']) : '';
          return {
            id: str(s['id']),
            name: str(s['name']) || undefined,
            column: str(s['column']) || undefined,
            format: str(s['format']) || undefined,
            color: str(s['color']) || undefined,
            ...(stack !== '' ? { stack } : {}),
            // Anything but an explicit 'right' draws on the left (pinned divergence, T27).
            yAxis: twoAxis && s['yAxis'] === 'right' ? ('right' as const) : ('left' as const),
          };
        });

  const ax = obj(config['xAxis']);
  // The declared kind. RENDERING stays lenient — an unknown kind draws as `time`, because the client
  // tolerates a newer minor declaring a kind this bundle has not learned (ADR-0015 N±1 skew; the
  // server rejects it at publish, and the charts vectors pin that divergence).
  //
  // The RANGE does not (T21/#137). A range is interpreted in the axis kind's own units, so applying
  // one against a guessed kind is how a typo turns into a chart that is confidently wrong: `type:
  // "tim"` + `range: "5m"` would clip numeric data to a 300-second window. An UNRECOGNIZED kind
  // therefore takes no range at all — the chart draws everything, which is the honest fallback.
  // Recognized-ness is decided on the RAW node, not on `str()`'s coercion: `str(123)` and
  // `str({...})` are both `''`, which would make a nonsense declaration look like an absent one and
  // hand it a range against a guessed kind. Absent/null IS recognized (the server treats it as the
  // `time` default too).
  const rawType = ax['type'];
  const declaredType = str(rawType);
  const recognized =
    rawType === undefined ||
    rawType === null ||
    declaredType === 'category' ||
    declaredType === 'value' ||
    declaredType === 'time';
  const xType: ChartXAxis['type'] =
    declaredType === 'category' || declaredType === 'value' ? declaredType : 'time';
  const xAxis: ChartXAxis = {
    column: ownBinding ? '' : str(ax['column']),
    type: xType,
    format: str(ax['format']) || undefined,
    ...(gates.v17 && recognized && !rowWindow ? rangeSpanOf(ax['range'], xType) : {}),
    ...(gates.v18 && recognized && !rowWindow ? rangeSpansOf(ax['ranges'], xType) : {}),
  };

  // The T28 scatter options: from 1.30 the block is honored (label, a clamped limit); below it the
  // type still renders with the defaults (the pie's v14 precedent).
  let scatter: ChartViewConfig['scatter'];
  if (isScatter) {
    const block = gates.v130 ? obj(config['scatter']) : {};
    const label = block['label'];
    scatter = {
      ...(typeof label === 'string' && label !== '' ? { label } : {}),
      limit: clampInt(block['limit'], ROW_WINDOW_MAX, 1, ROW_WINDOW_MAX),
    };
  }
  const histogram = isHistogram && gates.v130 ? histogramBindingOf(config['histogram']) : undefined;
  const heatmap = isHeatmap && gates.v131 ? heatmapBindingOf(config['heatmap']) : undefined;
  const yAxes = twoAxis ? yAxesOf(config['yAxes']) : undefined;

  // The T18 pie binding (#124), honored only from 1.4 (the pins precedent). The client is
  // lenient where the server is strict: a non-integer/out-of-range limit clamps into 1..50
  // (pinned divergence in the charts vectors); default 10.
  let pie: ChartViewConfig['pie'];
  if (chartType === 'pie' && gates.v14) {
    const pieNode = obj(config['pie']);
    const category = str(pieNode['category']);
    const value = str(pieNode['value']);
    if (category !== '' && value !== '') {
      const rawLimit = num(pieNode['limit']) ?? 10;
      pie = {
        category,
        value,
        limit: Math.min(50, Math.max(1, Math.trunc(rawLimit))),
      };
    }
  }
  return {
    chartType,
    series,
    xAxis,
    seriesKey: rowWindow ? undefined : str(config['seriesKey']) || undefined,
    seriesCap: rowWindow ? undefined : num(config['seriesCap']),
    // Anything but an explicit 'top' is the default bottom band (T13, #117).
    legendPosition: config['legendPosition'] === 'top' ? 'top' : 'bottom',
    // Where a self-labelling type draws the region name (T19, #132) — honored only from 1.5, and
    // anything else (unknown value, older minor) is the default bottom, never an error.
    titlePosition: gates.v15 && config['titlePosition'] === 'top' ? 'top' : 'bottom',
    gauge,
    pie,
    ...(scatter !== undefined ? { scatter } : {}),
    ...(histogram !== undefined ? { histogram } : {}),
    ...(heatmap !== undefined ? { heatmap } : {}),
    ...(yAxes !== undefined ? { yAxes } : {}),
    unsupportedChartType: known ? undefined : ct,
    historyDepth: rowWindow ? 1000 : (num(config['historyDepth']) ?? 1000),
    maxPoints: rowWindow ? undefined : num(config['maxPoints']),
    updateCadenceMs: num(config['updateCadenceMs']),
  };
}

/** Parse a table panel's `config` block into the normalized {@link TableViewConfig} (grid v2). */
/**
 * A source table's declared `params` (ADR-0035 §1).
 *
 * A param with no `id` is dropped rather than defaulted: publish rejects it, so a document carrying
 * one is already broken, and inventing a name here would scope a subscription by something nobody
 * declared.
 */
function interpretTableParams(raw: unknown): TableParamModel[] {
  const out: TableParamModel[] = [];
  for (const entry of arr(raw)) {
    const param = obj(entry);
    const id = str(param['id']);
    if (id === '') {
      continue;
    }
    out.push({ id, column: str(param['column']) || id, required: param['required'] === true });
  }
  return out;
}

function interpretTableConfig(
  config: Json,
  gates: SchemaGates,
  boundTable: TableModel | undefined
): TableViewConfig {
  const columns: TableColumnConfig[] = arr(config['columns'])
    .map(obj)
    .filter((c) => str(c['ref']) !== '')
    .map((c) => ({
      ref: str(c['ref']),
      title: str(c['title']) || undefined,
      // `readColumnFormat`, not `str`: a `format` may be the object form, and `str` returns '' for a
      // non-string, so `{ pattern, currency }` became `undefined` right here — the one place a table
      // view's format reaches the grid. The bare-string case survived, which is exactly why nothing
      // noticed: the documented escape hatch, and the only way to render a currency, was dead.
      format: readColumnFormat(
        c['format'],
        gates.v113,
        grammarResolver(boundTable, str(c['ref'])),
        declaredTypeOf(boundTable, str(c['ref']))
      ),
      width: num(c['width']),
      align: alignOf(c['align']),
      flashOnChange: c['flashOnChange'] === true,
      pinned: pinnedOf(c['pinned']),
      searchable: c['searchable'] === true,
      hidden: gates.v120 && c['hidden'] === true,
    }));

  const columnGroups: ColumnGroup[] = arr(config['columnGroups'])
    .map(obj)
    .filter((g) => str(g['title']) !== '')
    .map((g) => ({
      title: str(g['title']),
      children: arr(g['children'])
        .map((c) => str(c))
        .filter((c) => c !== ''),
    }));

  const editable: EditBinding[] = arr(config['editable'])
    .map(obj)
    .filter(
      (e) => str(e['column']) !== '' && str(e['command']) !== '' && str(e['valueParam']) !== ''
    )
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
    // ADR-0029 §2 amendment: the row actions themselves register into the ActionRegistry; what the
    // config carries is a signature, so `readopt` can see a change it cannot adopt in place.
    ...(config['rowActions'] === undefined
      ? {}
      : { rowActionsSignature: JSON.stringify(config['rowActions']) }),
    userFilter: config['userFilter'] === true,
    search: config['search'] === true,
    updateCadenceMs: num(config['updateCadenceMs']),
    defaultSort,
  };
}

/** The panel catalog: every panel, in document order (what menus + a catalog UI list). */
export function panelCatalog(model: AppModel): PanelModel[] {
  return [...model.panels.values()];
}

/** Every view across all panels' layouts, in document order (depth-first). */
export function panelViews(panel: PanelModel): ViewModel[] {
  const out: ViewModel[] = [];
  const walk = (node: LayoutNode): void => {
    if (node.kind === 'view') {
      out.push(node.view);
    } else {
      node.children.forEach((c) => {
        walk(c.node);
      });
    }
  };
  walk(panel.layout);
  return out;
}
