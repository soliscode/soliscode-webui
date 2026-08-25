/**
 * The scope-qualified action id — the wire identity of one action (ADR-0029 §7 as gated, #148 slice 6).
 *
 * An action `name` is unique only **within its scope**, so a bare name cannot identify a panel, view or
 * row action to a server. The qualified form names the scope too:
 *
 * ```
 * global:#new-order
 * panel:panel.blotter#refresh
 * view:panel.blotter/grid#cancel-order
 * row:panel.blotter/grid#set-venue
 * ```
 *
 * **The scope KIND is part of it, not a decoration.** A view action and a row action can share a panel
 * id, a view id and a name — they are different actions — which is why the ADR's earlier sample
 * (`panel.blotter/view0/cancel-order`) was superseded: it cannot tell them apart. The form here
 * extends the client action registry's existing scope-kind spelling rather than inventing a third.
 *
 * **It lives in the protocol package, and is mirrored in Java**, because it is wire syntax: two
 * hand-rolled parsers — one in the pin list, one in the interpreter — is how a single identity becomes
 * two spellings that agree until they do not (#138). Shared vectors pin the pair.
 *
 * **No escaping rule.** Panel and view ids are namespaced identifiers, which cannot contain `:`, `/`
 * or `#`; action names must be too, a rule that rides `metadataVersion` 1.9 with the breaking slices
 * and is enforced narrowly until then. Escaping was rejected as a permanent cross-language
 * canonicalisation burden for a problem the schema can simply not have.
 */

/** The scopes an action can be declared at. `menu` is client-only and has no wire identity. */
export type ActionIdScope =
  | { kind: 'global' }
  | { kind: 'panel'; panelId: string }
  | { kind: 'view'; panelId: string; viewId: string }
  | { kind: 'row'; panelId: string; viewId: string };

export interface ParsedActionId extends Record<string, unknown> {
  scope: ActionIdScope;
  name: string;
}

/**
 * A namespaced identifier — the schema's own rule for a panel, view or (from 1.9) action id.
 *
 * Spelled once and composed into the three grammars below, rather than re-checked part by part. A
 * first draft parsed by hand — find the delimiters, slice, validate each piece — and grew guards
 * against duplicate delimiters and out-of-order ones that ALL survived their mutations: every
 * malformed id they were meant to catch was already caught by an identifier check further down.
 * Redundant guards look exactly like working ones, and reasoning about which are load-bearing is
 * exactly the reasoning a grammar makes unnecessary.
 */
const IDENT = '[A-Za-z][A-Za-z0-9]*(?:[._-][A-Za-z0-9]+)*';

/** `global:#name` */
const GLOBAL_ID = new RegExp(`^global:#(${IDENT})$`);
/** `panel:<panelId>#name` */
const PANEL_ID = new RegExp(`^panel:(${IDENT})#(${IDENT})$`);
/** `view:<panelId>/<viewId>#name` and its `row:` twin */
const LEAF_ID = new RegExp(`^(view|row):(${IDENT})/(${IDENT})#(${IDENT})$`);
/** The name/id rule on its own, for {@link formatActionId}. */
const IDENT_ONLY = new RegExp(`^${IDENT}$`);

/**
 * Render a scope + name as the wire id, or `undefined` when any part could not be spelled
 * unambiguously.
 *
 * Refusing is the point: until action names are identifiers by schema (1.9), one containing `:`, `/`
 * or `#` would produce an id that parses back as something else. An action that cannot be named on
 * the wire simply cannot use a feature that has to name it — which is a bounded loss, where a
 * mis-parsed id is an action invoked by mistake.
 */
export function formatActionId(scope: ActionIdScope, name: string): string | undefined {
  if (!IDENT_ONLY.test(name)) {
    return undefined;
  }
  switch (scope.kind) {
    case 'global':
      return `global:#${name}`;
    case 'panel':
      return IDENT_ONLY.test(scope.panelId) ? `panel:${scope.panelId}#${name}` : undefined;
    case 'view':
    case 'row':
      return IDENT_ONLY.test(scope.panelId) && IDENT_ONLY.test(scope.viewId)
        ? `${scope.kind}:${scope.panelId}/${scope.viewId}#${name}`
        : undefined;
  }
}

/**
 * Parse a wire id, or `undefined` if it is not one.
 *
 * Anchored and total: the grammar either matches or it does not, so there is no partially-valid id
 * and nothing to guess at. A parser that guessed would let a malformed id resolve to a real action,
 * which is the only outcome worse than not resolving at all.
 */
export function parseActionId(id: string): ParsedActionId | undefined {
  const leaf = LEAF_ID.exec(id);
  if (leaf) {
    const [, kind, panelId, viewId, name] = leaf;
    return {
      scope: {
        kind: kind === 'view' ? 'view' : 'row',
        panelId: panelId ?? '',
        viewId: viewId ?? '',
      },
      name: name ?? '',
    };
  }
  const panel = PANEL_ID.exec(id);
  if (panel) {
    return { scope: { kind: 'panel', panelId: panel[1] ?? '' }, name: panel[2] ?? '' };
  }
  const global = GLOBAL_ID.exec(id);
  return global ? { scope: { kind: 'global' }, name: global[1] ?? '' } : undefined;
}
