/**
 * The TS half of the panel / layout / view-id cross-language contract (#72, #73): every case in
 * `metadata/vectors/panels/` is fed to {@link interpret}, and the FIRST panel's interpreted layout is
 * walked to assert the shared `client` expectation — the fail-safe result the interpreter produces where
 * the server now REJECTS. The Java `PanelsVectorTest` runs the SAME cases against their `server`
 * expectation; neither side may drift from the corpus.
 *
 * This pins the divergences: a non-string view id the client silently defaults into a COLLIDING
 * positional id, a bad split direction it coerces to `column`, and a bad `size` it passes through (0) or
 * coerces (a string → 1). The server rejects each at publish; the client's coercion stays as defense.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { parseAppModel, type LayoutNode } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/panels'
);

interface PanelCase {
  name: string;
  metadata: Record<string, unknown>;
  client: {
    /** Leaf view ids in depth-first order (shows a defaulted-id collision as a repeated id). */
    viewIds?: string[];
    /** Split directions in depth-first order (a coerced typo shows as `column`). */
    directions?: string[];
    /** Child sizes in depth-first, child order (a passed-through 0 or a coerced string → 1). */
    sizes?: number[];
    /** Catalog presentation (ADR-0022): per panel in document order; icon/description absent = dropped. */
    catalog?: { id: string; icon?: string | { asset: string }; description?: string }[];
    /** Leaf DECLARED titles in depth-first order (#131); `null` encodes undeclared (no caption). */
    viewTitles?: (string | null)[];
    /** Leaf view commands in depth-first order (#287); `null` encodes none (a form shows a placeholder). */
    viewCommands?: (string | null)[];
  };
}

interface VectorFile {
  cases: PanelCase[];
}

interface Walked {
  viewIds: string[];
  directions: string[];
  sizes: number[];
  viewTitles: (string | null)[];
  viewCommands: (string | null)[];
}

function walk(node: LayoutNode, out: Walked): void {
  if (node.kind === 'view') {
    out.viewIds.push(node.view.id);
    // `undefined` (declared nothing, or a blank/non-string the client drops) serializes as null.
    out.viewTitles.push(node.view.title ?? null);
    out.viewCommands.push(node.view.command ?? null);
    return;
  }
  out.directions.push(node.direction);
  for (const child of node.children) {
    out.sizes.push(child.size);
    walk(child.node, out);
  }
}

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const doc = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;

  describe(`panels vectors: ${file}`, () => {
    for (const c of doc.cases) {
      it(c.name, () => {
        const model = parseAppModel(JSON.stringify(c.metadata));
        const panel = [...model.panels.values()][0];
        expect(panel, 'the case must declare at least one panel').toBeDefined();
        const out: Walked = {
          viewIds: [],
          directions: [],
          sizes: [],
          viewTitles: [],
          viewCommands: [],
        };
        if (panel !== undefined) {
          walk(panel.layout, out);
        }
        if (c.client.viewIds !== undefined) {
          expect(out.viewIds, 'viewIds').toEqual(c.client.viewIds);
        }
        if (c.client.directions !== undefined) {
          expect(out.directions, 'directions').toEqual(c.client.directions);
        }
        if (c.client.sizes !== undefined) {
          expect(out.sizes, 'sizes').toEqual(c.client.sizes);
        }
        if (c.client.viewTitles !== undefined) {
          expect(out.viewTitles, 'viewTitles').toEqual(c.client.viewTitles);
        }
        if (c.client.viewCommands !== undefined) {
          expect(out.viewCommands, 'viewCommands').toEqual(c.client.viewCommands);
        }
        if (c.client.catalog !== undefined) {
          expect(
            [...model.panels.values()].map((p) => ({
              id: p.id,
              ...(p.icon !== undefined ? { icon: p.icon } : {}),
              ...(p.description !== undefined ? { description: p.description } : {}),
            })),
            'catalog'
          ).toEqual(c.client.catalog);
        }
      });
    }
  });
}
