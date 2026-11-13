import { describe, expect, it } from 'vitest';

import { formatRowNote } from './chart-row-note.js';

describe('formatRowNote (charts.md T30, #280)', () => {
  it('states a subset of the rows', () => {
    expect(formatRowNote({ kind: 'points', shown: 1000, total: 4210, notDrawn: 0 }, 'en-US')).toBe(
      '1,000 of 4,210 rows'
    );
  });

  it('states what was not drawn, in the type’s own unit', () => {
    expect(formatRowNote({ kind: 'points', shown: 5, total: 5, notDrawn: 3 }, 'en-US')).toBe(
      '3 points not drawn'
    );
    expect(formatRowNote({ kind: 'values', shown: 5, total: 5, notDrawn: 1 }, 'en-US')).toBe(
      '1 value not counted'
    );
    expect(formatRowNote({ kind: 'rows', shown: 5, total: 5, notDrawn: 2 }, 'en-US')).toBe(
      '2 rows not drawn'
    );
    expect(formatRowNote({ kind: 'rows', shown: 5, total: 5, notDrawn: 1 }, 'en-US')).toBe(
      '1 row not drawn'
    );
  });

  it('joins both', () => {
    expect(formatRowNote({ kind: 'values', shown: 10, total: 12, notDrawn: 2 }, 'en-US')).toBe(
      '10 of 12 rows · 2 values not counted'
    );
  });
});
