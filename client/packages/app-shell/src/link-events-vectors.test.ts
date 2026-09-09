/**
 * The TS half of ADR-0032's reserved-context-namespace contract (#176 slice 1): every case in
 * `metadata/vectors/link-events/` is fed to {@link parseAppModel}, asserting the shared `client`
 * expectation. The Java `LinkEventsVectorTest` runs the SAME cases against their `server`
 * expectation — neither side may drift from the corpus.
 *
 * The two halves pin DIFFERENT contracts, deliberately, which is the reason this is a fixture and
 * not two independent tests. The server REJECTS a `chrome.`-prefixed `contextTypes[]` entry at
 * publish. The client has no publish step and historically accepted any non-empty type, so its half
 * is a DROP from the interpreted model — the narrower contract, and the one that still holds for a
 * document written before the server gate existed, or one that reached a client by a path that never
 * published. CLAUDE.md permits exactly this asymmetry; what it forbids is forking the logic.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { parseAppModel } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/link-events'
);

interface LinkEventCase {
  name: string;
  comment?: string;
  metadata: Record<string, unknown>;
  client?: {
    /** Every `emits` type surviving interpretation, across all panels and views. */
    emitTypes?: string[];
    /** Every `consumes` type surviving interpretation. */
    consumeTypes?: string[];
  };
}

/** Walk a panel's layout tree and collect the linking types the interpreter kept. */
function typesOf(model: ReturnType<typeof parseAppModel>): {
  emitTypes: string[];
  consumeTypes: string[];
} {
  const emitTypes: string[] = [];
  const consumeTypes: string[] = [];
  const walk = (node: unknown): void => {
    if (typeof node !== 'object' || node === null) {
      return;
    }
    const record = node as Record<string, unknown>;
    const view = record['view'] as
      | { linking?: { emits?: { type: string }[]; consumes?: { type: string }[] } }
      | undefined;
    if (view?.linking) {
      emitTypes.push(...(view.linking.emits ?? []).map((e) => e.type));
      consumeTypes.push(...(view.linking.consumes ?? []).map((c) => c.type));
    }
    for (const value of Object.values(record)) {
      if (Array.isArray(value)) {
        value.forEach(walk);
      } else if (typeof value === 'object' && value !== null) {
        walk(value);
      }
    }
  };
  for (const panel of model.panels.values()) {
    walk(panel.layout);
  }
  return { emitTypes, consumeTypes };
}

describe('link-events vectors — the `chrome.` context namespace is reserved (ADR-0032)', () => {
  const files = readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'));

  it('the corpus is present and non-empty', () => {
    // A vector suite that silently finds no files is the "check that cannot fail" shape: every
    // per-case assertion below would vacuously pass.
    expect(files.length).toBeGreaterThan(0);
  });

  for (const file of files) {
    const corpus = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as {
      cases: LinkEventCase[];
    };
    expect(corpus.cases.length).toBeGreaterThan(0);

    for (const testCase of corpus.cases) {
      const expected = testCase.client;
      if (!expected) {
        continue;
      }
      it(`${file}: ${testCase.name}`, () => {
        const model = parseAppModel(JSON.stringify(testCase.metadata));
        const actual = typesOf(model);
        if (expected.emitTypes) {
          expect(actual.emitTypes.sort()).toEqual([...expected.emitTypes].sort());
        }
        if (expected.consumeTypes) {
          expect(actual.consumeTypes.sort()).toEqual([...expected.consumeTypes].sort());
        }
      });
    }
  }
});
