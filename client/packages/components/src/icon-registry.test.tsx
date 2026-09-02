/**
 * The icon fail-safe (ADR-0026, #141).
 *
 * `asset-ref.vectors.test.ts` pins the RULE against the Java validator; this pins that `resolveIcon`
 * actually APPLIES it. That split is the point — a validated predicate with no call site is a green
 * unit test over a sink nobody guards.
 */
import { render } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { iconElement, registerIconPath, resolveIcon } from './icon-registry.js';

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

describe('iconElement — the DOM twin of resolveIcon (grid.md, inline row affordances)', () => {
  it('builds the SAME glyph as the React renderer, from the same path', () => {
    // One source of truth: the built-in set is drawn once, as path data, and each renderer builds from
    // it. Two hand-maintained icon sets would drift on the first addition.
    const { container } = render(<div>{resolveIcon('eye')}</div>);
    const reactPath = container.querySelector('svg path')?.getAttribute('d');
    const domPath = iconElement('eye')?.querySelector('path')?.getAttribute('d');
    expect(domPath).toBeTruthy();
    expect(domPath).toBe(reactPath);
  });

  it('falls back to the placeholder glyph for an unknown name, and to nothing for an absent ref', () => {
    expect(iconElement('nope')?.querySelector('path')).not.toBeNull();
    expect(iconElement(undefined)).toBeUndefined();
  });

  it('renders an asset ref as an img, never as markup', () => {
    const el = iconElement({ asset: 'icons/x.svg' });
    expect(el?.tagName.toLowerCase()).toBe('img');
    expect(el?.getAttribute('src')).toBe('icons/x.svg');
  });

  it('applies the SAME asset-safety rule as the React renderer', () => {
    // Two renderers disagreeing about which refs are safe is a hole in whichever is laxer — so an
    // unsafe ref degrades to the glyph here exactly as it does there (ADR-0026 / #141).
    const el = iconElement({ asset: 'https://evil.example/x.svg' });
    expect(el?.tagName.toLowerCase()).toBe('svg');
  });
});

describe('registerIconPath — the extension point that works on BOTH surfaces', () => {
  // The React-element form that used to sit beside this (`registerIcon`) is gone (ADR-0030): it had
  // no DOM twin, so a registered icon silently became the fallback glyph in a grid row. An extension
  // point that works on one surface out of two is a defect wearing an API's clothes.
  it('registers for both renderers, from one path', () => {
    registerIconPath('custom-mark', 'M0 0h256v256H0z');
    const { container } = render(<div>{resolveIcon('custom-mark')}</div>);
    expect(container.querySelector('svg path')?.getAttribute('d')).toBe('M0 0h256v256H0z');
    expect(iconElement('custom-mark')?.querySelector('path')?.getAttribute('d')).toBe(
      'M0 0h256v256H0z'
    );
  });

  it('re-registering the same name replaces the memoized element, not just the path', () => {
    // React elements are built once per name and cached (1,512 icons must not all be constructed to
    // look one up). A cache that outlives its source is the classic shape of this bug: the DOM
    // renderer, which has no cache, would show the new glyph while React kept drawing the old one.
    registerIconPath('remark', 'M0 0h8v8H0z');
    render(<div>{resolveIcon('remark')}</div>);
    registerIconPath('remark', 'M0 0h9v9H0z');
    const { container } = render(<div>{resolveIcon('remark')}</div>);
    expect(container.querySelector('svg path')?.getAttribute('d')).toBe('M0 0h9v9H0z');
  });
});

describe('the coordinate space is Phosphor’s, on both renderers', () => {
  // One constant, and the one thing that silently ruins every glyph if the two renderers disagree:
  // a path authored for 0 0 256 256 drawn into a 0 0 24 24 box renders a corner of itself, at a
  // scale that still looks like an icon.
  it('is 0 0 256 256 in React and in the DOM', () => {
    const { container } = render(<div>{resolveIcon('table')}</div>);
    expect(container.querySelector('svg')?.getAttribute('viewBox')).toBe('0 0 256 256');
    expect(iconElement('table')?.getAttribute('viewBox')).toBe('0 0 256 256');
  });
});
