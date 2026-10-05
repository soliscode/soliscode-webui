import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { UI_FONT_FAMILY } from './ui-font.js';

/**
 * The HTML pages cannot import {@link UI_FONT_FAMILY}, so this is the drift guard for the copies they
 * carry (#225).
 *
 * Each of these four pages needs the stack as a LITERAL for a reason the engine cannot cover:
 *
 *   - the two `shell.html` files — `ThemeEngine.applyTo` runs from a passive effect, so the first
 *     paint has no font from it;
 *   - `demo/index.html` — a static page that loads no script, so no engine ever runs there;
 *   - `dev-harness/index.html` — mounts a bare `SolisGrid` with no engine.
 *
 * Without this test the change would leave behind exactly the shape that caused the bug it fixes: a
 * value asserted in several places and enforced in none. The eleven hardcoded `system-ui` sites were
 * that, and nothing failed when they disagreed with each other.
 *
 * **Normalised before comparing**, because Prettier owns these files and rewrites the value: it wraps
 * a long stack across lines AND converts the double quotes to single quotes. Comparing the raw text
 * would make this test fail on a reformat that changed nothing.
 */
const ROOT = join(dirname(fileURLToPath(import.meta.url)), '../../../..');

const PAGES = [
  'client/apps/dev-harness/shell.html',
  'client/apps/demo/shell.html',
  'client/apps/demo/index.html',
  'client/apps/dev-harness/index.html',
];

/**
 * Strip comments, collapse whitespace, unify quote style.
 *
 * Comments go FIRST, and not for tidiness: the first version of this test failed because the CSS
 * comment above the rule *explains* why the declaration must not be on `body` — and the scan below
 * matched the phrase `body { font-family: ... }` inside that prose. A text-scanning test that reads
 * comments is testing the documentation. Stripping them also strengthens the verbatim check, which
 * would otherwise pass on a page that only mentioned the stack in a comment.
 *
 * The whitespace and quotes are what Prettier owns: it wraps a long stack across lines and converts
 * double quotes to single ones, so comparing raw text would fail on a reformat that changed nothing.
 */
function normalize(css: string): string {
  return css
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/<!--[\s\S]*?-->/g, ' ')
    .replace(/\s+/g, ' ')
    .replace(/'/g, '"');
}

/**
 * The page's CSS — the contents of its `<style>` blocks, and nothing else.
 *
 * Scanning the whole file would let the test pass on a page that merely MENTIONED the stack: in a
 * `<script>`, in an attribute, in text (MR review). The assertions below are about a CSS declaration,
 * so they get the CSS and not the document.
 */
function styleBlocks(html: string): string {
  return normalize(
    [...html.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)].map((m) => m[1] ?? '').join('\n')
  );
}

describe('UI font literal drift (#225)', () => {
  const expected = normalize(UI_FONT_FAMILY);

  it.each(PAGES)('%s carries the UI font stack verbatim, in its CSS', (page) => {
    const css = styleBlocks(readFileSync(join(ROOT, page), 'utf8'));
    expect(css).toContain(expected);
  });

  /**
   * On `html`, never `body`. The engine writes an INLINE `font-family` to the document root, and an
   * inline declaration beats an author rule — so `body` inherits the engine's value once it boots. A
   * `body { font-family }` rule would beat that inheritance and pin the literal forever, which is the
   * opposite of a fallback. Asserted because the distinction is invisible until a theme needs to
   * change the font and cannot.
   */
  it.each(PAGES)('%s declares the fallback on html, not body', (page) => {
    const css = styleBlocks(readFileSync(join(ROOT, page), 'utf8'));
    expect(css).toContain(`html { font-family: ${expected}`);
    // No `font-family` inside a `body { ... }` block on any of these pages. These stylesheets have no
    // nested at-rules, so a non-greedy brace match is sound here — and `styleBlocks` has already
    // stripped the comments that would otherwise be scanned as prose.
    for (const block of css.matchAll(/body \{([^}]*)\}/g)) {
      expect(block[1] ?? '').not.toContain('font-family');
    }
  });

  /**
   * Form controls do NOT inherit `font-family` — a `<button>` falls back to the UA's control font
   * (measured: `Arial`), so the root declaration never reaches them and they would be the one surface
   * left in a different font. The framework's own raw controls each set `font: inherit`; the pages that
   * carry raw controls in their OWN markup need the reset, and this asserts they have it.
   *
   * `demo/index.html` is excluded because it has none — asserted, so the exclusion cannot quietly
   * become wrong if a control is added there.
   */
  const PAGES_WITH_CONTROLS = PAGES.filter((p) => p !== 'client/apps/demo/index.html');

  it.each(PAGES_WITH_CONTROLS)('%s makes its form controls inherit the font', (page) => {
    const css = styleBlocks(readFileSync(join(ROOT, page), 'utf8'));
    expect(css).toContain('button, input, select, textarea { font-family: inherit;');
  });

  it('demo/index.html is excluded because it has no form controls', () => {
    const html = readFileSync(join(ROOT, 'client/apps/demo/index.html'), 'utf8');
    expect(html).not.toMatch(/<(button|input|select|textarea)\b/);
  });

  /** The sanity half: a normalisation that collapses everything would make both tests vacuous. */
  it('normalisation does not flatten a different stack into a match', () => {
    expect(normalize("font-family: 'Comic Sans MS', cursive;")).not.toContain(expected);
  });

  /** ...and that a stack mentioned only in a COMMENT does not count as carrying it. */
  it('does not credit a stack that appears only in a comment', () => {
    expect(normalize(`/* font-family: ${UI_FONT_FAMILY} */`)).not.toContain(expected);
  });

  /** ...nor one that appears outside a `<style>` block at all. */
  it('does not credit a stack outside the CSS', () => {
    const page = `<script>const f = "${UI_FONT_FAMILY}";</script><p data-f="${UI_FONT_FAMILY}">x</p>`;
    expect(styleBlocks(page)).not.toContain(expected);
    // ...and still finds it when it IS in the CSS, so the extraction is not simply returning nothing.
    expect(styleBlocks(`${page}<style>html { font-family: ${UI_FONT_FAMILY}; }</style>`)).toContain(
      expected
    );
  });
});
