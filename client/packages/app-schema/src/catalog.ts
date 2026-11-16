/**
 * The catalog the release's schema is built from (#277), read from the REPO: the build embeds it in
 * dist/catalog.json for the installed CLI, and the tests read it the same way. Node-only and not a
 * package export. It is the CORE view types and the settings each consumes
 * (metadata/vectors/view-types/consumed-settings.json), and the DECLARED core types (core-view-types.json,
 * ADR-0052), and nothing else: no pack is built in, because no
 * pack is installed by default (ADR-0046 D8). A deployment composes its packs with `--pack`.
 */
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import type { SchemaInputs } from './generate.js';

export function readCatalog(
  repo: string
): Pick<SchemaInputs, 'coreConsumedSettings' | 'coreViewTypes'> {
  const dir = join(repo, 'metadata', 'vectors', 'view-types');
  /* eslint-disable security/detect-non-literal-fs-filename -- a build- and test-time read of the repo's
     own fixtures, under a root the caller names: never page code, never input */
  const consumed = JSON.parse(readFileSync(join(dir, 'consumed-settings.json'), 'utf8')) as {
    consumedSettings: Record<string, string[]>;
  };
  const declared = JSON.parse(readFileSync(join(dir, 'core-view-types.json'), 'utf8')) as {
    viewTypes: unknown[];
  };
  /* eslint-enable security/detect-non-literal-fs-filename */
  return { coreConsumedSettings: consumed.consumedSettings, coreViewTypes: declared.viewTypes };
}
