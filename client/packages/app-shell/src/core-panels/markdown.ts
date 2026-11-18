/**
 * `markdown`, the Markdown or text panel (#279; docs/design/features/markdown-panel.md, ADR-0054): one string
 * column of one row, as Markdown or as plain text.
 *
 * A DECLARED core type (ADR-0052): written on the public panel contract only. Loaded lazily (ADR-0054 D3),
 * so markdown-it is fetched only when a markdown panel first mounts. The content is untrusted data:
 * markdown-it only parses it (raw HTML off), and markdown-dom.ts builds the DOM from the tokens with no
 * HTML sink. Theme colours are the root's custom properties, each checked by `CSS.supports` and set
 * through the CSSOM (M7), so a theme change recolours without a rebuild.
 */
import type { MountPanel, PanelContext, PanelInstance } from '@soliscode/panel-sdk';

import { buildTokens, parseMarkdown } from './markdown-dom.js';
import {
  clip,
  contentOf,
  ELEMENTS_TEXT,
  EMPTY_TEXT,
  markdownFormat,
  REBUILD_MS,
  TRUNCATED_TEXT,
  type MarkdownFormat,
} from './markdown-model.js';

const ROOT_STYLE =
  'height:100%;box-sizing:border-box;padding:8px 12px;overflow:auto;overflow-wrap:anywhere;line-height:1.5';
const TEXT_STYLE = 'white-space:pre-wrap;margin:0';
const NOTE_STYLE = 'color:var(--sc-md-muted);margin:0.4em 0';

/**
 * The root's custom property → the theme token it carries, and the fallback for a token that is empty or
 * not a colour (M7). A foreground or border falls back to the text colour; the code BACKGROUND falls back
 * to none, since `currentColor` there would paint the code in its own text colour and hide it.
 */
const COLOURS: Readonly<Record<string, readonly [token: string, fallback: string]>> = {
  '--sc-md-link': ['--sc-color-primary', 'currentColor'],
  '--sc-md-muted': ['--sc-color-text-secondary', 'currentColor'],
  '--sc-md-code': ['--sc-color-bg-elevated', 'transparent'],
  '--sc-md-border': ['--sc-color-border', 'currentColor'],
};

/** A theme colour the panel may paint, or '' (inherit): only a value the browser parses as a colour. */
function paintable(value: string | undefined): string {
  if (value === undefined || value === '') {
    return '';
  }
  const supported =
    typeof CSS === 'undefined' ||
    typeof CSS.supports !== 'function' ||
    CSS.supports('color', value);
  return supported ? value : '';
}

function note(text: string): HTMLElement {
  const p = document.createElement('p');
  p.className = 'sc-markdown-note';
  p.style.cssText = NOTE_STYLE;
  p.textContent = text;
  return p;
}

/** The panel's content for one string (M2, M6): a text block, or the Markdown built from its tokens. */
function render(content: string, format: MarkdownFormat): Node[] {
  const clipped = clip(content);
  const nodes: Node[] = [];
  if (format === 'text') {
    const p = document.createElement('p');
    p.style.cssText = TEXT_STYLE;
    p.textContent = clipped.text;
    nodes.push(p);
  } else {
    const built = buildTokens(document, parseMarkdown(clipped.text));
    nodes.push(built.fragment);
    if (built.truncated && !clipped.truncated) {
      nodes.push(note(ELEMENTS_TEXT));
    }
  }
  if (clipped.truncated) {
    nodes.push(note(TRUNCATED_TEXT));
  }
  return nodes;
}

export const mountMarkdown: MountPanel = (
  element: HTMLElement,
  ctx: PanelContext
): PanelInstance => {
  const format = markdownFormat(ctx.options);

  const root = document.createElement('div');
  root.className = 'sc-markdown';
  root.setAttribute('role', 'document');
  root.style.cssText = ROOT_STYLE;
  element.appendChild(root);

  const name = (): void => {
    const label = ctx.regionLabel.get() ?? '';
    if (label === '') {
      root.removeAttribute('aria-label');
    } else {
      root.setAttribute('aria-label', label);
    }
  };

  const colour = (): void => {
    for (const [property, [token, fallback]] of Object.entries(COLOURS)) {
      root.style.setProperty(property, paintable(ctx.theme.token(token)) || fallback);
    }
  };

  let failed = false;
  let stopped = false;
  /** The content last built (null: none yet), so an unchanged row costs a compare (M6). */
  let built: string | undefined | null = null;
  let lastBuild = -Infinity;
  let timer: ReturnType<typeof setTimeout> | undefined;

  /**
   * M9: a rebuild replaces every node, so a focused link would drop focus to the body. The link at the
   * same position with the same `href` gets it back; any other change leaves focus where the browser put it.
   */
  const keepFocus = (rebuild: () => void): void => {
    const active = document.activeElement;
    const links = (): HTMLAnchorElement[] => [...root.querySelectorAll('a')];
    const index = active instanceof HTMLAnchorElement ? links().indexOf(active) : -1;
    const href = index >= 0 ? (active as HTMLAnchorElement).href : '';
    rebuild();
    const again = index >= 0 ? links()[index] : undefined;
    if (again !== undefined && again.href === href) {
      // It was on screen when it had focus: moving it back must not scroll the panel.
      again.focus({ preventScroll: true });
    }
  };

  const build = (content: string | undefined): void => {
    built = content;
    // Only a content build starts the interval: the empty state at mount must not delay the first row.
    // `performance.now()`, not `Date.now()`: a wall clock stepped backwards would hold the trailing rebuild.
    if (content !== undefined) {
      lastBuild = performance.now();
    }
    keepFocus(() => {
      root.replaceChildren(
        ...(content === undefined ? [note(EMPTY_TEXT)] : render(content, format))
      );
    });
  };

  const paint = (): void => {
    if (failed || stopped || !ctx.visibility.visible) {
      return;
    }
    try {
      const content = contentOf(ctx.data.mode === 'rows' ? ctx.data.rows() : []);
      if (content === built) {
        return;
      }
      const wait = lastBuild + REBUILD_MS - performance.now();
      if (wait > 0) {
        // M6: one trailing rebuild, which reads the latest row when it fires.
        timer ??= setTimeout(() => {
          timer = undefined;
          paint();
        }, wait);
        return;
      }
      build(content);
    } catch (error) {
      // One report, then the panel stops painting (M10): a build that throws once throws again.
      failed = true;
      ctx.reportProblem({
        title: 'The Markdown panel could not draw its content.',
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };

  name();
  colour();
  paint();
  const offs = [
    ctx.data.onChange(paint),
    ctx.visibility.onChange((visible) => {
      if (visible) {
        paint();
      }
    }),
    ctx.theme.onChange(colour),
    ctx.regionLabel.onChange(name),
  ];
  return {
    dispose: () => {
      stopped = true;
      if (timer !== undefined) {
        clearTimeout(timer);
        timer = undefined;
      }
      for (const off of offs) {
        off();
      }
      root.remove();
    },
  };
};
