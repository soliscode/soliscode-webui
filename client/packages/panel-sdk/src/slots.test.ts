import { describe, expect, it } from 'vitest';

import { slotRow, toNumber } from './slots.js';

describe('slot access', () => {
  const row = {
    key: 'AAPL|1',
    index: 0,
    fields: { t: 1_700_000_000_000_000, px: '101.25', on: true, sym: 'AAPL' },
  };
  const r = slotRow(row, { time: 't', close: 'px', flag: 'on', name: 'sym' });

  it('reads through bind, never by column name', () => {
    expect(r.get('name')).toBe('AAPL');
    expect(r.get('sym')).toBeUndefined();
    expect(r.get('unbound')).toBeUndefined();
  });

  it('parses a decimal string for display; a boolean is not a number', () => {
    expect(r.num('close')).toBe(101.25);
    expect(r.num('flag')).toBeUndefined();
    expect(toNumber('  ')).toBeUndefined();
    expect(toNumber(Number.NaN)).toBeUndefined();
  });

  it('reads a timestamp slot (epoch micros) as a Date', () => {
    expect(r.time('time')?.getTime()).toBe(1_700_000_000_000);
  });
});
