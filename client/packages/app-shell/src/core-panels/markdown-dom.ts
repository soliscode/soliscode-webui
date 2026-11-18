/**
 * markdown-it's token stream built into DOM (features/markdown-panel.md M3–M6; ADR-0054 D1).
 *
 * There is no HTML sink here: every node is made with `createElement` or a `Text` node, attributes are
 * read from a token by name and never copied, and `href`/`src` are assigned as properties after the
 * model's rules. The stream is walked with an explicit stack, not recursion, and elements stop opening
 * below `MAX_DEPTH` and stop being made at `MAX_ELEMENTS` (M6), so hostile nesting cannot build a deep
 * or huge DOM.
 */
import MarkdownIt from 'markdown-it';
import type Token from 'markdown-it/lib/token.mjs';

import {
  cellAlign,
  isSafeImageSrc,
  isSafeLinkHref,
  MAX_DEPTH,
  MAX_ELEMENTS,
} from './markdown-model.js';

/** M3: an open token's tag → the element it makes. A tag not here renders its content only. */
const BLOCK_TAGS = new Set([
  'p',
  'h1',
  'h2',
  'h3',
  'h4',
  'h5',
  'h6',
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
  'em',
  'strong',
  's',
]);

/** Element styles. Colours are the root's custom properties, set through the CSSOM (M7). */
const STYLES: Readonly<Record<string, string>> = {
  h1: 'font-size:1.4em;margin:0.6em 0 0.3em',
  h2: 'font-size:1.3em;margin:0.6em 0 0.3em',
  h3: 'font-size:1.2em;margin:0.6em 0 0.3em',
  h4: 'font-size:1.1em;margin:0.6em 0 0.3em',
  h5: 'font-size:1em;margin:0.6em 0 0.3em',
  h6: 'font-size:1em;margin:0.6em 0 0.3em',
  p: 'margin:0.4em 0',
  blockquote: 'margin:0.4em 0;padding:0 0.8em;border-left:3px solid var(--sc-md-border)',
  ul: 'margin:0.4em 0;padding-left:1.4em',
  ol: 'margin:0.4em 0;padding-left:1.4em',
  table: 'border-collapse:collapse;margin:0.4em 0;display:block;overflow-x:auto;max-width:100%',
  th: 'border:1px solid var(--sc-md-border);padding:2px 6px',
  td: 'border:1px solid var(--sc-md-border);padding:2px 6px',
  a: 'color:var(--sc-md-link)',
  code: 'background:var(--sc-md-code);padding:0 0.2em;border-radius:3px;font-family:monospace',
  pre: 'background:var(--sc-md-code);padding:6px 8px;overflow-x:auto;border-radius:3px;margin:0.4em 0',
  img: 'max-width:100%',
  hr: 'border:none;border-top:1px solid var(--sc-md-border)',
};

export interface Built {
  readonly fragment: DocumentFragment;
  /** The element cap was reached, so the rest was not built (M6). */
  readonly truncated: boolean;
}

interface Builder {
  readonly doc: Document;
  /** One flag per open token: whether it made an element (else its content joins the parent). */
  readonly frames: boolean[];
  /** The open elements, innermost last: its length is the depth the cap bounds. */
  readonly open: HTMLElement[];
  readonly root: DocumentFragment;
  elements: number;
  truncated: boolean;
}

function parent(b: Builder): Node {
  return b.open.at(-1) ?? b.root;
}

function depth(b: Builder): number {
  return b.open.length;
}

/** Text joins the previous text node, so a flood of escape tokens makes one node, not thousands. */
function text(b: Builder, value: string): void {
  if (value === '') {
    return;
  }
  const into = parent(b);
  const last = into.lastChild;
  if (last !== null && last.nodeType === 3) {
    (last as Text).appendData(value);
  } else {
    into.appendChild(b.doc.createTextNode(value));
  }
}

/** A new element, or null at the element cap (which ends the build). */
function element(b: Builder, tag: string): HTMLElement | null {
  if (b.elements >= MAX_ELEMENTS) {
    b.truncated = true;
    return null;
  }
  b.elements++;
  const el = b.doc.createElement(tag);
  const style = STYLES[tag];
  if (style !== undefined) {
    el.style.cssText = style;
  }
  return el;
}

function append(b: Builder, el: HTMLElement | null): void {
  if (el !== null) {
    parent(b).appendChild(el);
  }
}

/** The tag an open token makes, or undefined for none (an unmapped or hidden token, or past the cap). */
function openTag(b: Builder, token: Token): string | undefined {
  if (token.hidden || depth(b) >= MAX_DEPTH) {
    return undefined;
  }
  if (token.type === 'link_open') {
    return isSafeLinkHref(token.attrGet('href') ?? '') ? 'a' : undefined;
  }
  return BLOCK_TAGS.has(token.tag) ? token.tag : undefined;
}

function openToken(b: Builder, token: Token): void {
  const tag = openTag(b, token);
  const el = tag === undefined ? null : element(b, tag);
  if (el === null) {
    b.frames.push(false);
    return;
  }
  if (el instanceof HTMLAnchorElement) {
    el.href = token.attrGet('href') ?? '';
    el.target = '_blank';
    el.rel = 'noopener noreferrer';
    const title = token.attrGet('title');
    if (title !== null) {
      el.title = title;
    }
  } else if (el instanceof HTMLOListElement) {
    // markdown-it sets `start` only when the first marker is not 1; absent, the list starts at 1.
    const raw = token.attrGet('start');
    const start = raw === null ? Number.NaN : Number(raw);
    if (Number.isSafeInteger(start)) {
      el.start = start;
    }
  } else if (el instanceof HTMLTableCellElement) {
    const align = cellAlign(token.attrGet('style'));
    if (align !== undefined) {
      el.style.textAlign = align;
    }
  }
  append(b, el);
  b.frames.push(true);
  b.open.push(el);
}

/** An image's alt text: its children's text, nested images included, walked without recursion. */
function altText(token: Token): string {
  let alt = '';
  const pending: Token[] = [...(token.children ?? [])].reverse();
  for (let child = pending.pop(); child !== undefined; child = pending.pop()) {
    if (child.type === 'image') {
      pending.push(...[...(child.children ?? [])].reverse());
    } else if (child.type === 'softbreak' || child.type === 'hardbreak') {
      alt += ' ';
    } else {
      alt += child.content;
    }
  }
  return alt;
}

function image(b: Builder, token: Token): void {
  const alt = altText(token);
  const src = token.attrGet('src') ?? '';
  if (!isSafeImageSrc(src) || depth(b) >= MAX_DEPTH) {
    text(b, alt);
    return;
  }
  const el = element(b, 'img');
  if (el instanceof HTMLImageElement) {
    el.alt = alt;
    el.loading = 'lazy';
    el.referrerPolicy = 'no-referrer';
    const title = token.attrGet('title');
    if (title !== null) {
      el.title = title;
    }
    el.src = src;
  }
  append(b, el);
}

/** A leaf with text inside an element (`code`, `pre > code`): the text alone past the depth cap. */
function codeLeaf(b: Builder, content: string, block: boolean): void {
  if (depth(b) + (block ? 2 : 1) > MAX_DEPTH) {
    text(b, content);
    return;
  }
  const code = element(b, 'code');
  if (code === null) {
    return;
  }
  code.textContent = content;
  if (!block) {
    append(b, code);
    return;
  }
  code.style.cssText = 'font-family:monospace';
  const pre = element(b, 'pre');
  if (pre !== null) {
    pre.appendChild(code);
    append(b, pre);
  }
}

function leaf(b: Builder, token: Token): void {
  switch (token.type) {
    case 'code_inline':
      codeLeaf(b, token.content, false);
      return;
    case 'fence':
    case 'code_block':
      codeLeaf(b, token.content, true);
      return;
    case 'image':
      image(b, token);
      return;
    case 'softbreak':
      text(b, ' ');
      return;
    case 'hardbreak':
    case 'hr':
      if (depth(b) < MAX_DEPTH) {
        append(b, element(b, token.type === 'hr' ? 'hr' : 'br'));
      }
      return;
    default:
      // `text`, `text_special`, and `html_block`/`html_inline` (impossible with `html: false`): text.
      text(b, token.content);
  }
}

function step(b: Builder, token: Token): void {
  if (token.nesting === 1) {
    openToken(b, token);
  } else if (token.nesting === -1) {
    if (b.frames.pop() === true) {
      b.open.pop();
    }
  } else {
    leaf(b, token);
  }
}

/** The parser: it only parses (M2). Raw HTML is literal text; no bare-URL linking; no typography. */
const md = new MarkdownIt({ html: false, linkify: false, typographer: false });

/** markdown-it's tokens for `text`, with the panel's options. */
export function parseMarkdown(text: string): Token[] {
  return md.parse(text, {});
}

/** Build `tokens` (markdown-it's `parse` output) into a fragment of `doc`'s nodes. */
export function buildTokens(doc: Document, tokens: readonly Token[]): Built {
  const b: Builder = {
    doc,
    frames: [],
    open: [],
    root: doc.createDocumentFragment(),
    elements: 0,
    truncated: false,
  };
  for (const token of tokens) {
    if (token.type === 'inline') {
      for (const child of token.children ?? []) {
        step(b, child);
        if (b.truncated) {
          break;
        }
      }
    } else {
      step(b, token);
    }
    if (b.truncated) {
      break;
    }
  }
  return { fragment: b.root, truncated: b.truncated };
}
