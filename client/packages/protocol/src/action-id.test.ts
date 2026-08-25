import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { formatActionId, parseActionId, type ActionIdScope } from './action-id.js';

const VECTOR_FILE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../protocol/swp/vectors/action-id/ids.json'
);

interface Vectors {
  cases: {
    name: string;
    id: string;
    parsed: { kind: string; panelId: string; viewId: string; name: string } | null;
  }[];
  unformattable: {
    name: string;
    kind: string;
    panelId: string;
    viewId: string;
    actionName: string;
  }[];
}

const vectors = JSON.parse(readFileSync(VECTOR_FILE, 'utf8')) as Vectors;

/** The vector's flat shape → this side's discriminated union. */
function scopeOf(kind: string, panelId: string, viewId: string): ActionIdScope {
  switch (kind) {
    case 'global':
      return { kind: 'global' };
    case 'panel':
      return { kind: 'panel', panelId };
    case 'view':
      return { kind: 'view', panelId, viewId };
    default:
      return { kind: 'row', panelId, viewId };
  }
}

describe('scope-qualified action id (ADR-0029 §7, shared vectors)', () => {
  for (const c of vectors.cases) {
    it(`${c.name}: ${c.id || '(empty)'}`, () => {
      const parsed = parseActionId(c.id);
      if (c.parsed === null) {
        expect(parsed).toBeUndefined();
        return;
      }
      expect(parsed?.name).toBe(c.parsed.name);
      expect(parsed?.scope.kind).toBe(c.parsed.kind);
      expect(parsed?.scope).toEqual(scopeOf(c.parsed.kind, c.parsed.panelId, c.parsed.viewId));
      // ROUND TRIP: an id that parses must format back to itself. Testing only one direction lets
      // the pair drift while both halves keep passing.
      expect(formatActionId(parsed?.scope ?? { kind: 'global' }, c.parsed.name)).toBe(c.id);
    });
  }

  for (const c of vectors.unformattable) {
    it(`refuses to format: ${c.name}`, () => {
      // Refusing is deliberate. An id that cannot be spelled unambiguously would parse back as
      // something else — and an action invoked by mistake is worse than a feature unavailable.
      expect(formatActionId(scopeOf(c.kind, c.panelId, c.viewId), c.actionName)).toBeUndefined();
    });
  }

  it('a VIEW and a ROW action with the same ids and name are different ids', () => {
    // The whole reason the scope KIND is in the syntax, and the reason the ADR's earlier sample
    // (`panel.blotter/view0/cancel-order`) was superseded — it cannot tell these apart.
    const view = formatActionId({ kind: 'view', panelId: 'p', viewId: 'v' }, 'a');
    const row = formatActionId({ kind: 'row', panelId: 'p', viewId: 'v' }, 'a');
    expect(view).not.toBe(row);
    expect(parseActionId(view ?? '')?.scope.kind).toBe('view');
    expect(parseActionId(row ?? '')?.scope.kind).toBe('row');
  });
});
