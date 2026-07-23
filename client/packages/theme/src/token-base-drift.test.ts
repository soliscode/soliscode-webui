import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { TOKEN_ALIASES } from './alias.js';
import { DENSITY_NORMAL, THEME_DARK, THEME_LIGHT } from './built-in-themes.js';
import { mergeTokens } from './resolve.js';

// The server MetadataValidator (Java) can't import the TS built-ins, so it reads a checked-in JSON copy of
// the raw merged token base to overlay app themes onto and detect token-reference cycles + unresolved refs
// (#88). This test is the cross-language drift guard: the resource MUST equal what the TS source computes,
// so the server validates against the same base the client resolves against. Regenerate the resource (see
// its `description`) whenever built-in-themes.ts changes and this fails.
const RESOURCE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../server/webui-metadata/src/main/resources/theme/token-base-v1.json'
);

describe('theme token-base resource drift (#88)', () => {
  const doc = JSON.parse(readFileSync(RESOURCE, 'utf8')) as {
    aliases: Record<string, string>;
    light: Record<string, string>;
    dark: Record<string, string>;
  };

  it('light base matches mergeTokens(THEME_LIGHT, DENSITY_NORMAL) exactly', () => {
    expect(doc.light).toEqual(mergeTokens(THEME_LIGHT, DENSITY_NORMAL));
  });

  it('dark base matches mergeTokens(THEME_DARK, DENSITY_NORMAL) exactly', () => {
    expect(doc.dark).toEqual(mergeTokens(THEME_DARK, DENSITY_NORMAL));
  });

  it('alias map matches TOKEN_ALIASES exactly (the server aliases app themes the same way)', () => {
    expect(doc.aliases).toEqual({ ...TOKEN_ALIASES });
  });
});
