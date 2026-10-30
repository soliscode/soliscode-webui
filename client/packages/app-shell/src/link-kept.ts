/**
 * A kept link's values (ADR-0050 D3, #314): what a view whose `resubscribe` rule declares
 * `onUnlink: "keep"` goes on showing when its links are cut, persisted as framework state
 * (`panelFramework[panelId].linkKept`).
 *
 * Stored per view id, as the string values at the context paths the view's keep rules read, one entry
 * per type — never a whole context, which is arbitrary JSON from another panel. The workspace document
 * and a window move are hostile input, so the reader and the writer apply ONE set of bounds, and the
 * reader drops a whole `linkKept` that breaks any of them (a half-kept context scopes to something the
 * user never saw). Every object built here is built with `Object.fromEntries`, which defines own data
 * properties, so a stored `__proto__` key is just a key; and it is only ever READ with `Object.hasOwn`.
 */
import type { ConsumeRule, LayoutNode, PanelModel } from './interpreter.js';

/** One kept type's values: context path → the string at that path in the context last shown. */
export interface KeptEntry {
  readonly type: string;
  readonly values: Readonly<Record<string, string>>;
}

/** A panel's kept values: view id → one entry per kept type. */
export type LinkKept = Readonly<Record<string, readonly KeptEntry[]>>;

/** The bounds of ADR-0050 D3, in UTF-8 bytes. Publish enforces the ones the metadata decides (D1). */
export const LINK_KEPT_LIMITS = {
  views: 16,
  typesPerView: 4,
  valuesPerType: 8,
  stringBytes: 128,
  totalBytes: 4096,
} as const;

const encoder = new TextEncoder();
const bytes = (s: string): number => encoder.encode(s).length;
const boundedString = (s: unknown): s is string =>
  typeof s === 'string' && s !== '' && bytes(s) <= LINK_KEPT_LIMITS.stringBytes;
const isPlainObject = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);

/** One view's entries, or undefined when any of them breaks a bound. */
function parseEntries(value: unknown): KeptEntry[] | undefined {
  if (!Array.isArray(value) || value.length === 0 || value.length > LINK_KEPT_LIMITS.typesPerView) {
    return undefined;
  }
  const seen = new Set<string>();
  const out: KeptEntry[] = [];
  for (const item of value) {
    if (!isPlainObject(item) || !boundedString(item['type']) || seen.has(item['type'])) {
      return undefined;
    }
    seen.add(item['type']);
    const values = item['values'];
    if (!isPlainObject(values)) {
      return undefined;
    }
    const pairs = Object.entries(values);
    if (pairs.length === 0 || pairs.length > LINK_KEPT_LIMITS.valuesPerType) {
      return undefined;
    }
    if (!pairs.every(([path, v]) => boundedString(path) && boundedString(v))) {
      return undefined;
    }
    out.push({ type: item['type'], values: Object.fromEntries(pairs) as Record<string, string> });
  }
  return out;
}

/**
 * Read a stored or moved `linkKept` — all of it, or none (ADR-0050 D3). Undefined when absent or when
 * anything breaks a bound; the caller keeps the panel's other framework fields either way.
 */
export function parseLinkKept(value: unknown): LinkKept | undefined {
  if (!isPlainObject(value)) {
    return undefined;
  }
  const views = Object.entries(value);
  if (views.length === 0 || views.length > LINK_KEPT_LIMITS.views) {
    return undefined;
  }
  const out: Array<[string, KeptEntry[]]> = [];
  for (const [viewId, entries] of views) {
    const parsed = viewId === '' ? undefined : parseEntries(entries);
    if (parsed === undefined) {
      return undefined;
    }
    out.push([viewId, parsed]);
  }
  const kept = Object.fromEntries(out) as LinkKept;
  return bytes(JSON.stringify(kept)) <= LINK_KEPT_LIMITS.totalBytes ? kept : undefined;
}

/** What a view's keep rules read: type → the context paths, in rule order. */
export type DeclaredKeep = ReadonlyMap<string, ReadonlySet<string>>;

/** The keep declarations of every view of a panel: view id → {@link DeclaredKeep}. */
export function declaredKeepOf(panel: PanelModel): Map<string, DeclaredKeep> {
  const out = new Map<string, DeclaredKeep>();
  const walk = (node: LayoutNode): void => {
    if (node.kind === 'split') {
      node.children.forEach((child) => {
        walk(child.node);
      });
      return;
    }
    const declared = keepPathsOf(node.view.linking?.consumes ?? []);
    if (declared.size > 0) {
      out.set(node.view.id, declared);
    }
  };
  walk(panel.layout);
  return out;
}

/** Keep only what `declared` reads: its types, and their declared paths. Undefined when nothing is left. */
function prune(entries: readonly KeptEntry[], declared: DeclaredKeep): KeptEntry[] | undefined {
  const out: KeptEntry[] = [];
  for (const entry of entries) {
    const paths = declared.get(entry.type);
    if (paths === undefined) {
      continue;
    }
    const values = Object.entries(entry.values).filter(([path]) => paths.has(path));
    if (values.length > 0) {
      out.push({ type: entry.type, values: Object.fromEntries(values) });
    }
  }
  return out.length > 0 ? out : undefined;
}

/**
 * The panel's `linkKept` after `viewId` writes `next` (ADR-0050 D3/D4).
 *
 * Rebuilt from what the panel DECLARES, every time: a view the panel no longer has never mounts, so
 * this is the only place its entry can be pruned. A `next` that would break a bound DELETES the
 * view's entry rather than leave an older one — a reload then shows the panel's own view, not an
 * instrument older than the last one shown. Undefined when nothing is kept.
 */
export function writeLinkKept(
  current: LinkKept | undefined,
  viewId: string,
  next: readonly KeptEntry[] | undefined,
  declared: ReadonlyMap<string, DeclaredKeep>
): LinkKept | undefined {
  const views: Array<[string, KeptEntry[]]> = [];
  for (const [id, entries] of Object.entries(current ?? {})) {
    const decl = declared.get(id);
    const pruned = id === viewId || decl === undefined ? undefined : prune(entries, decl);
    if (pruned !== undefined) {
      views.push([id, pruned]);
    }
  }
  const decl = declared.get(viewId);
  const mine = next === undefined || decl === undefined ? undefined : prune(next, decl);
  const fits = (entries: KeptEntry[]): boolean => parseEntries(entries) !== undefined;
  if (mine !== undefined && fits(mine) && views.length < LINK_KEPT_LIMITS.views) {
    const withMine = Object.fromEntries([...views, [viewId, mine]]) as LinkKept;
    if (bytes(JSON.stringify(withMine)) <= LINK_KEPT_LIMITS.totalBytes) {
      return withMine;
    }
  }
  return views.length > 0 ? Object.fromEntries(views) : undefined;
}

/** The minimal shape the kept port needs of a panel's framework entry. */
interface KeptHolder {
  linkKept?: LinkKept;
}

/**
 * One view's kept-values port over a panel framework map (ADR-0050 D4). `stored` is read once, at
 * creation (mount). `write` rebuilds the panel's whole `linkKept` from what the panel declares, under
 * D3's bounds, then calls `onWrite`. It UPDATES an existing entry and never creates one: a targeted
 * replay can reach a view after its closed panel's entry was reconciled away, and a created entry would
 * hand a reopened panel the closed one's state.
 */
export function createKeptPort<T extends KeptHolder>(
  framework: Map<string, T>,
  panelId: string,
  viewId: string,
  declared: () => ReadonlyMap<string, DeclaredKeep>,
  onWrite: () => void
): {
  readonly stored: readonly KeptEntry[] | undefined;
  write(next: KeptEntry[] | undefined): void;
} {
  return {
    // Own properties only: a view id may be `toString` or `constructor` (publish accepts both), and an
    // inherited Object.prototype member is not a stored value.
    stored: ownView(framework.get(panelId)?.linkKept, viewId),
    write(next) {
      const entry = framework.get(panelId);
      if (entry === undefined) {
        return;
      }
      const linkKept = writeLinkKept(entry.linkKept, viewId, next, declared());
      const updated: T = { ...entry };
      if (linkKept === undefined) {
        delete updated.linkKept;
      } else {
        updated.linkKept = linkKept;
      }
      framework.set(panelId, updated);
      onWrite();
    },
  };
}

/** A view's stored entries, read as an OWN property only. */
function ownView(kept: LinkKept | undefined, viewId: string): readonly KeptEntry[] | undefined {
  return kept !== undefined && Object.hasOwn(kept, viewId) ? kept[viewId] : undefined;
}

/**
 * The context paths each type's `keep` rules read (ADR-0050 D2) — one spelling, shared by the
 * coordinator that reads kept values and the writer that prunes them, which must agree.
 */
export function keepPathsOf(consumes: readonly ConsumeRule[]): Map<string, Set<string>> {
  const out = new Map<string, Set<string>>();
  for (const rule of consumes) {
    if (rule.onUnlink !== 'keep') {
      continue;
    }
    const paths = out.get(rule.type) ?? new Set<string>();
    for (const path of Object.values(rule.fields)) {
      paths.add(path);
    }
    out.set(rule.type, paths);
  }
  return out;
}
