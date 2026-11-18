/**
 * The Markdown panel's mount and DOM builder (features/markdown-panel.md M2–M11; #279), against a fake
 * public `PanelContext`, in jsdom. Includes the hostile corpus: every case parses within budget and builds a
 * DOM bounded by the element and depth caps (M6).
 */
import { slotRow, type PanelContext, type PanelProblem, type SlotRow } from '@soliscode/panel-sdk';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { buildTokens, parseMarkdown } from './markdown-dom.js';
import {
  ELEMENTS_TEXT,
  EMPTY_TEXT,
  MAX_CONTENT,
  MAX_DEPTH,
  MAX_ELEMENTS,
  REBUILD_MS,
  TRUNCATED_TEXT,
} from './markdown-model.js';
import { mountMarkdown } from './markdown.js';

interface Fake {
  ctx: PanelContext;
  setContent(content: unknown): void;
  setRows(rows: SlotRow[]): void;
  setVisible(visible: boolean): void;
  setTokens(tokens: Record<string, string>): void;
  problems: PanelProblem[];
  listeners(): number;
}

const row = (content: unknown): SlotRow =>
  slotRow({ key: 'k', fields: { notes: content } } as Parameters<typeof slotRow>[0], {
    content: 'notes',
  });

function fake(options: Record<string, unknown> = {}): Fake {
  let rows: SlotRow[] = [];
  let visible = true;
  let tokens: Record<string, string> = {};
  const data = new Set<() => void>();
  const vis = new Set<(v: boolean) => void>();
  const theme = new Set<() => void>();
  const label = new Set<() => void>();
  const add = <T>(set: Set<T>, cb: T): (() => void) => {
    set.add(cb);
    return () => set.delete(cb);
  };
  const problems: PanelProblem[] = [];
  const ctx = {
    data: {
      mode: 'rows',
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb: () => void) => add(data, cb),
    },
    bound: (slot: string) => slot === 'content',
    options,
    settings: {} as PanelContext['settings'],
    theme: {
      token: (name: string) => tokens[name],
      echarts: () => ({}),
      onChange: (cb: () => void) => add(theme, cb),
    },
    visibility: {
      get visible() {
        return visible;
      },
      onChange: (cb: (v: boolean) => void) => add(vis, cb),
    },
    regionLabel: { get: () => 'Notes', onChange: (cb: () => void) => add(label, cb) },
    selection: { report: () => undefined },
    render: () => undefined,
    reportProblem: (p: PanelProblem) => problems.push(p),
  } as unknown as PanelContext;
  const setRows = (r: SlotRow[]): void => {
    rows = r;
    for (const cb of data) cb();
  };
  return {
    ctx,
    problems,
    setRows,
    setContent: (content) => {
      setRows([row(content)]);
    },
    setVisible: (v) => {
      visible = v;
      for (const cb of vis) cb(v);
    },
    setTokens: (t) => {
      tokens = t;
      for (const cb of theme) cb();
    },
    listeners: () => data.size + vis.size + theme.size + label.size,
  };
}

let el: HTMLElement;
beforeEach(() => {
  vi.useFakeTimers();
  el = document.createElement('div');
  document.body.append(el);
});
afterEach(() => {
  el.remove();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

const root = (): HTMLElement => el.querySelector('.sc-markdown') as HTMLElement;

/** Mount, then show `content` (with the rebuild interval elapsed first). */
function shown(content: unknown, options: Record<string, unknown> = {}): Fake {
  const f = fake(options);
  mountMarkdown(el, f.ctx);
  f.setContent(content);
  return f;
}

/** No element in the built DOM may carry an `on*` attribute, and none is a script, iframe or object. */
function inert(node: ParentNode): void {
  expect(node.querySelector('script, iframe, object, embed, form, input, style, link')).toBeNull();
  for (const e of node.querySelectorAll('*')) {
    for (const attr of e.getAttributeNames()) {
      expect(attr.startsWith('on'), `${e.tagName} ${attr}`).toBe(false);
    }
  }
}

/** The deepest element below `from`, counted in elements. */
function maxDepth(from: Element): number {
  let deepest = 0;
  const walk: [Element, number][] = [[from, 0]];
  for (let next = walk.pop(); next !== undefined; next = walk.pop()) {
    const [e, d] = next;
    deepest = Math.max(deepest, d);
    for (const child of e.children) {
      walk.push([child, d + 1]);
    }
  }
  return deepest;
}

describe('markdown mount', () => {
  it('M1: no row, then an empty string, show the empty text; a row shows its content', () => {
    const f = fake();
    mountMarkdown(el, f.ctx);
    expect(root().textContent).toBe(EMPTY_TEXT);
    f.setContent('');
    expect(root().textContent).toBe(EMPTY_TEXT);
    f.setContent('# Title');
    expect(root().querySelector('h1')?.textContent).toBe('Title');
  });

  it('M9: the root is a document region named by the region label', () => {
    shown('x');
    expect(root().getAttribute('role')).toBe('document');
    expect(root().getAttribute('aria-label')).toBe('Notes');
  });

  it('M2: text format writes the string as text, raw markup included', () => {
    const hostile = '<script>alert(1)</script> <img src=x onerror=alert(1)> **b**';
    shown(hostile, { format: 'text' });
    expect(root().textContent).toBe(hostile);
    expect(root().querySelector('strong, img, script')).toBeNull();
  });

  it('M2: raw HTML in markdown is literal text, and nothing executable is built', () => {
    const hostile =
      '<script>alert(1)</script>\n\n<img src=x onerror=alert(1)>\n\n<a href="javascript:alert(1)">x</a>\n\n' +
      '<iframe srcdoc="x"></iframe> <style>*{}</style>';
    shown(hostile);
    inert(root());
    expect(root().textContent).toContain('<script>alert(1)</script>');
    expect(root().textContent).toContain('<img src=x onerror=alert(1)>');
    // `html: false`: markdown-it read the raw HTML lines as paragraphs of text, not HTML blocks.
    expect(root().querySelector('p')?.textContent).toBe('<script>alert(1)</script>');
  });

  it('M3: every mapped token type makes its element', () => {
    shown(
      [
        '# h1',
        '###### h6',
        'para *em* **strong** ~~del~~ `code`',
        '> quote',
        '- a',
        '- b',
        '',
        '3. c',
        '4. d',
        '',
        '| l | c | r |',
        '|:--|:-:|--:|',
        '| 1 | 2 | 3 |',
        '',
        '```js',
        'let x = "<b>";',
        '```',
        '',
        '    indented',
        '',
        '---',
        'line  ',
        'break',
      ].join('\n')
    );
    const r = root();
    for (const tag of [
      'h1',
      'h6',
      'p',
      'em',
      'strong',
      's',
      'code',
      'blockquote',
      'ul',
      'ol',
      'li',
      'table',
      'thead',
      'tbody',
      'tr',
      'th',
      'td',
      'pre',
      'hr',
      'br',
    ]) {
      expect(r.querySelector(tag), tag).not.toBeNull();
    }
    expect((r.querySelector('ol') as HTMLOListElement).start).toBe(3);
    const cells = [...r.querySelectorAll('td')].map((td) => (td as HTMLElement).style.textAlign);
    expect(cells).toEqual(['left', 'center', 'right']);
    expect(r.querySelector('pre code')?.textContent).toBe('let x = "<b>";\n');
    // A tight list's paragraphs are hidden tokens: no <p> inside the <li>.
    expect(r.querySelector('li p')).toBeNull();
    inert(r);
  });

  it('M4: an https or relative link opens in a new tab with noopener noreferrer', () => {
    shown('[a](https://example.com/x "T") [b](/docs/b.html)');
    const links = [...root().querySelectorAll('a')];
    expect(links.map((a) => a.getAttribute('href'))).toEqual([
      'https://example.com/x',
      '/docs/b.html',
    ]);
    for (const a of links) {
      expect(a.target).toBe('_blank');
      expect(a.rel).toBe('noopener noreferrer');
    }
    expect(links[0]?.title).toBe('T');
  });

  it('M4: a link the panel refuses is its label; one markdown-it refuses stays literal', () => {
    shown(
      '[plain](http://example.com/) [mail](mailto:a@b.c) [x](javascript:alert(1)) <javascript:y>'
    );
    expect(root().querySelector('a')).toBeNull();
    const text = root().textContent;
    expect(text).toContain('plain mail');
    expect(text).toContain('[x](javascript:alert(1))');
    expect(text).toContain('<javascript:y>');
  });

  it('M5: an image takes its description from its children; a refused one is its description', () => {
    shown(
      '![a *b* ![c](/d.png) e](/x.png "T") ![far](https://cdn.example/x.png) ![d](data:text/plain,x)'
    );
    const imgs = [...root().querySelectorAll('img')];
    expect(imgs).toHaveLength(1);
    expect(imgs[0]?.getAttribute('src')).toBe('/x.png');
    expect(imgs[0]?.alt).toBe('a b c e');
    expect(imgs[0]?.title).toBe('T');
    expect(imgs[0]?.loading).toBe('lazy');
    expect(imgs[0]?.referrerPolicy).toBe('no-referrer');
    const text = root().textContent;
    expect(text).toContain('far');
    expect(text).toContain('![d](data:text/plain,x)');
  });

  it('M6: content over 64 KiB is cut and says so', () => {
    shown('a'.repeat(MAX_CONTENT + 1));
    expect(root().lastElementChild?.textContent).toBe(TRUNCATED_TEXT);
    shown('a'.repeat(MAX_CONTENT + 1), { format: 'text' });
    expect(el.querySelectorAll('.sc-markdown')[1]?.lastElementChild?.textContent).toBe(
      TRUNCATED_TEXT
    );
  });

  it('M6: the element cap stops the build and says so', () => {
    shown('- a\n'.repeat(MAX_ELEMENTS));
    expect(root().querySelectorAll('*').length).toBeLessThanOrEqual(MAX_ELEMENTS + 1);
    expect(root().lastElementChild?.textContent).toBe(ELEMENTS_TEXT);
  });

  it('M6: inline nesting markdown-it does not bound builds no element deeper than the cap', () => {
    const n = 32_768;
    const tokens = parseMarkdown('*'.repeat(n) + 'a' + '*'.repeat(n));
    let level = 0;
    let deepest = 0;
    for (const t of tokens[1]?.children ?? []) {
      level += t.nesting;
      deepest = Math.max(deepest, level);
    }
    expect(deepest).toBeGreaterThan(10_000);
    const built = buildTokens(document, tokens);
    const holder = document.createElement('div');
    holder.append(built.fragment);
    expect(maxDepth(holder)).toBeLessThanOrEqual(MAX_DEPTH);
    expect(holder.textContent).toContain('a');
  });

  it('M6: an unchanged content string keeps the DOM', () => {
    const f = shown('# x');
    const h1 = root().querySelector('h1');
    vi.advanceTimersByTime(REBUILD_MS);
    f.setContent('# x');
    expect(root().querySelector('h1')).toBe(h1);
  });

  it('M6: changes within the interval make one trailing rebuild with the latest string', () => {
    const f = shown('# one');
    f.setContent('# two');
    f.setContent('# three');
    expect(root().querySelector('h1')?.textContent).toBe('one');
    vi.advanceTimersByTime(REBUILD_MS);
    expect(root().querySelector('h1')?.textContent).toBe('three');
  });

  it('M6: the empty state at mount does not delay the first content', () => {
    const f = fake();
    mountMarkdown(el, f.ctx);
    f.setContent('# first');
    expect(root().querySelector('h1')?.textContent).toBe('first');
  });

  it('M10: hidden does not paint; shown paints once', () => {
    const f = fake();
    mountMarkdown(el, f.ctx);
    f.setVisible(false);
    f.setContent('# later');
    expect(root().querySelector('h1')).toBeNull();
    f.setVisible(true);
    expect(root().querySelector('h1')?.textContent).toBe('later');
  });

  it('M10: a trailing rebuild that falls while hidden does not paint, and dispose clears a pending one', () => {
    const f = shown('# one');
    f.setContent('# two');
    f.setVisible(false);
    vi.advanceTimersByTime(REBUILD_MS);
    expect(root().querySelector('h1')?.textContent).toBe('one');
    f.setVisible(true);
    expect(root().querySelector('h1')?.textContent).toBe('two');
    const g = fake();
    const panel = mountMarkdown(el, g.ctx);
    g.setContent('# a');
    g.setContent('# b');
    expect(vi.getTimerCount()).toBe(1);
    panel.dispose();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('M7: theme colours are the root custom properties, a refused token falls back, and a theme change recolours without a rebuild', () => {
    vi.stubGlobal('CSS', { supports: (_p: string, v: string) => v !== 'bogus' });
    const f = shown('[a](/x) `c`');
    const link = root().querySelector('a');
    f.setTokens({ '--sc-color-primary': '#123456', '--sc-color-border': 'bogus' });
    expect(root().style.getPropertyValue('--sc-md-link')).toBe('#123456');
    expect(root().style.getPropertyValue('--sc-md-border')).toBe('currentColor');
    expect(root().querySelector('a')).toBe(link);
  });

  it('M10: a paint that throws reports once, then the panel stops painting', () => {
    const f = fake();
    mountMarkdown(el, f.ctx);
    const bad = {
      key: 'x',
      get: () => {
        throw new Error('boom');
      },
      num: () => undefined,
      time: () => undefined,
    } as SlotRow;
    f.setRows([bad]);
    f.setRows([bad]);
    expect(f.problems).toHaveLength(1);
    expect(f.problems[0]?.detail).toBe('boom');
  });

  it('dispose removes every listener and the DOM', () => {
    const f = fake();
    const panel = mountMarkdown(el, f.ctx);
    expect(f.listeners()).toBe(4);
    panel.dispose();
    expect(f.listeners()).toBe(0);
    expect(root()).toBeNull();
  });
});

/** M6's hostile corpus, each case at the 64 KiB cap. */
const K = MAX_CONTENT;
const HOSTILE: Record<string, () => string> = {
  quotes: () => '>'.repeat(K - 2) + ' x',
  quotesSpaced: () => '> '.repeat(K / 2 - 1) + 'x',
  listsDeep: () => '- '.repeat(K / 2 - 1) + 'x',
  listsIndented: () =>
    Array.from({ length: 300 }, (_, i) => '  '.repeat(i) + '- a')
      .join('\n')
      .slice(0, K),
  nestedEmphasis: () => '*'.repeat(K / 2 - 1) + 'a' + '*'.repeat(K / 2 - 1),
  spreadEmphasis: () => '*a '.repeat(K / 6) + 'a* '.repeat(K / 6),
  spreadStrike: () => '~~a '.repeat(K / 8) + 'a~~ '.repeat(K / 8),
  brackets: () => '['.repeat(K / 2) + ']'.repeat(K / 2),
  links: () => '[a]('.repeat(K / 4),
  images: () => '![a]('.repeat(K / 5),
  linkEmphasis: () => ('[*'.repeat(K / 8) + 'a' + '*](/x)'.repeat(K / 8)).slice(0, K),
  mixed: () => '[*_`~'.repeat(K / 5),
  backticks: () =>
    Array.from({ length: K / 50 }, (_, i) => '`'.repeat((i % 40) + 1) + 'x')
      .join(' ')
      .slice(0, K),
  tableLong: () => ('|a|b|\n|-|-|\n' + '|x|y|\n'.repeat(K / 6)).slice(0, K),
  tableWide: () => {
    const head = '|' + 'a|'.repeat(256) + '\n|' + '-|'.repeat(256) + '\n';
    return (head + 'x\n'.repeat((K - head.length) / 2)).slice(0, K);
  },
  refdefs: () =>
    (
      Array.from({ length: K / 40 }, (_, i) => `[r${String(i)}]: /p${String(i)}`).join('\n') +
      '\n' +
      Array.from({ length: K / 40 }, (_, i) => `[r${String(i)}]`).join(' ')
    ).slice(0, K),
  entities: () => '&#x'.repeat(K / 3),
  angles: () => '<'.repeat(K),
  autolinks: () => '<a'.repeat(K / 2),
  backslashes: () => '\\'.repeat(K),
  escapes: () => '\\*'.repeat(K / 2),
};

describe('M6: the hostile corpus at 64 KiB', () => {
  it.each(Object.keys(HOSTILE))('%s parses within budget and builds a bounded DOM', (name) => {
    const content = (HOSTILE[name] as () => string)();
    expect(content.length).toBeLessThanOrEqual(K);
    vi.useRealTimers();
    const start = performance.now();
    const tokens = parseMarkdown(content);
    const parsed = performance.now() - start;
    // The measured worst near 64 KiB is 29 ms; 400 ms leaves a wide margin under a loaded test pool.
    expect(parsed).toBeLessThan(400);
    const holder = document.createElement('div');
    holder.append(buildTokens(document, tokens).fragment);
    expect(holder.querySelectorAll('*').length).toBeLessThanOrEqual(MAX_ELEMENTS);
    expect(maxDepth(holder)).toBeLessThanOrEqual(MAX_DEPTH);
    inert(holder);
  });
});
