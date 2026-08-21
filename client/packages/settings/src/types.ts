/**
 * Settings framework types (settings-framework.md; doc 07 `settings`). A declaration is a subset of
 * JSON Schema + UI hints; values cascade through scopes from most specific to least, falling back to
 * the declaration default:
 *
 *   view (`panelId/viewId`) → panel (`panelId`) → app (`appId`) → global → declaration.default
 *
 * A scope participates only if the declaration lists it in `scopes` and the resolving context
 * supplies that scope's key.
 */

/** The override scopes, most specific first. `view` is per leaf-view instance (ADR-0018). */
export type Scope = 'global' | 'app' | 'panel' | 'view';

/** Declaration value types: the forms field catalog (forms.md T1) plus framework extras.
 *  `action` (ADR-0023) is FRAMEWORK-ONLY — no value, never persisted, invoked via a host-supplied
 *  handler; metadata `settings[]` may not declare it (publish-rejected + interpreter-dropped). */
export type SettingType =
  | 'string'
  | 'integer'
  | 'number'
  | 'decimal'
  | 'boolean'
  | 'enum'
  | 'color'
  | 'duration'
  | 'soundRef'
  | 'action';

export interface SettingDeclaration {
  id: string;
  title: string;
  type: SettingType;
  default: unknown;
  /** Allowed values for `enum`. */
  values?: unknown[];
  minimum?: number;
  maximum?: number;
  /** Which scopes may override this setting. */
  scopes: Scope[];
  /** Masked input; value redacted in ACTION_LOG audit events (features/settings.md T12). */
  sensitive?: boolean;
  ui?: {
    group?: string;
    widget?: string;
    help?: string;
    order?: number;
    hidden?: boolean;
    /** Icon token for compact/pinned renditions (ADR-0023; resolved via the components registry). */
    icon?: string;
  };
}

/** The context an accessor is bound to — supplies the keys for the view/panel/app scopes. */
export interface SettingsContext {
  panelId?: string;
  viewId?: string;
  appId?: string;
}

export type Unsubscribe = () => void;

/** What a panel/view receives (settings-framework.md): cascade-resolved get + scoped set/reset/watch. */
export interface SettingsAccessor {
  // Typed accessors (settings-framework.md API): the caller asserts the value type — `unknown` would
  // force a cast at every call site.
  /* eslint-disable @typescript-eslint/no-unnecessary-type-parameters */
  get<T>(id: string): T;
  set(id: string, value: unknown, scope: Scope): Promise<void>;
  /**
   * Whether {@link set} would accept `value` for `id`, WITHOUT writing it (ADR-0026 §6).
   *
   * Widgets need this to hold an invalid draft on screen instead of committing it: the controls are
   * value-controlled by the cascade, so a rejected write snaps the input back to the previous
   * effective value — which makes a field like `soundRef` untypeable, since `https:` is invalid on
   * the way to a valid ref. Same predicate `set` uses, so the two cannot disagree.
   */
  validates(id: string, value: unknown): boolean;
  reset(id: string, scope: Scope): Promise<void>;
  /** Fires whenever the *effective* value for this context changes. */
  watch<T>(id: string, cb: (value: T) => void): Unsubscribe;
  /* eslint-enable @typescript-eslint/no-unnecessary-type-parameters */
}

/** A persisted scoped value (the unit the persistence port stores). */
export interface ScopedValue {
  scope: Scope;
  /** The scope key: `panelId/viewId` (view), `panelId` (panel), `appId` (app), `''` (global). */
  key: string;
  id: string;
  value: unknown;
}

/**
 * Injected persistence port. The connection-backed impl (over `WS_*` owner-scoped CRUD) is wired by
 * the app shell in a later slice; the core is dependency-free and works in-memory without it.
 */
export interface SettingsStore {
  load(): Promise<ScopedValue[]>;
  save(value: ScopedValue): Promise<void>;
  remove(scope: Scope, key: string, id: string): Promise<void>;
  /**
   * Subscribe to LIVE external changes: another window in the same session committed a global/app write
   * (settings.md T10, issue #99). The callback receives the reconciled full value set for a `(scope, key)`
   * — the remote's committed ids merged over any unconfirmed local edits of THIS window (a locally dirty id
   * is preserved; a remote-removed non-dirty id is dropped). The service replaces that scope key's subset
   * with `entries` and re-notifies watchers. Optional — an in-memory store (or one without a cross-window
   * transport) omits it. Returns an unsubscribe.
   */
  subscribe?(
    onExternal: (scope: Scope, key: string, entries: Array<{ id: string; value: unknown }>) => void
  ): Unsubscribe;
}
