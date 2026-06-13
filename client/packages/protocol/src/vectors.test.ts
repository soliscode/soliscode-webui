/**
 * Shared codec vector runner — the TS half of the cross-language contract
 * (modules/protocol.md §Shared test-vector suite). The JUnit runner in
 * webui-protocol executes the same files; neither codec may drift.
 *
 * Pinning: run `PIN_VECTORS=1 pnpm vitest run` once after adding a proto vector
 * to fill its bytesB64 from this codec; the Java runner then proves byte equality.
 */
import { readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { decodeJson, decodeProto, encodeJson, encodeProto, type SwpFrame } from './codec.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../protocol/swp/vectors/codec'
);

interface Vector {
  name: string;
  encoding: 'proto' | 'json';
  frame: Record<string, unknown>;
  bytesB64?: string;
  json?: string;
  /** For forward-compat vectors: json carries unknown fields (ignored on decode);
   *  re-encoding must produce this canonical text instead of json. */
  decodedJson?: string;
}

interface VectorFile {
  description: string;
  vectors: Vector[];
}

// The vector `frame` description IS the canonical JSON envelope — decodeJson is the loader.
function loadFrame(v: Vector): SwpFrame {
  return decodeJson(JSON.stringify(v.frame));
}

const pinning = process.env['PIN_VECTORS'] === '1';

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const path = join(VECTOR_DIR, file);
  const doc = JSON.parse(readFileSync(path, 'utf8')) as VectorFile;

  if (pinning) {
    for (const v of doc.vectors) {
      if (v.encoding === 'proto') {
        v.bytesB64 = Buffer.from(encodeProto(loadFrame(v))).toString('base64');
      }
    }
    writeFileSync(path, `${JSON.stringify(doc, null, 2)}\n`);
  }

  describe(`vectors: ${file}`, () => {
    for (const v of doc.vectors) {
      if (v.encoding === 'proto') {
        it(`${v.name}: encodes to pinned bytes`, () => {
          expect(v.bytesB64, 'bytesB64 missing — run PIN_VECTORS=1 once').toBeTruthy();
          const actual = Buffer.from(encodeProto(loadFrame(v))).toString('base64');
          expect(actual).toBe(v.bytesB64);
        });
        it(`${v.name}: decodes pinned bytes back to the frame`, () => {
          const decoded = decodeProto(Buffer.from(v.bytesB64 ?? '', 'base64'));
          expect(encodeJson(decoded)).toBe(encodeJson(loadFrame(v)));
        });
      } else {
        const canonical = v.decodedJson ?? v.json;
        it(`${v.name}: encodes to canonical JSON`, () => {
          expect(encodeJson(loadFrame(v))).toBe(canonical);
        });
        it(`${v.name}: decodes JSON back to the canonical frame`, () => {
          const decoded = decodeJson(v.json ?? '');
          expect(encodeJson(decoded)).toBe(canonical);
        });
      }
    }
  });
}
