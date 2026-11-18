/**
 * The Markdown panel's model (features/markdown-panel.md M1, M4–M6; #279, ADR-0054): which text one paint
 * shows, and the URL rules a link or an image must pass. Pure, and free of the parser, so it loads with
 * nothing but the SDK.
 *
 * The content is DATA from a data source: it never passes publish, so these rules are the only check.
 */
import { isSafeAssetRef, type SlotRow } from '@soliscode/panel-sdk';

export type MarkdownFormat = 'markdown' | 'text';

/** M6: the most UTF-16 code units rendered, the most elements built, and the deepest element opened. */
export const MAX_CONTENT = 65_536;
export const MAX_ELEMENTS = 16_384;
export const MAX_DEPTH = 32;
/** M6: the shortest interval between two rebuilds of changed content. */
export const REBUILD_MS = 250;

export const EMPTY_TEXT = 'No content';
export const TRUNCATED_TEXT = 'Content truncated (over 64 KiB)';
export const ELEMENTS_TEXT = 'Content truncated';

export function markdownFormat(options: Readonly<Record<string, unknown>>): MarkdownFormat {
  return options['format'] === 'text' ? 'text' : 'markdown';
}

/** M1: the window's only row's `content`, or undefined for no row, an absent value or an empty string. */
export function contentOf(rows: readonly SlotRow[]): string | undefined {
  const value = rows[0]?.get('content');
  return typeof value === 'string' && value !== '' ? value : undefined;
}

/** M6: the first `MAX_CONTENT` code units, cut back so a surrogate pair is never split. */
export function clip(text: string): { readonly text: string; readonly truncated: boolean } {
  if (text.length <= MAX_CONTENT) {
    return { text, truncated: false };
  }
  const last = text.charCodeAt(MAX_CONTENT - 1);
  const end = last >= 0xd800 && last <= 0xdbff ? MAX_CONTENT - 1 : MAX_CONTENT;
  return { text: text.slice(0, end), truncated: true };
}

/** Any C0 control, SPACE, DEL or `\`: a browser strips TAB/LF/CR before parsing and reads `\` as `/`. */
function hasUnsafeCodepoint(url: string): boolean {
  for (let i = 0; i < url.length; i++) {
    const c = url.charCodeAt(i);
    if (c <= 0x20 || c === 0x7f || c === 0x5c) {
      return true;
    }
  }
  return false;
}

/**
 * M4, the `https:` branch: an absolute URL the browser itself parses as `https:`. It has a host: `https:`
 * is a special scheme, so `new URL` refuses one without (`https://` throws).
 */
function isHttpsUrl(href: string): boolean {
  if (hasUnsafeCodepoint(href) || !/^https:\/\//i.test(href)) {
    return false;
  }
  try {
    return new URL(href).protocol === 'https:';
  } catch {
    return false;
  }
}

/** M4: a link's normalised `href` may be used if it is `https:` absolute or a same-origin relative path. */
export function isSafeLinkHref(href: string): boolean {
  return isHttpsUrl(href) || isSafeAssetRef(href);
}

/** M5: an image's `src` may be used only if it is a same-origin relative path (ADR-0026). */
export function isSafeImageSrc(src: string): boolean {
  return isSafeAssetRef(src);
}

/** M3: markdown-it marks an aligned cell `style="text-align:<a>"`; only these three are honoured. */
export function cellAlign(style: string | null): 'left' | 'center' | 'right' | undefined {
  switch (style) {
    case 'text-align:left':
      return 'left';
    case 'text-align:center':
      return 'center';
    case 'text-align:right':
      return 'right';
    default:
      return undefined;
  }
}
