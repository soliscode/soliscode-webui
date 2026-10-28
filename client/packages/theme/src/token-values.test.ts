import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import { describe, expect, it } from 'vitest';

import {
  MAX_VALUE_LENGTH,
  isTokenName,
  isTokenValue,
  themeTokenError,
  type TokenKind,
} from './token-values.js';

interface Vectors {
  names: { valid: string[]; invalid: string[] };
  color: { valid: string[]; invalid: string[] };
  density: { valid: string[]; invalid: string[] };
  lengthCap: {
    cases: { kind: TokenKind; unit: string; count: number; suffix: string; valid: boolean }[];
  };
  forbidden: { chars: string[] };
}

const vectors = JSON.parse(
  readFileSync(
    join(
      import.meta.dirname,
      '..',
      '..',
      '..',
      '..',
      'metadata',
      'vectors',
      'themes',
      'token-values-v1.json'
    ),
    'utf8'
  )
) as Vectors;

describe('theme token names and values: the shared vectors (#310)', () => {
  it('names', () => {
    for (const name of vectors.names.valid) {
      expect(isTokenName(name), name).toBe(true);
    }
    for (const name of vectors.names.invalid) {
      expect(isTokenName(name), JSON.stringify(name)).toBe(false);
    }
  });

  for (const kind of ['color', 'density'] as const) {
    it(`${kind} values`, () => {
      for (const value of vectors[kind].valid) {
        expect(isTokenValue(kind, value), value).toBe(true);
      }
      for (const value of vectors[kind].invalid) {
        expect(isTokenValue(kind, value), JSON.stringify(value)).toBe(false);
      }
    });
  }

  it('every forbidden character, inserted at the start, middle or end of a valid value, is refused', () => {
    for (const kind of ['color', 'density'] as const) {
      for (const value of vectors[kind].valid.filter((v) => v !== '')) {
        const middle = Math.floor(value.length / 2);
        for (const c of vectors.forbidden.chars) {
          for (const bad of [
            c + value,
            value.slice(0, middle) + c + value.slice(middle),
            value + c,
          ]) {
            expect(isTokenValue(kind, bad), JSON.stringify(bad)).toBe(false);
          }
        }
      }
    }
  });

  it('the length cap', () => {
    expect(MAX_VALUE_LENGTH).toBe(200);
    for (const c of vectors.lengthCap.cases) {
      expect(
        isTokenValue(c.kind, c.unit.repeat(c.count) + c.suffix),
        `${c.unit}×${String(c.count)}`
      ).toBe(c.valid);
    }
  });

  it('no accepted value carries a character that could leave a declaration, rule or attribute', () => {
    const accepted = [...vectors.color.valid, ...vectors.density.valid];
    for (const value of accepted) {
      expect(/[;{}"'<>\\*@:]|url\(/i.test(value), value).toBe(false);
    }
  });

  it('a seed name must be a token-name suffix: it becomes part of the ramp token names', () => {
    const theme = (seeds: Record<string, string>) =>
      ({ id: 't', kind: 'color', mode: 'light', tokens: { ref: { seeds } } }) as const;
    expect(themeTokenError(theme({ brand: '#1677ff' }))).toBeUndefined();
    expect(themeTokenError(theme({ 'x;y': '#1677ff' }))).toMatch(/seed name/);
    expect(themeTokenError(theme({ brand: 'var(--sc-color-primary)' }))).toMatch(/seed brand/);
    expect(themeTokenError(theme({ brand: '' }))).toBeUndefined();
  });
});
