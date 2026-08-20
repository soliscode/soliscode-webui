/**
 * The icon fail-safe (ADR-0026, #141).
 *
 * `asset-ref.vectors.test.ts` pins the RULE against the Java validator; this pins that `resolveIcon`
 * actually APPLIES it. That split is the point — a validated predicate with no call site is a green
 * unit test over a sink nobody guards.
 */
import { render } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { resolveIcon } from './icon-registry.js';

const imgSrc = (ref: Parameters<typeof resolveIcon>[0]): string | null => {
  const el = resolveIcon(ref);
  if (el === undefined) {
    return null;
  }
  const { container } = render(el);
  return container.querySelector('img')?.getAttribute('src') ?? null;
};

describe('resolveIcon: a safe asset ref renders as an image', () => {
  it.each(['icons/x.svg', '/icons/x.svg', './icons/x.svg', '../icons/x.svg'])(
    'renders %s',
    (asset: string) => {
      expect(imgSrc({ asset })).toBe(asset);
    }
  );
});

describe('resolveIcon: an unsafe asset ref never reaches <img src>', () => {
  // One per class of the rule, so a regression says WHICH property broke.
  it.each([
    ['cross-origin', 'https://evil.example/px.gif'],
    ['protocol-relative', '//evil.example/px.gif'],
    ['javascript scheme', 'javascript:alert(1)'],
    ['data url', 'data:image/svg+xml,<svg/>'],
    ['backslash authority', '\\\\evil.example/px.gif'],
    ['tab-smuggled protocol-relative', '/\t/evil.example/px.gif'],
    ['empty', ''],
  ])('drops %s', (_why: string, asset: string) => {
    expect(imgSrc({ asset })).toBeNull();
  });

  it('falls back to the glyph rather than to nothing', () => {
    // The registry's existing "you referenced an icon that does not exist" signal. Returning
    // undefined would silently show text instead, which is the harder failure to notice.
    const el = resolveIcon({ asset: 'https://evil.example/px.gif' });
    expect(el).toBeDefined();
    const { container } = render(el as React.ReactElement);
    expect(container.querySelector('svg')).not.toBeNull();
    expect(container.querySelector('img')).toBeNull();
  });
});

describe('resolveIcon: the existing contract is unchanged', () => {
  it('a registered token still resolves to its glyph', () => {
    const { container } = render(resolveIcon('table') as React.ReactElement);
    expect(container.querySelector('svg')).not.toBeNull();
  });

  it('an absent ref still resolves to nothing, so the affordance shows text', () => {
    expect(resolveIcon(undefined)).toBeUndefined();
  });
});
