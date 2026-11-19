/**
 * The TS half of ADR-0033's view-parameter rules (#180 slice 1): every case in
 * `metadata/vectors/view-params/` is fed to {@link parseAppModel}, asserting the shared `client`
 * expectation. The Java `ViewParamsVectorTest` runs the SAME cases against their `server`
 * expectation — neither side may drift from the corpus.
 *
 * The two halves pin DIFFERENT contracts, deliberately, which is the reason this is a fixture and
 * not two independent tests. The server REJECTS params on a non-`record` view at publish. The client
 * has no publish step, so its half is a DROP from the interpreted model — the narrower contract, and
 * the one that still holds for a document written before the server gate existed. CLAUDE.md permits
 * exactly this asymmetry; what it forbids is forking the logic.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it, vi } from 'vitest';

import { parseAppModel, type LayoutNode, type ViewModel } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/view-params'
);

interface ViewParamCase {
  name: string;
  comment?: string;
  metadata: Record<string, unknown>;
  client?: {
    /** Param name → the column it scopes, across every view the model kept. */
    params?: Record<string, string>;
    /** Every consume reaction surviving interpretation. */
    consumeReactions?: string[];
    /** The label of every param CONTROL that survived (1.12) — empty where the gate dropped it. */
    controlLabels?: string[];
    /**
     * Each SOURCE table's declared params (1.14, ADR-0035): table id → param id → the column it
     * scopes. Empty where the version gate dropped them, which is the half that keeps the client from
     * honouring a scope publish refuses.
     */
    tableParams?: Record<string, Record<string, string>>;
    /** The ids of the table views that kept a hierarchy (#324: dropped from a scoped one at 1.27+). */
    hierarchies?: string[];
    /** The ids of the views whose hierarchy the client dropped AND said so (#324: it warns). */
    warned?: string[];
    /**
     * Each FORM view's 1.34 config as the client reads it (ADR-0055 D10): its effective `onSuccess`, how
     * many layout sections it kept (null: the default layout), the params it loads (null: it edits no
     * row), and whether its row binding is the problem state.
     */
    forms?: Record<
      string,
      { onSuccess: string; sections: number | null; load: string[] | null; invalid: boolean }
    >;
    /** Each command param that kept a rule: `<command>/<param>` → the rule keys it kept. */
    rules?: Record<string, string[]>;
  };
}

function viewsOf(node: LayoutNode, out: ViewModel[]): void {
  if (node.kind === 'view') {
    out.push(node.view);
    return;
  }
  for (const child of node.children) {
    viewsOf(child.node, out);
  }
}

describe('view-params vectors — the client half of ADR-0033', () => {
  const files = readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'));

  it('the corpus is present and non-empty', () => {
    // A vector suite that silently finds no files is the "check that cannot fail" shape: every
    // per-case assertion below would vacuously pass.
    expect(files.length).toBeGreaterThan(0);
  });

  for (const file of files) {
    const corpus = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as {
      cases: ViewParamCase[];
    };
    expect(corpus.cases.length).toBeGreaterThan(0);

    for (const testCase of corpus.cases) {
      const expected = testCase.client;
      if (!expected) {
        continue; // a server-only case; the Java half asserts it
      }
      it(`${file}: ${testCase.name}`, () => {
        const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const model = parseAppModel(JSON.stringify(testCase.metadata));
        const warnings = warn.mock.calls.map((args) => String(args[0]));
        warn.mockRestore();
        const views: ViewModel[] = [];
        for (const panel of model.panels.values()) {
          viewsOf(panel.layout, views);
        }
        if (expected.params) {
          const actual: Record<string, string> = {};
          for (const view of views) {
            for (const [name, param] of Object.entries(view.params ?? {})) {
              actual[name] = param.scopes;
            }
          }
          expect(actual).toEqual(expected.params);
        }
        if (expected.controlLabels) {
          const actual = views.flatMap((v) =>
            Object.values(v.params ?? {})
              .map((param) => param.control?.label)
              .filter((label): label is string => label !== undefined)
          );
          expect(actual.sort()).toEqual([...expected.controlLabels].sort());
        }
        if (expected.tableParams) {
          const actual: Record<string, Record<string, string>> = {};
          for (const table of model.tables.values()) {
            if (table.params.length > 0) {
              actual[table.id] = Object.fromEntries(table.params.map((p) => [p.id, p.column]));
            }
          }
          expect(actual).toEqual(expected.tableParams);
        }
        if (expected.hierarchies) {
          const actual = views
            .filter((v) => v.tableConfig?.hierarchy !== undefined)
            .map((v) => v.id);
          expect(actual.sort()).toEqual([...expected.hierarchies].sort());
        }
        if (expected.warned) {
          const actual = warnings
            .filter((message) => message.includes('cannot be scoped by params'))
            .map((message) => /view "([^"]*)"/.exec(message)?.[1] ?? message);
          expect(actual.sort()).toEqual([...expected.warned].sort());
        }
        if (expected.forms) {
          const actual: Record<string, unknown> = {};
          for (const view of views.filter((v) => v.type === 'form')) {
            actual[view.id] = {
              onSuccess: view.form?.onSuccess ?? 'keep',
              sections: view.form?.layout?.sections.length ?? null,
              load: view.form?.load === undefined ? null : Object.keys(view.form.load).sort(),
              invalid: view.form?.invalidRowBinding !== undefined,
            };
          }
          expect(actual).toEqual(expected.forms);
        }
        if (expected.rules) {
          const actual: Record<string, string[]> = {};
          for (const command of model.commands.values()) {
            for (const param of command.params) {
              const kept = (['visibleWhen', 'requiredWhen', 'enabledWhen'] as const).filter(
                (k) => param[k] !== undefined
              );
              if (kept.length > 0) {
                actual[`${command.id}/${param.id}`] = kept;
              }
            }
          }
          expect(actual).toEqual(expected.rules);
        }
        if (expected.consumeReactions) {
          const actual = views.flatMap((v) => (v.linking?.consumes ?? []).map((c) => c.reaction));
          expect(actual.sort()).toEqual([...expected.consumeReactions].sort());
        }
      });
    }
  }
});
