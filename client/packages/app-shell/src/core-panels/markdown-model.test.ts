/**
 * The Markdown panel's model (features/markdown-panel.md M1, M4–M6; #279): row choice, truncation, and the
 * link and image rules, including the per-branch property test over a generated corpus of destinations
 * parsed by the production parser.
 */
import { slotRow, type SlotRow } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { parseMarkdown } from './markdown-dom.js';
import {
  cellAlign,
  clip,
  contentOf,
  isSafeImageSrc,
  isSafeLinkHref,
  markdownFormat,
  MAX_CONTENT,
} from './markdown-model.js';

const row = (fields: Record<string, unknown>): SlotRow =>
  slotRow({ key: 'k', fields } as Parameters<typeof slotRow>[0], { content: 'notes' });

describe('M1: which content', () => {
  it("is the window's only row's content", () => {
    expect(contentOf([row({ notes: '# hi' })])).toBe('# hi');
  });

  it('is undefined for no row, an absent value, an empty string or a non-string', () => {
    expect(contentOf([])).toBeUndefined();
    expect(contentOf([row({})])).toBeUndefined();
    expect(contentOf([row({ notes: '' })])).toBeUndefined();
    expect(contentOf([row({ notes: 7 })])).toBeUndefined();
  });

  it('reads the format option, defaulting to markdown', () => {
    expect(markdownFormat({ format: 'text' })).toBe('text');
    expect(markdownFormat({ format: 'markdown' })).toBe('markdown');
    expect(markdownFormat({})).toBe('markdown');
    expect(markdownFormat({ format: 'html' })).toBe('markdown');
  });
});

describe('M6: the size cap', () => {
  it('keeps content at the cap whole', () => {
    const text = 'a'.repeat(MAX_CONTENT);
    expect(clip(text)).toEqual({ text, truncated: false });
  });

  it('cuts content over the cap to the cap', () => {
    const clipped = clip('a'.repeat(MAX_CONTENT + 10));
    expect(clipped.truncated).toBe(true);
    expect(clipped.text.length).toBe(MAX_CONTENT);
  });

  it('never splits a surrogate pair at the boundary', () => {
    const text = 'a'.repeat(MAX_CONTENT - 1) + '😀' + 'b';
    const clipped = clip(text);
    expect(clipped.text.length).toBe(MAX_CONTENT - 1);
    expect(clipped.text.endsWith('a')).toBe(true);
  });
});

describe('M4: links', () => {
  it.each([
    ['https://example.com/a', true],
    ['HTTPS://example.com/a', true],
    ['/docs/a.html', true],
    ['docs/a.html', true],
    ['#frag', true],
    ['?q=1', true],
    ['http://example.com/', false],
    ['javascript:alert(1)', false],
    ['JaVaScRiPt:alert(1)', false],
    ['data:text/html,x', false],
    ['mailto:a@b.c', false],
    ['//evil.example/x', false],
    ['/\\evil.example/x', false],
    ['https:\t//evil.example/', false],
    ['ht\ttps://evil.example/', false],
    ['https://evil.exa\tmple/', false],
    ['https://evil.example/a b', false],
    ['https://', false],
    ['https:evil.example', false],
    ['https:/evil.example', false],
    ['', false],
  ])('%j → %s', (href, ok) => {
    expect(isSafeLinkHref(href)).toBe(ok);
  });
});

describe('M5: images', () => {
  it.each([
    ['/img/logo.png', true],
    ['img/logo.png', true],
    ['https://example.com/a.png', false],
    ['//evil.example/a.png', false],
    ['data:image/png;base64,AA', false],
    ['javascript:x', false],
  ])('%j → %s', (src, ok) => {
    expect(isSafeImageSrc(src)).toBe(ok);
  });
});

describe('M3: cell alignment', () => {
  it('honours exactly the three strings markdown-it writes', () => {
    expect(cellAlign('text-align:left')).toBe('left');
    expect(cellAlign('text-align:center')).toBe('center');
    expect(cellAlign('text-align:right')).toBe('right');
    expect(cellAlign('text-align:right;color:red')).toBeUndefined();
    expect(cellAlign(null)).toBeUndefined();
  });
});

/** The destinations the corpus is built from: schemes, hosts, separators and hostile codepoints. */
function corpus(): string[] {
  const schemes = [
    'https:',
    'HTTPS:',
    'http:',
    'javascript:',
    'JaVaScRiPt:',
    'data:',
    'vbscript:',
    'file:',
    'mailto:',
    'ftp:',
    'hTtPs:',
    '&#x68;ttps:',
    '&#106;avascript:',
    '',
  ];
  const seps = ['//', '/', '\\\\', '/\\\\', '\\\\/', '%2F%2F', '／／', '', '///'];
  const hosts = [
    'evil.example',
    'user:pw@evil.example',
    '',
    'evil.example:443',
    '[::1]',
    'xn--e1a.example',
  ];
  const paths = ['', '/x', '/x?y=1#z', 'x.png'];
  const out = new Set<string>();
  for (const scheme of schemes) {
    for (const sep of seps) {
      for (const host of hosts) {
        for (const path of paths) {
          out.add(`${scheme}${sep}${host}${path}`);
        }
      }
    }
  }
  // Every C0 control, SPACE, DEL and a few lookalikes at each position of a few seeds.
  const specials = [
    ...Array.from({ length: 0x21 }, (_, c) => String.fromCharCode(c)),
    '\x7f',
    ' ',
    ' ',
    '﻿',
    '­',
  ];
  for (const seed of ['https://evil.example/x', '//evil.example/x', '/ok/x.png']) {
    for (let i = 0; i <= seed.length; i++) {
      for (const ch of specials) {
        out.add(seed.slice(0, i) + ch + seed.slice(i));
      }
    }
  }
  return [...out];
}

/** Every link `href` and image `src` markdown-it emits for `dest` in each Markdown form. */
function emitted(dest: string): { hrefs: string[]; srcs: string[] } {
  const forms = [
    `[a](${dest})`,
    `[a](<${dest}>)`,
    `[a][r]\n\n[r]: ${dest}`,
    `[a][r]\n\n[r]: <${dest}>`,
    `<${dest}>`,
    `![a](${dest})`,
    `![a](<${dest}>)`,
  ];
  const hrefs: string[] = [];
  const srcs: string[] = [];
  for (const form of forms) {
    for (const block of parseMarkdown(form)) {
      for (const token of block.children ?? []) {
        if (token.type === 'link_open') {
          hrefs.push(token.attrGet('href') ?? '');
        } else if (token.type === 'image') {
          srcs.push(token.attrGet('src') ?? '');
        }
      }
    }
  }
  return { hrefs, srcs };
}

describe('the URL rules, as a property over a generated corpus', () => {
  const base = 'https://app.example/shell/';
  const origin = new URL(base).origin;
  const resolved = (url: string): URL | undefined => {
    try {
      return new URL(url, base);
    } catch {
      return undefined;
    }
  };

  it('an href the relative branch admits, and every admitted src, stays same-origin; the https branch is https with a host', () => {
    const cases = corpus();
    expect(cases.length).toBeGreaterThan(3000);
    let admitted = 0;
    for (const dest of cases) {
      const { hrefs, srcs } = emitted(dest);
      for (const href of hrefs) {
        if (!isSafeLinkHref(href)) {
          continue;
        }
        admitted++;
        const url = resolved(href);
        if (/^https:\/\//i.test(href) && url?.protocol === 'https:' && url.host !== '') {
          continue; // the https branch
        }
        // Otherwise only the relative branch can have admitted it, and it must stay same-origin.
        expect(url?.origin, `href ${JSON.stringify(href)} from ${JSON.stringify(dest)}`).toBe(
          origin
        );
      }
      for (const src of srcs) {
        if (isSafeImageSrc(src)) {
          admitted++;
          expect(
            resolved(src)?.origin,
            `src ${JSON.stringify(src)} from ${JSON.stringify(dest)}`
          ).toBe(origin);
        }
      }
    }
    expect(admitted).toBeGreaterThan(100);
  });
});
