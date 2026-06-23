import { describe, expect, it } from 'vitest';

import { contrastRatio, generateRamp, hexToOklch, oklchToHex, relativeLuminance } from './oklch.js';

const HEX = /^#[0-9a-f]{6}$/;

describe('oklch colour maths', () => {
  it('round-trips a colour through OKLCH within a tiny tolerance', () => {
    for (const hex of ['#3b82f6', '#26c281', '#e8504f', '#6b7785', '#ffffff', '#000000']) {
      const back = oklchToHex(hexToOklch(hex));
      expect(back).toMatch(HEX);
      // Channel error ≤ 2/255 (rounding + gamut binary-search slack).
      for (let i = 1; i < 7; i += 2) {
        const a = parseInt(hex.slice(i, i + 2), 16);
        const b = parseInt(back.slice(i, i + 2), 16);
        expect(Math.abs(a - b)).toBeLessThanOrEqual(2);
      }
    }
  });

  it('gamut-maps an out-of-gamut OKLCH to a valid in-gamut hex (no NaN / no clip artefact)', () => {
    // A wildly over-saturated request (chroma far beyond sRGB) must still yield a valid hex.
    const hex = oklchToHex({ l: 0.6, c: 0.5, h: 0.5 });
    expect(hex).toMatch(HEX);
  });

  it('relativeLuminance is 1 for white and 0 for black; contrast is 21:1 and 1:1', () => {
    expect(relativeLuminance('#ffffff')).toBeCloseTo(1, 5);
    expect(relativeLuminance('#000000')).toBeCloseTo(0, 5);
    expect(contrastRatio('#000000', '#ffffff')).toBeCloseTo(21, 1);
    expect(contrastRatio('#3b82f6', '#3b82f6')).toBeCloseTo(1, 5);
  });

  describe('generateRamp', () => {
    it('produces all 11 named steps as valid hex', () => {
      const ramp = generateRamp('#3b82f6');
      expect(Object.keys(ramp)).toEqual([
        '50',
        '100',
        '200',
        '300',
        '400',
        '500',
        '600',
        '700',
        '800',
        '900',
        '950',
      ]);
      for (const value of Object.values(ramp)) {
        expect(value).toMatch(HEX);
      }
    });

    it('is monotonically darkening from 50 (lightest) to 950 (darkest)', () => {
      const ramp = generateRamp('#3b82f6');
      const lums = Object.values(ramp).map(relativeLuminance);
      for (let i = 1; i < lums.length; i++) {
        expect(lums[i]).toBeLessThan(lums[i - 1] ?? 1);
      }
    });

    it('keeps every step in gamut even for a fully-saturated seed (gamut boundary)', () => {
      // Pure sRGB primaries are at the gamut edge — the historical clip trap.
      for (const seed of ['#0000ff', '#ff0000', '#00ff00']) {
        for (const value of Object.values(generateRamp(seed))) {
          expect(value).toMatch(HEX); // a clipped/NaN channel would fail the strict hex shape
        }
      }
    });

    it('is deterministic (same seed → same ramp)', () => {
      expect(generateRamp('#26c281')).toEqual(generateRamp('#26c281'));
    });
  });
});
