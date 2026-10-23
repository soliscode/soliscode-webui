/**
 * The catalog the release's schema is built from (#277), read from the REPO: the build embeds it in
 * dist/catalog.json for the installed CLI, and the tests read it the same way. Node-only and not a
 * package export.
 *   - first-party packs: client/packs/<dir>/pack.json, the glob the server's classpath copy uses
 *     (server/webui-monolith-app/pom.xml), so the two sets cannot differ;
 *   - core view types and the settings each consumes: metadata/vectors/view-types/consumed-settings.json.
 */
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

import type { SchemaInputs } from './generate.js';

export function readCatalog(repo: string): SchemaInputs & { readonly packDirs: readonly string[] } {
  const packsDir = join(repo, 'client', 'packs');
  /* eslint-disable security/detect-non-literal-fs-filename -- build- and test-time reads of the repo's
     own pack declarations and fixture, under a root the caller names: never page code, never input */
  const packDirs = readdirSync(packsDir)
    .filter((d) => existsSync(join(packsDir, d, 'pack.json')))
    .sort();
  const packs = packDirs.map(
    (d) => JSON.parse(readFileSync(join(packsDir, d, 'pack.json'), 'utf8')) as unknown
  );
  const fixture = JSON.parse(
    readFileSync(join(repo, 'metadata', 'vectors', 'view-types', 'consumed-settings.json'), 'utf8')
  ) as { consumedSettings: Record<string, string[]> };
  /* eslint-enable security/detect-non-literal-fs-filename */
  return { coreConsumedSettings: fixture.consumedSettings, packs, packDirs };
}
