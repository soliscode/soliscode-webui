/**
 * The cross-language asset-ref drift fixture (ADR-0026, #141). The SAME
 * `metadata/vectors/assets/asset-refs.json` that Java's `AssetRefVectorTest` runs is read here, so the
 * publish gate and this client fail-safe cannot drift into two rules (#138).
 *
 * The contract is **accept/reject parity only** — error wording is not pinned, so diagnostics can
 * improve on either side independently. Same split as the expr vectors.
 *
 * The fixture is stored pure-ASCII on purpose: it is a fixture about exact codepoints, and a literal
 * U+00A0 or U+FEFF in a file is invisible to a reviewer where an escape is not. (This comment
 * originally made that point by containing a literal NBSP, and `no-irregular-whitespace` caught
 * it — which is the rule working, and a fair illustration of why the fixture is escaped.)
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { isSafeAssetRef } from './asset-ref.js';

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/assets/asset-refs.json'
);

interface RefCase {
  name: string;
  ref: string;
  accept: boolean;
  why: string;
}

const doc = JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: RefCase[] };

describe('asset-ref vectors (shared with the Java MetadataValidator)', () => {
  // A vector runner that silently runs zero cases is the classic green-but-dead gate.
  it('the fixture is actually populated', () => {
    expect(doc.cases.length).toBeGreaterThanOrEqual(30);
    expect(doc.cases.some((c) => c.accept)).toBe(true);
    expect(doc.cases.some((c) => !c.accept)).toBe(true);
  });

  for (const c of doc.cases) {
    it(`${c.accept ? 'accepts' : 'rejects'}: ${c.name}`, () => {
      expect(isSafeAssetRef(c.ref), c.why).toBe(c.accept);
    });
  }
});

describe('the rejected set is a codepoint range, not "whitespace"', () => {
  const pathContaining = (cp: number): string => `/icons/${String.fromCodePoint(cp)}x.svg`;

  // JS `/\s/` matches every one of these and Java's `\s` matches none, so an implementation that
  // reaches for a whitespace predicate produces two different rules. They resolve same-origin in a
  // browser, so they are path characters: accepted, on both sides.
  it.each([0x00a0, 0x2028, 0x2029, 0xfeff, 0x3000, 0x2003])(
    'U+%s is a path character',
    (cp: number) => {
      expect(
        /\s/.test(String.fromCodePoint(cp)),
        'precondition: JS treats this as whitespace'
      ).toBe(true);
      expect(isSafeAssetRef(pathContaining(cp))).toBe(true);
    }
  );

  // The entire rejected range, exhaustively — it is small enough to simply prove.
  it('every codepoint in U+0000-U+0020 and U+007F is rejected', () => {
    for (let cp = 0x0000; cp <= 0x0020; cp++) {
      expect(isSafeAssetRef(pathContaining(cp)), `U+${cp.toString(16)}`).toBe(false);
    }
    expect(isSafeAssetRef(pathContaining(0x7f))).toBe(false);
  });

  it('the boundary is exact', () => {
    expect(isSafeAssetRef(pathContaining(0x21))).toBe(true);
    expect(isSafeAssetRef(pathContaining(0x7e))).toBe(true);
    expect(isSafeAssetRef(pathContaining(0x80))).toBe(true);
  });
});

describe('the property the rule exists for', () => {
  // The fixture pins named cases; this pins the INVARIANT over a generated corpus, so a ref nobody
  // thought to write down still cannot escape the origin. This is the check that would have caught
  // the #140 Host validator two rounds earlier.
  const BASE = 'https://app.example.test/ui/page';
  const ORIGIN = 'https://app.example.test';

  it('no accepted ref resolves cross-origin', () => {
    const schemes = ['', 'https:', 'HTTPS:', 'javascript:', 'data:', 'blob:', 'foo:'];
    const prefixes = ['', '/', '//', '///', './', '../', '\\', '/\\', '\\/', ' ', '\t', '\n', '\r'];
    const bodies = ['icons/x.svg', 'evil.com/x.svg', 'a:b', '%2f%2fevil.com', 'x?q=1'];

    let checked = 0;
    for (const s of schemes) {
      for (const p of prefixes) {
        for (const b of bodies) {
          const ref = s + p + b;
          if (!isSafeAssetRef(ref)) {
            continue;
          }
          expect(
            new URL(ref, BASE).origin,
            `accepted but escapes the origin: ${JSON.stringify(ref)}`
          ).toBe(ORIGIN);
          checked++;
        }
      }
    }
    // Guard against the corpus accepting nothing, which would make the assertion vacuous.
    expect(checked).toBeGreaterThan(0);
  });
});
