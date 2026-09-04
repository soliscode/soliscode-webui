/**
 * The TS half of the ADR-0019 Phase A actions[] + chrome cross-language contract (#65): every case in
 * `metadata/vectors/actions-framework/` is fed to {@link interpret}, asserting the shared `client`
 * expectation — the *global* action ids (excluding `legacy-menu:` lowered ones) the Phase-A interpreter
 * keeps, in order. The Java `ActionsVectorTest` runs the SAME cases against their `server` expectation;
 * neither side may drift from the corpus.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { buildMenu, describeMenu } from './menu-model.js';
import { FRAMEWORK_ACTION_IDS, parseAppModel, type ActionScope } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/actions-framework'
);

interface ActionCase {
  name: string;
  metadata: Record<string, unknown>;
  client: {
    /** Global (metadata `actions[]`) action ids the interpreter keeps, in order. */
    actionIds: string[];
    /** Optional: the `legacy-menu:` ids lowered from `menus[]`, in order (separators skipped). */
    menuActionIds?: string[];
    /** Optional: expected default of each `chrome.<container>.labelStyle` emitted setting. */
    chrome?: Record<string, string>;
    /** Optional: ids the interpreter keeps at a given non-global scope (`atScope`), in order. */
    scopedActions?: { scope: ActionScope; ids: string[] }[];
    /**
     * Optional: the RESOLVED MENU a surface renders (ADR-0029 §5), flattened by `describeMenu` —
     * `id` for an item, `---` for a separator, `Title[` … `]` for a submenu.
     *
     * This expectation exists because no other one in this corpus can see the ordering rule:
     * `actionIds`/`scopedActions` resolve through `atScope`, which returns document order and is
     * untouched by `menuGroup`/`menuOrder`, so a fixture written against those passes whether the rule
     * exists, is inverted, or is deleted. Client-only by design — the server parse-checks the fields
     * and never renders, the same narrower contract `metadata/vectors/expr/` uses.
     */
    resolvedMenus?: { scope: ActionScope; nodes: string[] }[];
  };
}

interface VectorFile {
  cases: ActionCase[];
}

/**
 * The global ids the DOCUMENT declares — the only thing this corpus can be about, because the Java
 * half runs the same cases and the server has no framework chrome of its own.
 *
 * Excludes the `chrome.` namespace for the same reason the corpus already excludes `legacy-menu:`
 * ids: the framework emits actions of its own into the registry (`chrome.move-to-window`, #119) and
 * an expectation naming them would be asserting what the CLIENT adds, on a fixture whose whole
 * purpose is that both sides agree about the document.
 */
function declaredGlobalIds(model: {
  actions: { atScope: (scope: ActionScope) => { id: string }[] };
}): string[] {
  return model.actions
    .atScope({ kind: 'global' })
    .map((a) => a.id)
    .filter((id) => !FRAMEWORK_ACTION_IDS.includes(id));
}

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const doc = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;

  describe(`actions vectors: ${file}`, () => {
    for (const c of doc.cases) {
      it(c.name, () => {
        const model = parseAppModel(JSON.stringify(c.metadata));
        expect(declaredGlobalIds(model)).toEqual(c.client.actionIds);
        if (c.client.menuActionIds !== undefined) {
          expect(model.actions.atScope({ kind: 'menu' }).map((a) => a.id)).toEqual(
            c.client.menuActionIds
          );
        }
        if (c.client.chrome !== undefined) {
          for (const [container, expected] of Object.entries(c.client.chrome)) {
            const decl = model.settings.find((s) => s.id === `chrome.${container}.labelStyle`);
            expect(decl?.default, `chrome.${container}.labelStyle default`).toBe(expected);
          }
        }
        for (const { scope, nodes } of c.client.resolvedMenus ?? []) {
          expect(
            // Same exclusion as `declaredGlobalIds`, one level along: the framework's own action
            // declares a `menuLocation` (it has to — 1.9 keeps a member with no menu path out of the
            // overflow entirely), so it joins every resolved menu. The corpus is about the document's.
            describeMenu(
              buildMenu(
                model.actions
                  .resolveWithScope(scope)
                  .filter((m) => !FRAMEWORK_ACTION_IDS.includes(m.action.id))
              )
            ),
            `resolved menu at ${scope.kind}`
          ).toEqual(nodes);
        }
        if (c.client.scopedActions !== undefined) {
          for (const { scope, ids } of c.client.scopedActions) {
            expect(
              model.actions.atScope(scope).map((a) => a.id),
              `atScope ${scope.kind}`
            ).toEqual(ids);
          }
        }
      });
    }
  });
}
