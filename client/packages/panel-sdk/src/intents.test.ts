import { describe, expect, it } from 'vitest';

import type { IntentParamDeclaration } from './declaration.js';
import { intentParamsProblem } from './intents.js';

const PARAMS: IntentParamDeclaration[] = [
  { id: 'symbol', type: 'string' },
  { id: 'price', type: 'decimal' },
  { id: 'count', type: 'integer' },
  { id: 'on', type: 'boolean' },
];
const GOOD = { symbol: 'SYM', price: '101.25', count: 3, on: true };

describe('intentParamsProblem (ADR-0048 D3 step 2)', () => {
  it('accepts exactly the declared params, each of its type', () => {
    expect(intentParamsProblem(PARAMS, GOOD)).toBeUndefined();
    expect(intentParamsProblem(PARAMS, { ...GOOD, price: '-0.5' })).toBeUndefined();
    expect(intentParamsProblem([], {})).toBeUndefined();
  });

  it('refuses a missing or an extra param', () => {
    const missing: Record<string, string | number | boolean> = { ...GOOD };
    delete missing['price'];
    expect(intentParamsProblem(PARAMS, missing)).toBe("'price' is missing");
    expect(intentParamsProblem(PARAMS, { ...GOOD, side: 'BUY' })).toBe(
      "'side' is not a param of this intent"
    );
  });

  it('refuses an inherited param: own properties only', () => {
    const inherited = Object.create({ price: '1' }) as Record<string, string | number | boolean>;
    Object.assign(inherited, { symbol: 'S', count: 1, on: false });
    expect(intentParamsProblem(PARAMS, inherited)).toBe("'price' is missing");
  });

  it.each([
    ['price', 101.25],
    ['price', '1e3'],
    ['price', '1.'],
    ['price', '.5'],
    ['price', ' 1'],
    ['price', `1${'0'.repeat(64)}`],
    ['count', 1.5],
    ['count', 2 ** 53],
    ['count', '3'],
    ['on', 'true'],
    ['symbol', 7],
    ['price', '-'],
    ['price', '1.2.3'],
    ['price', '+1'],
  ])('refuses %s = %j', (key, value) => {
    expect(intentParamsProblem(PARAMS, { ...GOOD, [key]: value })).toMatch(
      new RegExp(`^'${key}' must be`)
    );
  });

  it('accepts a decimal of exactly 64 characters', () => {
    expect(intentParamsProblem(PARAMS, { ...GOOD, price: '1'.repeat(64) })).toBeUndefined();
  });

  it('refuses params that are not an object', () => {
    expect(intentParamsProblem(PARAMS, null as never)).toBe('params must be an object');
    expect(intentParamsProblem(PARAMS, [] as never)).toBe('params must be an object');
  });
});
