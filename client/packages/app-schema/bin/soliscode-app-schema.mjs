#!/usr/bin/env node
// soliscode-app-schema [--pack <dir>]... --out <file>
//
// The application-definition schema for a deployment: the core view types, the first-party packs this
// release ships, and each operator pack named (a directory holding its pack.json: the pack's root, or
// its built dist/). Refuses, as the UI server's boot does, a declaration that does not parse and two
// packs sharing an id (#277, ADR-0045 §S7). Unlike the boot, it does not require the directory to be
// named by the pack's id, so it accepts a pack's dist/ directly.
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

import { appDefinitionSchema, SchemaInputError } from '../dist/index.js';

// A CLI reading and writing the paths its operator names, and its own bundled catalog: the point of it.
/* eslint-disable security/detect-non-literal-fs-filename */

const usage = () => {
  console.error('usage: soliscode-app-schema [--pack <dir>]... --out <file>');
  process.exit(2);
};
const args = process.argv.slice(2);
const dirs = [];
let out;
for (let i = 0; i < args.length; i++) {
  const value = args[i + 1];
  if (args[i] === '--pack' && value !== undefined) {
    dirs.push(value);
    i++;
  } else if (args[i] === '--out' && value !== undefined) {
    out = value;
    i++;
  } else {
    usage();
  }
}
if (out === undefined) {
  usage();
}
const catalog = JSON.parse(readFileSync(new URL('../dist/catalog.json', import.meta.url), 'utf8'));
const operator = [];
for (const dir of dirs) {
  try {
    operator.push(JSON.parse(readFileSync(join(dir, 'pack.json'), 'utf8')));
  } catch (error) {
    console.error(`soliscode-app-schema: cannot read ${join(dir, 'pack.json')}: ${error.message}`);
    process.exit(1);
  }
}
try {
  const schema = appDefinitionSchema({ ...catalog, packs: [...catalog.packs, ...operator] });
  writeFileSync(out, JSON.stringify(schema, null, 2) + '\n');
} catch (error) {
  if (error instanceof SchemaInputError) {
    console.error(`soliscode-app-schema: ${error.message}`);
    process.exit(1);
  }
  throw error;
}
console.log(
  `soliscode-app-schema: wrote ${out} (core, ${String(catalog.packs.length)} first-party, ${String(operator.length)} operator pack(s))`
);
