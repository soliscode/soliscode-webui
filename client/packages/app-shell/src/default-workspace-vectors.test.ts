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
import { inertReasonFor } from './link-candidates.js';
import { panelConsumeTypes, panelEmitTypes } from './panel-link-types.js';

interface Case {
  readonly name: string;
  readonly metadata: Record<string, unknown>;
  readonly client: {
    readonly defaultWorkspace: { panels: string[]; links: Record<string, string[]> } | null;
    readonly eventLog: boolean;
  };
  readonly inertLinks: readonly (readonly [string, string])[];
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
      // The server refuses exactly the links the LINK PICKER would call inert (ADR-0049 D1): computed
      // here with the shell's own helpers, so the two halves agree on every case written.
      const inert: [string, string][] = [];
      const firstRun = new Set(model.defaultWorkspace?.panels ?? []);
      // Past FirstRun.MAX_PANELS (16) the document is refused for the cap and Java judges no pair (#315).
      const judged = firstRun.size <= 16;
      for (const [sink, sources] of Object.entries(
        judged ? (model.defaultWorkspace?.links ?? {}) : {}
      )) {
        const sinkPanel = firstRun.has(sink) ? model.panels.get(sink) : undefined;
        for (const source of new Set(sources)) {
          // Only pairs Java judges too: both in the first run (FirstRun refuses the rest otherwise).
          const sourcePanel = firstRun.has(source) ? model.panels.get(source) : undefined;
          if (sinkPanel === undefined || sourcePanel === undefined || source === sink) {
            continue; // refused for another reason (or not a panel): not the usefulness rule's case
          }
          if (
            inertReasonFor(panelEmitTypes(sourcePanel), panelConsumeTypes(sinkPanel)) !== undefined
          ) {
            inert.push([sink, source]);
          }
        }
      }
      expect(inert).toEqual(c.inertLinks);
    });
  }
});
