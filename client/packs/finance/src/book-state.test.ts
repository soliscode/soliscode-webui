import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { bookState } from './book-state.js';

interface Case {
  readonly name: string;
  readonly total: number;
  readonly rows: readonly Record<string, SlotValue>[];
  readonly expect: 'empty' | 'select' | 'book';
}

const VECTOR = join(
  import.meta.dirname,
  '..',
  '..',
  '..',
  '..',
  'metadata',
  'vectors',
  'packs',
  'finance-book-state.json'
);
const cases = (JSON.parse(readFileSync(VECTOR, 'utf8')) as { cases: Case[] }).cases;

/** A SlotRow over a plain object, numbers as the shell gives them (num parses a decimal string). */
function slotRow(key: string, fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key,
    get: (slot) => fields[slot],
    num: (slot) => {
      const v = fields[slot];
      const n = typeof v === 'number' ? v : typeof v === 'string' ? Number(v) : NaN;
      return Number.isFinite(n) ? n : undefined;
    },
    time: () => undefined,
  };
}

describe('the shared book draw rule (metadata/vectors/packs/finance-book-state.json)', () => {
  it('has cases for every verdict', () => {
    expect(new Set(cases.map((c) => c.expect))).toEqual(new Set(['empty', 'select', 'book']));
  });

  it.each(cases.map((c) => [c.name, c] as const))('%s', (_name, c) => {
    const rows = c.rows.map((fields, i) => slotRow(`r${String(i)}`, fields));
    expect(bookState(rows, c.total).kind).toBe(c.expect);
  });

  it('names the symbol it draws', () => {
    const rows = [
      slotRow('a', { symbol: 'X', askSize: 1 }),
      slotRow('b', { symbol: 'X', bidSize: '2.5' }),
    ];
    expect(bookState(rows, 2)).toEqual({ kind: 'book', symbol: 'X' });
  });
});
