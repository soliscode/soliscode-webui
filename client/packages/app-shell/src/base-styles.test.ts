import { afterEach, describe, expect, it } from 'vitest';

import { injectBaseStyles } from './base-styles.js';

/**
 * The form-control reset (#225).
 *
 * This exists because the gap it closes survived a green build AND a green cascade test: every unit
 * test passed, the end-to-end check that every DOM surface shared one font passed, and a raw
 * `<button>` was still rendering in the UA's control font. Form controls do not inherit
 * `font-family`, so the one declaration on the document root never reached them.
 */
describe('injectBaseStyles (#225)', () => {
  afterEach(() => {
    document.getElementById('sc-base-styles')?.remove();
  });

  it('makes every form control inherit the font', () => {
    injectBaseStyles();
    const css = document.getElementById('sc-base-styles')?.textContent ?? '';
    for (const control of ['button', 'input', 'select', 'textarea']) {
      expect(css).toContain(control);
    }
    expect(css).toContain('font-family: inherit');
  });

  /**
   * `font-family`, never the `font:` shorthand: the shorthand would also reset the UA's control sizing
   * and weight, which this rule has no business changing. Asserted because the two look alike in a
   * diff and only one of them is correct.
   */
  it('sets the family alone, not the font shorthand', () => {
    injectBaseStyles();
    const css = document.getElementById('sc-base-styles')?.textContent ?? '';
    expect(css).not.toMatch(/(^|[\s;{])font\s*:/);
  });

  /** Idempotent per document — both the main window and a dialog window call it on every re-render path. */
  it('injects once', () => {
    injectBaseStyles();
    injectBaseStyles();
    injectBaseStyles();
    expect(document.querySelectorAll('#sc-base-styles')).toHaveLength(1);
  });

  /**
   * Injects into the document it is GIVEN, which is the detached-dialog-window path: that window is a
   * separate document with its own `applyTo`, and a reset installed only in the opener's document
   * would leave its controls in the UA font.
   *
   * Replaces a `injectBaseStyles(undefined)` case that looked like it covered the no-DOM branch and did
   * not — with the ambient document present, `undefined` just falls through to it, so the assertion was
   * "does not throw" about the ordinary path. The no-DOM branch is the same `typeof` guard `grid.ts`
   * and `dock-theme.ts` carry and is not reachable from jsdom; a vacuous test for it is worse than
   * none.
   */
  it('injects into a given document, not just the ambient one', () => {
    const other = document.implementation.createHTMLDocument('dialog window');
    expect(other.getElementById('sc-base-styles')).toBeNull();

    injectBaseStyles(other);

    expect(other.getElementById('sc-base-styles')?.textContent).toContain('font-family: inherit');
    // ...and it did not reach into the ambient document on the way.
    expect(document.getElementById('sc-base-styles')).toBeNull();
  });
});
