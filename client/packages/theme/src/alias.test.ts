import { describe, expect, it } from 'vitest';

import { aliasColorTheme } from './alias.js';
import type { ColorThemeDefinition } from './tokens.js';

describe('aliasColorTheme', () => {
  it('migrates pre-ADR-0020 token keys + var() refs to the new anchors', () => {
    const old: ColorThemeDefinition = {
      id: 'legacy',
      kind: 'color',
      mode: 'light',
      provenance: 'user',
      tokens: {
        semantic: {
          '--sc-color-bg': '#ffffff',
          '--sc-color-text-muted': '#888888',
          '--sc-color-positive': '#00aa00',
          '--sc-sev-error': '#cc0000',
        },
        component: {
          '--sc-grid-up': 'var(--sc-color-positive)', // ref to an old name → rewritten
        },
      },
    };
    const migrated = aliasColorTheme(old);
    expect(migrated.tokens.semantic).toEqual({
      '--sc-color-bg-base': '#ffffff',
      '--sc-color-text-secondary': '#888888',
      '--sc-color-success': '#00aa00',
      '--sc-color-error': '#cc0000',
    });
    expect(migrated.tokens.component?.['--sc-grid-up']).toBe('var(--sc-color-success)');
    // Identity is preserved.
    expect(migrated.id).toBe('legacy');
    expect(migrated.mode).toBe('light');
  });

  it('is a no-op for a theme already on the new vocabulary', () => {
    const current: ColorThemeDefinition = {
      id: 'new',
      kind: 'color',
      mode: 'dark',
      provenance: 'user',
      tokens: {
        semantic: { '--sc-color-bg-base': '#141414' },
        component: { '--sc-up': 'var(--sc-color-success)' },
      },
    };
    const out = aliasColorTheme(current);
    expect(out.tokens.semantic).toEqual({ '--sc-color-bg-base': '#141414' });
    expect(out.tokens.component).toEqual({ '--sc-up': 'var(--sc-color-success)' });
  });
});
