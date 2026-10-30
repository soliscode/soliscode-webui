/**
 * The TS half of ADR-0050's `onUnlink` rules (#314): every case in `metadata/vectors/link-unlink/` is
 * fed to {@link parseAppModel}, asserting its `client` expectation — the effective `onUnlink` of every
 * consume rule the model keeps, in document order. The Java `LinkUnlinkVectorTest` runs the SAME cases
 * against their `server` expectation.
 *
 * The halves pin different contracts on purpose: publish refuses a misplaced or over-limit `keep`; the
 * client reads anything but an accepted `keep` as `clear`, and leaves the count limits to publish (its
 * writer's bounds decide what persists, ADR-0050 D3).
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { parseAppModel, type LayoutNode, type ViewModel } from './interpreter.js';

const FILE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/link-unlink/cases.json'
);

interface UnlinkCase {
  name: string;
  metadata: Record<string, unknown>;
  client?: { onUnlink: Array<'keep' | 'clear'> };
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

describe('link-unlink vectors — the client half of ADR-0050', () => {
  const corpus = JSON.parse(readFileSync(FILE, 'utf8')) as { cases: UnlinkCase[] };

  it('the corpus is present and non-empty', () => {
    // A corpus that silently finds nothing is the "check that cannot fail" shape.
    expect(corpus.cases.length).toBeGreaterThan(0);
  });

  for (const testCase of corpus.cases) {
    const expected = testCase.client;
    if (!expected) {
      continue; // a server-only case; the Java half asserts it
    }
    it(testCase.name, () => {
      const model = parseAppModel(JSON.stringify(testCase.metadata));
      const views: ViewModel[] = [];
      for (const panel of model.panels.values()) {
        viewsOf(panel.layout, views);
      }
      const actual = views.flatMap((v) =>
        (v.linking?.consumes ?? []).map((c) => c.onUnlink ?? 'clear')
      );
      expect(actual).toEqual(expected.onUnlink);
    });
  }
});
