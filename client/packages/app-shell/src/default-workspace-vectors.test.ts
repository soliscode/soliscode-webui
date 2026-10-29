/**
 * The TS half of ADR-0049 (#282): the SAME `metadata/vectors/default-workspace/cases.json` the server's
 * `DefaultWorkspaceVectorTest` validates. The client is lenient (ADR-0015): this pins what the
 * interpreter KEEPS, including below 1.24, where both keys are ignored.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { parseAppModel } from './interpreter.js';

interface Case {
  readonly name: string;
  readonly metadata: Record<string, unknown>;
  readonly client: {
    readonly defaultWorkspace: { panels: string[]; links: Record<string, string[]> } | null;
    readonly eventLog: boolean;
  };
}

const FILE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/default-workspace/cases.json'
);
const { cases } = JSON.parse(readFileSync(FILE, 'utf8')) as { cases: Case[] };

describe('defaultWorkspace and chrome.eventLog vectors (shared with Java)', () => {
  it('is populated', () => {
    expect(cases.length).toBeGreaterThanOrEqual(25);
  });
  for (const c of cases) {
    it(c.name, () => {
      const model = parseAppModel(JSON.stringify(c.metadata));
      expect(model.defaultWorkspace ?? null).toEqual(c.client.defaultWorkspace);
      expect(model.eventLog).toBe(c.client.eventLog);
    });
  }
});
