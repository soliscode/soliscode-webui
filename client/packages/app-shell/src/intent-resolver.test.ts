import { describe, expect, it } from 'vitest';

import { createIntentResolver } from './intent-resolver.js';
import type { PanelModel } from './interpreter.js';

const panel = (id: string, title: string, intents: string[]): PanelModel => ({
  id,
  title,
  layout: {
    kind: 'view',
    view: { id: 'view0', type: 'custom', title, columns: [], defaultSort: [] },
  },
  requiredRoles: [],
  intents,
});

describe('createIntentResolver (#69)', () => {
  it('resolves an intent to its handler panels in declaration order', () => {
    const resolver = createIntentResolver([
      panel('panel.a', 'A', ['ViewChart', 'ViewNews']),
      panel('panel.b', 'B', ['ViewChart']),
      panel('panel.c', 'C', []),
    ]);
    expect(resolver.resolve('ViewChart')).toEqual([
      { panelId: 'panel.a', title: 'A' },
      { panelId: 'panel.b', title: 'B' },
    ]);
    expect(resolver.resolve('ViewNews')).toEqual([{ panelId: 'panel.a', title: 'A' }]);
  });

  it('returns an empty list for an intent no panel handles', () => {
    const resolver = createIntentResolver([panel('panel.a', 'A', ['ViewChart'])]);
    expect(resolver.resolve('Nope')).toEqual([]);
  });

  it('counts a panel that lists the same intent twice as one handler', () => {
    const resolver = createIntentResolver([panel('panel.a', 'A', ['ViewChart', 'ViewChart'])]);
    expect(resolver.resolve('ViewChart')).toEqual([{ panelId: 'panel.a', title: 'A' }]);
  });
});
