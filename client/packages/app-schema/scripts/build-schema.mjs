// The build's last step (#277): read the catalog from the REPO once (src/catalog.ts), embed it in dist/
// for the installed CLI, and write the release's app-definition.schema.json from it. Its inputs outside
// this package are Turbo build inputs (turbo.json), so editing a pack.json rebuilds the schema.
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';

import { readCatalog } from '../dist/catalog.js';
import { appDefinitionSchema } from '../dist/index.js';

const dist = join(import.meta.dirname, '..', 'dist');
const { coreConsumedSettings, packs } = readCatalog(
  join(import.meta.dirname, '..', '..', '..', '..')
);
const catalog = { coreConsumedSettings, packs };
writeFileSync(join(dist, 'catalog.json'), JSON.stringify(catalog, null, 2) + '\n');
writeFileSync(
  join(dist, 'app-definition.schema.json'),
  JSON.stringify(appDefinitionSchema(catalog), null, 2) + '\n'
);
console.log(`app-definition.schema.json: core + ${String(packs.length)} first-party pack(s)`);
