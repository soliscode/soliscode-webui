import { describe, expect, it } from 'vitest';

import { createToastPolicy } from './toast-policy.js';

describe('toast policy (rate-limit + overflow grouping)', () => {
  it('shows up to the visible cap in a burst and counts the rest as overflow', () => {
    const policy = createToastPolicy({ capacity: 5, windowMs: 10_000, maxVisible: 4 });
    const outcomes = Array.from({ length: 10 }, () => policy.admit('info', 0));
    expect(outcomes.filter((o) => o === 'show')).toHaveLength(4); // maxVisible binds before the 5 tokens
    expect(outcomes.filter((o) => o === 'overflow')).toHaveLength(6);
    expect(policy.overflowCount()).toBe(6);
  });

  it('is rate-limited by the token bucket even when slots are free', () => {
    const policy = createToastPolicy({ capacity: 2, windowMs: 10_000, maxVisible: 100 });
    expect(policy.admit('info', 0)).toBe('show');
    expect(policy.admit('info', 0)).toBe('show');
    expect(policy.admit('info', 0)).toBe('overflow'); // bucket empty
    expect(policy.overflowCount()).toBe(1);
  });

  it('frees a visible slot on release and refills tokens over time', () => {
    const policy = createToastPolicy({ capacity: 5, windowMs: 10_000, maxVisible: 4 });
    for (let i = 0; i < 4; i += 1) {
      policy.admit('info', 0); // 4 visible, 1 token left
    }
    expect(policy.admit('info', 0)).toBe('overflow'); // visible cap
    policy.release('info'); // 3 visible
    // +4s at 0.5 tokens/s → +2 tokens; a slot is free → shows
    expect(policy.admit('info', 4000)).toBe('show');
  });

  it('lets critical bypass the bucket but caps at 3 simultaneous', () => {
    const policy = createToastPolicy({ capacity: 1, maxVisible: 1, maxCriticalVisible: 3 });
    expect(policy.admit('info', 0)).toBe('show'); // consumes the only token + slot
    expect(policy.admit('info', 0)).toBe('overflow'); // bucket + slot exhausted
    expect(policy.admit('critical', 0)).toBe('show'); // bypass
    expect(policy.admit('critical', 0)).toBe('show');
    expect(policy.admit('critical', 0)).toBe('show'); // 3rd
    expect(policy.admit('critical', 0)).toBe('overflow'); // beyond 3 simultaneous
    policy.release('critical');
    expect(policy.admit('critical', 0)).toBe('show'); // a slot freed
  });

  it('reset clears the overflow count (panel opened)', () => {
    const policy = createToastPolicy({ capacity: 1, windowMs: 10_000, maxVisible: 1 });
    policy.admit('info', 0);
    policy.admit('info', 0); // overflow
    expect(policy.overflowCount()).toBe(1);
    policy.reset();
    expect(policy.overflowCount()).toBe(0);
  });

  it('falls back to defaults for non-finite options (bounded)', () => {
    const policy = createToastPolicy({
      capacity: Number.NaN,
      maxVisible: Number.POSITIVE_INFINITY,
    });
    // capacity→5, maxVisible→4: a 10-burst shows 4
    const shown = Array.from({ length: 10 }, () => policy.admit('info', 0)).filter(
      (o) => o === 'show'
    );
    expect(shown).toHaveLength(4);
  });
});
