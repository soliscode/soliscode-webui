/**
 * SettingsService (settings-framework.md): the declaration registry + the scoped value store + the
 * cascade resolver, handing out context-bound {@link SettingsAccessor}s. Writes are **optimistic**
 * (apply locally, persist async via the injected {@link SettingsStore}, roll back + re-notify on
 * rejection); `watch` fires only when a context's *effective* value actually changes. Pure and
 * host-agnostic — the connection-backed persistence + the dialog UI are wired separately.
 */
import type {
  Scope,
  SettingDeclaration,
  SettingType,
  SettingsAccessor,
  SettingsContext,
  SettingsStore,
  Unsubscribe,
} from './types.js';

/** Cascade precedence, most specific first. */
const CASCADE: readonly Scope[] = ['view', 'panel', 'app', 'global'];

/** The scope key for a (scope, context); `undefined` when the context lacks it (scope skipped). */
function scopeKey(scope: Scope, ctx: SettingsContext): string | undefined {
  switch (scope) {
    case 'view':
      return ctx.panelId !== undefined && ctx.viewId !== undefined
        ? `${ctx.panelId}/${ctx.viewId}`
        : undefined;
    case 'panel':
      return ctx.panelId;
    case 'app':
      return ctx.appId;
    case 'global':
      return '';
  }
}

/** Separator for the flat value-store key `scope\0key\0id`. A NUL byte can't appear in a scope/key/id
 *  (identifiers + `panelId/viewId` paths), so it never collides and the id is recoverable as the segment
 *  after the last separator ({@link SettingsService.revalidateStoredValues}). */
const VALUE_KEY_SEP = '\u0000';

function valueKey(scope: Scope, key: string, id: string): string {
  return `${scope}${VALUE_KEY_SEP}${key}${VALUE_KEY_SEP}${id}`;
}

function sameDeclaration(a: SettingDeclaration, b: SettingDeclaration): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}

/**
 * Whether a value is assignable to its declaration (type + enum membership + bounds). A mismatch
 * (e.g. an enum value dropped, or a bound tightened, across versions) is discarded at load.
 *
 * This is the ONE rule for a setting value, shared with the server's publish check of a `settings[]`
 * default (#271, ADR-0045 D7): `metadata/vectors/setting-values/` is run against this function and
 * against Java's `SettingValues`, so the two cannot drift. Change it there first.
 */
export function valueMatchesDeclaration(
  decl: Pick<SettingDeclaration, 'type' | 'values' | 'minimum' | 'maximum'>,
  value: unknown
): boolean {
  switch (decl.type) {
    case 'action':
      // Actions have NO value (ADR-0023): any stored value is invalid and discards at load; a
      // set() against one is rejected the same way any type-mismatched write is.
      return false;
    case 'boolean':
      return typeof value === 'boolean';
    case 'string':
    case 'color':
    case 'soundRef':
      return typeof value === 'string';
    case 'enum':
      return decl.values?.some((v) => v === value) ?? false;
    case 'integer':
      return typeof value === 'number' && Number.isInteger(value) && withinBounds(decl, value);
    case 'number':
    case 'duration':
      return typeof value === 'number' && Number.isFinite(value) && withinBounds(decl, value);
    case 'decimal': {
      // Decimals may be carried as a numeric string (doc 07) or a JS number; both must parse finite and
      // satisfy the declared bounds.
      const n =
        typeof value === 'number'
          ? value
          : typeof value === 'string' && value.trim() !== ''
            ? Number(value)
            : Number.NaN;
      return Number.isFinite(n) && withinBounds(decl, n);
    }
  }
}

function withinBounds(
  decl: Pick<SettingDeclaration, 'minimum' | 'maximum'>,
  value: number
): boolean {
  if (decl.minimum !== undefined && value < decl.minimum) {
    return false;
  }
  return !(decl.maximum !== undefined && value > decl.maximum);
}

interface Watcher {
  id: string;
  ctx: SettingsContext;
  cb: (value: unknown) => void;
  last: unknown;
}

/**
 * Extra per-type value rules, supplied by the composition root (ADR-0026 §6).
 *
 * They exist because some value rules live in packages this one may not import. `soundRef` is the
 * case that forced it: a sound asset URL must satisfy the same same-origin-relative-path rule as a
 * metadata asset ref, and that predicate lives in `@soliscode/components`, which
 * `modules/README.md` does not permit `settings` to depend on. Injecting it keeps ONE
 * implementation of the rule (#138) without inventing a package edge for one function.
 */
export type SettingValueValidators = Partial<Record<SettingType, (value: unknown) => boolean>>;

export interface SettingsServiceOptions {
  /** Injected persistence; omit for in-memory only. */
  store?: SettingsStore;
  /**
   * Extra per-type value rules. Types in {@link SettingsService.VALIDATOR_REQUIRED} FAIL CLOSED
   * when absent — see the note there for why an optional rule is nonetheless not optional.
   */
  valueValidators?: SettingValueValidators;
}

export class SettingsService {
  private readonly decls = new Map<string, SettingDeclaration>();
  private readonly values = new Map<string, unknown>();
  private readonly watchers = new Set<Watcher>();
  private readonly changeListeners = new Set<() => void>();
  private readonly store: SettingsStore | undefined;
  /** Setting ids already warned-about for a discarded stored value (log once, not per boot value). */
  private readonly discardWarned = new Set<string>();
  /**
   * Per value-key rollback baseline: the pre-streak (last-settled) state, captured once at the start of
   * an unsettled optimistic streak and held until it settles. Rolling a failed write back to `prev` (the
   * value it superseded) is WRONG when that `prev` was itself an unconfirmed optimistic value — the
   * connection store writes a whole scope document atomically, so two rapid same-key edits succeed or fail
   * together. On failure we must revert to the confirmed baseline, not an intermediate optimistic value,
   * or the local value diverges from what persisted (split-brain).
   */
  private readonly baselines = new Map<string, { had: boolean; prev: unknown }>();
  /** Ids currently sourced from app metadata — tracked so a METADATA_UPDATE can drop the removed ones. */
  private readonly metadataIds = new Set<string>();
  /** Per-panel declared defaults (ADR-0045 D7), set from metadata by {@link setPanelDefaults}. */
  private panelDefaults: ReadonlyMap<string, ReadonlyMap<string, unknown>> = new Map();
  /** Ids registered from framework/code (via {@link register}) — metadata must never clobber or drop these. */
  private readonly codeIds = new Set<string>();
  private readonly valueValidators: SettingValueValidators;
  /** Types already warned-about for a missing injected validator (log once, not per write). */
  private readonly unwiredWarned = new Set<SettingType>();

  /**
   * Types whose values are meaningless — and unchecked — without an injected rule, so an unwired
   * service rejects them rather than accepting anything (ADR-0026 §6).
   *
   * The design gate is the reason this exists. Injection was chosen over a package edge on the
   * grounds that "the composition root wires it", and the review pointed out there are TWO
   * composition roots in production, not one; a rule that is configuration can be forgotten in a
   * place nobody is looking. Failing closed converts "silently unchecked" into a visible, one-time
   * developer warning at the moment the gap becomes real.
   */
  static readonly VALIDATOR_REQUIRED: ReadonlySet<SettingType> = new Set<SettingType>(['soundRef']);

  constructor(opts: SettingsServiceOptions = {}) {
    this.store = opts.store;
    this.valueValidators = opts.valueValidators ?? {};
  }

  /**
   * Wire the store's LIVE cross-window external-change feed (#99, settings.md T10) into this service:
   * another window's committed global/app writes are applied via {@link applyExternal} (which bypasses
   * {@code store.save} — no re-broadcast loop). Returns an unsubscribe so the CALLER owns the lifecycle
   * (a React effect setup/cleanup) — a subscribe living in the constructor of a `useState`-held singleton
   * would be lost forever if a StrictMode remount's effect-cleanup released it. Re-callable: each call
   * makes a fresh subscription. A no-op (returns a noop unsubscribe) when the store has no external feed.
   */
  connectExternalSync(): Unsubscribe {
    return (
      this.store?.subscribe?.((scope, key, entries) => {
        this.applyExternal(scope, key, entries);
      }) ?? (() => undefined)
    );
  }

  /** Register a framework/code declaration. A duplicate id must be an identical declaration (idempotent)
   *  else throws; the id must not contain the value-key NUL separator. Code declarations take precedence
   *  over metadata (a metadata declaration for the same id is ignored, {@link setMetadataDeclarations}). */
  register(decl: SettingDeclaration): void {
    if (decl.id.includes(VALUE_KEY_SEP)) {
      throw new Error('a settings declaration id must not contain a NUL byte');
    }
    // The idempotency/conflict guard applies only to a prior CODE registration; code takes precedence over
    // metadata, so registering over a metadata-owned id just CLAIMS it (overwrite, no conflict).
    const prior = this.decls.get(decl.id);
    if (this.codeIds.has(decl.id) && prior !== undefined && !sameDeclaration(prior, decl)) {
      throw new Error(`conflicting settings declaration for "${decl.id}"`);
    }
    this.decls.set(decl.id, decl);
    this.codeIds.add(decl.id);
    this.metadataIds.delete(decl.id); // claim from metadata — a later metadata update must not drop it
  }

  /**
   * Register several code declarations. Safe at any time, not only before {@link load}: a declaration that
   * arrives LATE (an operator panel pack's, once the window's pack index settles, ADR-0045 #275) may meet
   * values already loaded under its id, which were retained unvalidated while it had no declaration. So,
   * as {@link setMetadataDeclarations} does, every stored value is revalidated (one the new declaration
   * rejects is discarded to the next cascade level) and watchers are told.
   */
  registerAll(decls: readonly SettingDeclaration[]): void {
    for (const decl of decls) {
      this.register(decl);
    }
    if (decls.length > 0) {
      this.revalidateStoredValues();
      this.notify();
    }
  }

  /**
   * Install the app-metadata-sourced declarations (doc 07 top-level `settings[]`), REPLACING the prior
   * metadata set — the additive/idempotent {@link register} is for framework/code built-ins. Unlike
   * `register`, this is the metadata lifecycle across `METADATA_UPDATE`:
   *  - a declaration DROPPED from the metadata is removed from the registry — its stored value is RETAINED
   *    but no longer rendered (an unknown/removed setting, features/settings.md T13);
   *  - a CHANGED declaration replaces the prior (a tightened declaration across versions is allowed, where
   *    `register` would throw on the conflict);
   *  - a stored value that a new/changed declaration now rejects is discarded to the next cascade level,
   *    logged once (settings-framework.md failure modes).
   * Call this BEFORE {@link load} on first boot so load-validation sees the declarations.
   */
  setMetadataDeclarations(next: readonly SettingDeclaration[]): void {
    // Metadata may neither clobber a code/framework-registered id (a later update would then DELETE the
    // code declaration) nor use a NUL in an id (it would corrupt the value-key separator) — drop both.
    const applicable = next.filter((d) => !d.id.includes(VALUE_KEY_SEP) && !this.codeIds.has(d.id));
    const nextIds = new Set(applicable.map((d) => d.id));
    for (const id of this.metadataIds) {
      if (!nextIds.has(id)) {
        this.decls.delete(id); // removed from metadata — drop the declaration (value retained, T13)
      }
    }
    for (const decl of applicable) {
      this.decls.set(decl.id, decl); // add or replace (metadata may tighten a declaration)
    }
    this.metadataIds.clear();
    for (const id of nextIds) {
      this.metadataIds.add(id);
    }
    this.revalidateStoredValues();
    this.notify();
  }

  /** Discard any stored value its (possibly newly-tightened) declaration now rejects — to the next cascade
   *  level, logged once. The value key is `scope\0key\0id` ({@link valueKey}), so the id is the segment
   *  after the last separator (scope/key/id never contain the NUL separator). */
  private revalidateStoredValues(): void {
    for (const vk of [...this.values.keys()]) {
      const id = vk.slice(vk.lastIndexOf(VALUE_KEY_SEP) + 1);
      const decl = this.decls.get(id);
      if (decl !== undefined && !this.valueMatches(decl, this.values.get(vk))) {
        this.values.delete(vk);
        this.warnDiscardedOnce(id);
      }
    }
  }

  /** All declarations, or only those overridable at `scope`. */
  declarations(scope?: Scope): SettingDeclaration[] {
    const all = [...this.decls.values()];
    return scope === undefined ? all : all.filter((d) => d.scopes.includes(scope));
  }

  /** Load persisted values from the injected store (boot); fires watchers whose effective value changed. */
  async load(): Promise<void> {
    if (this.store === undefined) {
      return;
    }
    for (const sv of await this.store.load()) {
      const decl = this.decls.get(sv.id);
      // A stored value that violates its (possibly tightened-across-versions) declaration is discarded to
      // the next cascade level — never applied — and logged once (settings-framework.md failure modes). A
      // value with NO declaration is retained but not rendered (an unknown/removed setting, retained per
      // T13); it simply sits in the map until a declaration for it appears.
      if (decl !== undefined && !this.valueMatches(decl, sv.value)) {
        this.warnDiscardedOnce(sv.id);
        continue;
      }
      this.values.set(valueKey(sv.scope, sv.key, sv.id), sv.value);
    }
    this.notify();
  }

  /**
   * The full value rule: the declaration's own shape (type/enum/bounds) AND any injected per-type
   * rule. Every place that previously called {@link valueMatchesDeclaration} directly goes through
   * here, so the write path, the load path, the external-sync path and load-time revalidation
   * cannot diverge on what a valid value is.
   */
  private valueMatches(decl: SettingDeclaration, value: unknown): boolean {
    if (!valueMatchesDeclaration(decl, value)) {
      return false;
    }
    const extra = this.valueValidators[decl.type];
    if (extra !== undefined) {
      return extra(value);
    }
    if (SettingsService.VALIDATOR_REQUIRED.has(decl.type)) {
      this.warnUnwiredOnce(decl.type);
      return false; // fail closed — see VALIDATOR_REQUIRED
    }
    return true;
  }

  private warnUnwiredOnce(type: SettingType): void {
    if (this.unwiredWarned.has(type)) {
      return;
    }
    this.unwiredWarned.add(type);
    console.warn(
      `settings: no value validator wired for type "${type}" — its values are rejected. ` +
        'Pass valueValidators to SettingsService (ADR-0026 §6).'
    );
  }

  private warnDiscardedOnce(id: string): void {
    if (this.discardWarned.has(id)) {
      return;
    }
    this.discardWarned.add(id);
    console.warn(`settings: discarded a stored value for "${id}" that violates its declaration`);
  }

  /**
   * Apply a LIVE external change to a `(scope, key)` value subset — another window in the same session
   * committed a global/app write (settings.md T10, issue #99). REPLACES the subset: sets each pushed id
   * (validated against its declaration exactly like {@link load}, a violating value discarded to the next
   * cascade level + logged once), removes any locally-held value at this `(scope, key)` absent from
   * `entries` (a remote reset), and {@link notify}s once. Fed by the connection store's per-id
   * reconciliation, so `entries` already preserves this window's unconfirmed local edits — no optimistic
   * value is lost. It writes directly into the value map and never calls the store, so there is no
   * re-broadcast loop.
   */
  applyExternal(scope: Scope, key: string, entries: Array<{ id: string; value: unknown }>): void {
    const keep = new Set<string>();
    for (const { id, value } of entries) {
      const decl = this.decls.get(id);
      if (decl !== undefined && !this.valueMatches(decl, value)) {
        this.warnDiscardedOnce(id); // falls through to the next cascade level, never applied
        continue;
      }
      this.values.set(valueKey(scope, key, id), value);
      keep.add(id);
    }
    // Drop any value at this (scope, key) the remote no longer holds (a reset, or a discarded value). The
    // NUL separator makes the prefix match exact — a sibling key sharing a prefix can't be caught.
    const prefix = `${scope}${VALUE_KEY_SEP}${key}${VALUE_KEY_SEP}`;
    for (const vk of [...this.values.keys()]) {
      if (vk.startsWith(prefix) && !keep.has(vk.slice(prefix.length))) {
        this.values.delete(vk);
      }
    }
    this.notify();
  }

  /** A context-bound accessor (a panel host binds `{panelId, viewId, appId}`; the global dialog uses
   *  partial contexts). */
  accessor(ctx: SettingsContext): SettingsAccessor {
    /* eslint-disable @typescript-eslint/no-unnecessary-type-parameters -- typed accessors, see SettingsAccessor */
    return {
      get: <T>(id: string): T => this.resolve(id, ctx) as T,
      set: (id, value, scope) => this.write(id, value, scope, ctx),
      validates: (id, value) => {
        const decl = this.decls.get(id);
        // An undeclared id is accepted by `write` (declarations may register later), so it is
        // accepted here too — the two answers have to match or the widget lies about the outcome.
        return decl === undefined || this.valueMatches(decl, value);
      },
      reset: (id, scope) => this.clear(id, scope, ctx),
      watch: <T>(id: string, cb: (value: T) => void): Unsubscribe =>
        this.addWatcher(id, ctx, cb as (value: unknown) => void),
    };
    /* eslint-enable @typescript-eslint/no-unnecessary-type-parameters */
  }

  /**
   * The effective value for `id` in `ctx` AND the cascade scope it came from (`'default'` when nothing
   * overrides). The settings dialog uses this to show the effective value + a "from {scope}" badge.
   */
  effective(id: string, ctx: SettingsContext): { value: unknown; source: Scope | 'default' } {
    const decl = this.decls.get(id);
    if (decl === undefined) {
      return { value: undefined, source: 'default' };
    }
    for (const scope of CASCADE) {
      if (!decl.scopes.includes(scope)) {
        continue;
      }
      const key = scopeKey(scope, ctx);
      if (key === undefined) {
        continue;
      }
      const value = this.values.get(valueKey(scope, key, id));
      if (value !== undefined) {
        return { value, source: scope };
      }
    }
    // The author's per-panel default (`settingDefaults`, ADR-0045 D7, #273): beneath every user-set scope,
    // above the declaration's own. Keyed by PANEL, so the panel header (no viewId) and every view in the
    // panel resolve the same value. A value its declaration rejects is ignored, as a stored one would be.
    const panelDefault =
      ctx.panelId === undefined ? undefined : this.panelDefaults.get(ctx.panelId)?.get(id);
    if (panelDefault !== undefined && this.valueMatches(decl, panelDefault)) {
      return { value: panelDefault, source: 'default' };
    }
    return { value: decl.default, source: 'default' };
  }

  /**
   * Replace every panel's declared defaults (ADR-0045 D7): panel id → setting id → value, from the active
   * metadata. Watchers re-fire, so an open panel follows a republish that changes a default.
   */
  setPanelDefaults(next: ReadonlyMap<string, ReadonlyMap<string, unknown>>): void {
    this.panelDefaults = next;
    this.notify();
  }

  /**
   * Whether an explicit value is stored at (`scope`, `ctx`'s key) for `id` — i.e. this scope holds an
   * override, so the dialog offers "reset to inherited" there (independent of whether a NARROWER scope
   * currently shadows it in the effective cascade).
   */
  hasOverride(id: string, scope: Scope, ctx: SettingsContext): boolean {
    const key = scopeKey(scope, ctx);
    return key !== undefined && this.values.has(valueKey(scope, key, id));
  }

  private resolve(id: string, ctx: SettingsContext): unknown {
    return this.effective(id, ctx).value;
  }

  private async write(
    id: string,
    value: unknown,
    scope: Scope,
    ctx: SettingsContext
  ): Promise<void> {
    // A declared setting rejects a value it could never load back (type/enum/bounds — the same
    // rule load applies); an `action` has NO value, so every write rejects (ADR-0023). Values
    // for not-yet-declared ids pass (declarations can register after a persisted write arrives).
    const decl = this.decls.get(id);
    if (decl !== undefined && !this.valueMatches(decl, value)) {
      throw new Error(
        decl.type === 'action'
          ? `setting "${id}" is an action item and holds no value`
          : `value does not match the declaration of setting "${id}"`
      );
    }
    const key = this.requireScopeKey(id, scope, ctx);
    const vk = valueKey(scope, key, id);
    const store = this.store;
    this.captureBaseline(vk, store !== undefined);
    this.values.set(vk, value); // optimistic
    this.notify();
    if (store === undefined) {
      return;
    }
    try {
      await store.save({ scope, key, id, value });
      if (this.values.get(vk) === value) {
        this.baselines.delete(vk); // our value is the latest AND now confirmed — the streak settled
      } else {
        // Superseded by a newer optimistic write, but OUR value DID persist — it becomes the confirmed
        // fallback a later failing write must roll back to (not the stale pre-streak baseline).
        this.baselines.set(vk, { had: true, prev: value });
      }
    } catch (err) {
      this.rollbackToBaseline(vk);
      throw err;
    }
  }

  private async clear(id: string, scope: Scope, ctx: SettingsContext): Promise<void> {
    const key = this.requireScopeKey(id, scope, ctx);
    const vk = valueKey(scope, key, id);
    const store = this.store;
    this.captureBaseline(vk, store !== undefined);
    this.values.delete(vk); // optimistic
    this.notify();
    if (store === undefined) {
      return;
    }
    try {
      await store.remove(scope, key, id);
      if (!this.values.has(vk)) {
        this.baselines.delete(vk); // the delete is the latest AND now confirmed — the streak settled
      } else {
        // Superseded by a newer write, but OUR removal DID persist — the confirmed fallback is "absent".
        this.baselines.set(vk, { had: false, prev: undefined });
      }
    } catch (err) {
      this.rollbackToBaseline(vk);
      throw err;
    }
  }

  /** Snapshot the pre-streak state for `vk` once (held until the streak settles), when persistence is on. */
  private captureBaseline(vk: string, active: boolean): void {
    if (active && !this.baselines.has(vk)) {
      this.baselines.set(vk, { had: this.values.has(vk), prev: this.values.get(vk) });
    }
  }

  /** Revert `vk` to its streak baseline (a failed atomic write undoes the WHOLE streak, not just the last
   *  edit); a sibling in-flight op for the same key may have consumed the baseline already (no-op then). */
  private rollbackToBaseline(vk: string): void {
    const base = this.baselines.get(vk);
    if (base !== undefined) {
      this.baselines.delete(vk);
      this.restore(vk, base.had, base.prev);
    }
  }

  private requireScopeKey(id: string, scope: Scope, ctx: SettingsContext): string {
    const decl = this.decls.get(id);
    if (decl === undefined || !decl.scopes.includes(scope)) {
      throw new Error(`scope "${scope}" is not allowed for setting "${id}"`);
    }
    const key = scopeKey(scope, ctx);
    if (key === undefined) {
      throw new Error(`the context lacks the key for scope "${scope}"`);
    }
    return key;
  }

  private restore(vk: string, had: boolean, prev: unknown): void {
    if (had) {
      this.values.set(vk, prev);
    } else {
      this.values.delete(vk);
    }
    this.notify();
  }

  private addWatcher(id: string, ctx: SettingsContext, cb: (value: unknown) => void): Unsubscribe {
    const watcher: Watcher = { id, ctx, cb, last: this.resolve(id, ctx) };
    this.watchers.add(watcher);
    return () => this.watchers.delete(watcher);
  }

  /**
   * Subscribe to EVERY local mutation of the value map — the optimistic write, its rollback, a reset, and
   * load — NOT effective-value-filtered like {@link SettingsAccessor.watch}. The settings dialog uses it
   * to keep its source badges + reset-enabled state fresh even when a change leaves a row's effective value
   * unchanged (the same value at two scopes) or originates from another row/window. Returns an unsubscribe.
   */
  onChange(cb: () => void): Unsubscribe {
    this.changeListeners.add(cb);
    return () => this.changeListeners.delete(cb);
  }

  private notify(): void {
    for (const watcher of this.watchers) {
      const value = this.resolve(watcher.id, watcher.ctx);
      if (value !== watcher.last) {
        watcher.last = value;
        watcher.cb(value);
      }
    }
    for (const listener of this.changeListeners) {
      listener();
    }
  }
}
