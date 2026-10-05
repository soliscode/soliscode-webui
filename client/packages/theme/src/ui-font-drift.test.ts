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

describe('UI font literal drift (#225)', () => {
  const expected = normalize(UI_FONT_FAMILY);

  it.each(PAGES)('%s carries the UI font stack verbatim', (page) => {
    const html = readFileSync(join(ROOT, page), 'utf8');
    expect(normalize(html)).toContain(expected);
  });

  /**
   * On `html`, never `body`. The engine writes an INLINE `font-family` to the document root, and an
   * inline declaration beats an author rule — so `body` inherits the engine's value once it boots. A
   * `body { font-family }` rule would beat that inheritance and pin the literal forever, which is the
   * opposite of a fallback. Asserted because the distinction is invisible until a theme needs to
   * change the font and cannot.
   */
  it.each(PAGES)('%s declares the fallback on html, not body', (page) => {
    const html = normalize(readFileSync(join(ROOT, page), 'utf8'));
    expect(html).toContain(`html { font-family: ${expected}`);
    // No `font-family` inside a `body { ... }` block on any of these pages.
    for (const block of html.matchAll(/body \{([^}]*)\}/g)) {
      expect(block[1] ?? '').not.toContain('font-family');
    }
  });

  /** The sanity half: a normalisation that collapses everything would make both tests vacuous. */
  it('normalisation does not flatten a different stack into a match', () => {
    expect(normalize("font-family: 'Comic Sans MS', cursive;")).not.toContain(expected);
  });

  /** ...and that a stack mentioned only in a COMMENT does not count as carrying it. */
  it('does not credit a stack that appears only in a comment', () => {
    expect(normalize(`/* font-family: ${UI_FONT_FAMILY} */`)).not.toContain(expected);
  });
});
