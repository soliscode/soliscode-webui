import type { ReactElement } from 'react';

import { isSafeAssetRef } from './asset-ref.js';

/**
 * An icon reference (actions-framework.md): a **named** token resolved through the built-in inline-SVG
 * registry (or one added via {@link registerIcon}), or a `{ asset }` URL rendered as an image. There is
 * deliberately **no `@ant-design/icons` dependency** — named icons are small inline SVGs. A named token
 * that isn't registered falls back to a placeholder glyph (the "you referenced an icon that doesn't
 * exist" signal); an **absent** ref resolves to nothing, so its affordance shows text instead of a
 * placeholder ({@link resolveIcon}).
 */
export type IconRef = string | { asset: string };

/** The name of the fallback glyph used for an unknown/absent icon. */
const FALLBACK = 'unknown';

const registry = new Map<string, ReactElement>();

/**
 * The built-ins' raw path data, so the SAME glyph can be built as DOM as well as React.
 *
 * The grid renders inline row affordances imperatively (grid.md) — it is not a React tree — and
 * `resolveIcon` returns a `ReactElement`, which is unusable there. Rather than draw the built-in set
 * twice, the path is the source of truth and each renderer builds from it. A custom icon registered
 * through {@link registerIcon} supplies a React element and no path, so it degrades to the fallback
 * glyph in a DOM context; stated rather than silently rendered blank.
 */
const paths = new Map<string, string>();

/** A 1em, currentColor inline SVG from a single path — the shape all built-in icons take. */
function glyph(path: string): ReactElement {
  return (
    <svg
      viewBox="0 0 24 24"
      width="1em"
      height="1em"
      fill="currentColor"
      aria-hidden="true"
      focusable="false"
    >
      <path d={path} />
    </svg>
  );
}

/** Seed a built-in: one path, registered for both renderers. */
function builtin(name: string, path: string): void {
  paths.set(name, path);
  registry.set(name, glyph(path));
}

/**
 * The DOM counterpart of {@link resolveIcon}, for imperative hosts (the grid's inline row affordances).
 *
 * Same rules, same fallbacks, same `isSafeAssetRef` guard on `{ asset }` — deliberately, because two
 * renderers that disagree about which refs are safe would be a security hole in the one that is laxer.
 */
export function iconElement(ref: IconRef | undefined): Element | undefined {
  if (ref === undefined) {
    return undefined;
  }
  if (typeof ref === 'object') {
    if (!isSafeAssetRef(ref.asset)) {
      return domGlyph(FALLBACK_PATH);
    }
    const img = document.createElement('img');
    // nosemgrep: swp-unvalidated-url-sink
    img.src = ref.asset;
    img.alt = '';
    img.setAttribute('aria-hidden', 'true');
    img.style.cssText = 'width:1em;height:1em;display:inline-block;object-fit:contain';
    return img;
  }
  return domGlyph(paths.get(ref) ?? FALLBACK_PATH);
}

/** A 1em, currentColor inline SVG from a single path — the DOM twin of {@link glyph}. */
function domGlyph(path: string): Element {
  const NS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('width', '1em');
  svg.setAttribute('height', '1em');
  svg.setAttribute('fill', 'currentColor');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  const node = document.createElementNS(NS, 'path');
  node.setAttribute('d', path);
  svg.appendChild(node);
  return svg;
}

/**
 * Register (or override) a named icon. The framework seeds a small built-in set below; apps/custom views
 * extend it. Registering over a built-in name replaces it.
 */
export function registerIcon(name: string, icon: ReactElement): void {
  registry.set(name, icon);
  // Drop any path this name had. Overriding a built-in with a React element leaves DOM hosts (the
  // grid's inline row affordances) unable to draw it — and continuing to draw the OLD built-in there
  // would be worse than the fallback glyph, because two surfaces would show different icons for the
  // same token with nothing to indicate it. The fallback is this registry's existing "you referenced
  // an icon that isn't available" signal; see `registerIconPath` for one that works in both.
  paths.delete(name);
}

/**
 * Register a named icon by its SVG path — available to both renderers.
 *
 * The path-based form is what an app should use for an icon that may appear in a grid row:
 * {@link registerIcon} takes a React element, which a DOM host cannot render.
 */
export function registerIconPath(name: string, path: string): void {
  builtin(name, path);
}

/**
 * Resolve an icon ref to a renderable element, or `undefined` when there is nothing to render:
 *  - a named built-in/registered SVG; an **unregistered** name resolves to the fallback glyph (a metadata
 *    typo signal — the token was asked for but doesn't exist);
 *  - a `{ asset }` rendered as an `<img>` (the browser fetches it — metadata is **never** injected as raw
 *    HTML);
 *  - `undefined` for an **absent** ref, so the caller shows text rather than a placeholder glyph.
 */
export function resolveIcon(ref: IconRef | undefined): ReactElement | undefined {
  if (ref === undefined) {
    return undefined;
  }
  if (typeof ref === 'object') {
    // ADR-0026 (#141): `asset` is metadata-supplied, so it is checked before it can become a request.
    // This is the CLIENT half of one rule — the server refuses to publish an unsafe ref, this refuses
    // to render one, and CSP `img-src 'self'` bounds whatever both miss. The two halves are pinned
    // against each other by `metadata/vectors/assets/asset-refs.json`.
    //
    // An unsafe ref falls back to the GLYPH rather than to nothing: it is a metadata mistake, and the
    // glyph is already this registry's "you referenced an icon that doesn't exist" signal. Returning
    // undefined would show text instead, silently, which is the harder failure to notice.
    if (!isSafeAssetRef(ref.asset)) {
      return registry.get(FALLBACK) ?? glyph(FALLBACK_PATH);
    }
    // Still suppressed, and the reason has changed: `swp-unvalidated-url-sink` is an exact-shape
    // matcher with no taint analysis (it says so itself), so it cannot see the guard above — it flags
    // any non-literal `src`. The suppression now asserts "validated on the line above" rather than
    // #141's "unfixed, tracked". Removing the guard reintroduces the finding it was written for.
    // nosemgrep: swp-unvalidated-url-sink
    return (
      <img
        src={ref.asset}
        alt=""
        aria-hidden="true"
        style={{ width: '1em', height: '1em', display: 'inline-block', objectFit: 'contain' }}
      />
    );
  }
  return registry.get(ref) ?? registry.get(FALLBACK) ?? glyph(FALLBACK_PATH);
}

// A curated built-in set (Material-style 24x24 paths) covering the chrome + common actions. Extend via
// registerIcon; unknown names degrade to the fallback.
const FALLBACK_PATH =
  'M12 2a10 10 0 100 20 10 10 0 000-20zm0 3a2 2 0 110 4 2 2 0 010-4zm0 6a1 1 0 011 1v5a1 1 0 01-2 0v-5a1 1 0 011-1z';

registry.set(FALLBACK, glyph(FALLBACK_PATH));
builtin(
  'settings',
  'M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58a.5.5 0 00.12-.61l-1.92-3.32a.5.5 0 ' +
    '00-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54a.49.49 0 00-.48-.41h-3.84a.49.49 0 00-.47.41l' +
    '-.36 2.54c-.59.24-1.13.56-1.62.94l-2.39-.96a.5.5 0 00-.59.22L2.74 8.87a.5.5 0 00.12.61l2.03 1.58c-.05.3' +
    '-.07.62-.07.94 0 .32.02.64.07.94l-2.03 1.58a.5.5 0 00-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38' +
    ' 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l' +
    '2.39.96c.22.08.47 0 .59-.22l1.92-3.32a.5.5 0 00-.12-.61l-2.03-1.58zM12 15.6A3.6 3.6 0 1112 8.4a3.6 3.6 0 ' +
    '010 7.2z'
);
builtin(
  'palette',
  'M12 2C6.49 2 2 6.49 2 12s4.49 10 10 10c1.38 0 2.5-1.12 2.5-2.5 0-.61-.23-1.2-.64-1.67a.51.51 0 01-.13-.33c' +
    '0-.28.22-.5.5-.5H16c3.31 0 6-2.69 6-6 0-4.96-4.49-9-10-9zM6.5 13a1.5 1.5 0 110-3 1.5 1.5 0 010 3zm3-4a1.5 ' +
    '1.5 0 110-3 1.5 1.5 0 010 3zm5 0a1.5 1.5 0 110-3 1.5 1.5 0 010 3zm3 4a1.5 1.5 0 110-3 1.5 1.5 0 010 3z'
);
builtin(
  'bell',
  'M12 22c1.1 0 2-.9 2-2h-4c0 1.1.89 2 2 2zm6-6v-5c0-3.07-1.64-5.64-4.5-6.32V4a1.5 1.5 0 00-3 0v.68C7.63 5.36 6 ' +
    '7.92 6 11v5l-2 2v1h16v-1l-2-2z'
);
builtin(
  // A filled square: "stop this", the conventional transport glyph. Distinct from `close` (an X,
  // "dismiss this") — a row affordance that terminates something is not a dismissal.
  'stop',
  'M6 6h12v12H6z'
);
builtin('trash', 'M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z');
builtin(
  'refresh',
  'M17.65 6.35A7.96 7.96 0 0012 4a8 8 0 108 8h-2a6 6 0 11-6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z'
);
builtin('play', 'M8 5v14l11-7z');
builtin('pause', 'M6 5h4v14H6zm8 0h4v14h-4z');
builtin(
  'table',
  'M3 3h18v18H3V3zm2 2v4h6V5H5zm8 0v4h6V5h-6zM5 11v4h6v-4H5zm8 0v4h6v-4h-6zM5 17v2h6v-2H5zm8 0v2h6v-2h-6z'
);
builtin(
  'save',
  'M17 3H5c-1.11 0-2 .9-2 2v14c0 1.1.89 2 2 2h14c1.1 0 2-.9 2-2V7l-4-4zm-5 16a3 3 0 110-6 3 3 0 010 6zm3-10H5V5h10v4z'
);
builtin(
  'close',
  'M18.3 5.71L12 12.01 5.71 5.71 4.29 7.13 10.59 13.43l-6.3 6.29 1.42 1.42L12 14.84l6.29 6.3 1.42-1.42-6.3-6.29 6.3-6.29z'
);
// `more` — a horizontal ellipsis (⋯), the overflow-menu affordance (ADR-0019 panel-header/view-toolbar
// overflow, #70): three dots so it reads as "more actions" rather than any specific verb.
builtin(
  'more',
  'M6 10a2 2 0 100 4 2 2 0 000-4zm6 0a2 2 0 100 4 2 2 0 000-4zm6 0a2 2 0 100 4 2 2 0 000-4z'
);
// `plus` — the add affordance (ADR-0022 `add-panel` builtin: the topbar's Add Panel control).
// Toggle-idiom glyphs (ADR-0029 §1): a toggle declares `icons: { on, off }`, and until these existed
// the built-in set had no pair that reads as a state — every toggle would have needed an asset ref, which
// is the "declared but not usable out of the box" shape this framework keeps tripping over.
builtin('check', 'M9 16.2L4.8 12l-1.4 1.4L9 19 21 7l-1.4-1.4L9 16.2z');
builtin(
  'eye',
  'M12 5c-5 0-9 4.5-9 7s4 7 9 7 9-4.5 9-7-4-7-9-7zm0 12a5 5 0 110-10 5 5 0 010 10zm0-8a3 3 0 100 6 3 3 0 000-6z'
);
builtin(
  'eye-off',
  'M2.1 3.5L3.5 2.1l18.4 18.4-1.4 1.4-3.3-3.3A10.6 10.6 0 0112 19c-5 0-9-4.5-9-7 0-1.5 1.4-3.6 3.6-5.3L2.1 3.5zm6 6A5 5 0 0012 17c1 0 2-.3 2.8-.9l-1.5-1.5a3 3 0 01-4-4L8.1 9.5zM12 5c5 0 9 4.5 9 7 0 1.1-.8 2.6-2.2 4L15.9 13A5 5 0 0011 8.1L8.9 6c1-.6 2-1 3.1-1z'
);

builtin('plus', 'M11 5h2v6h6v2h-6v6h-2v-6H5v-2h6V5z');
builtin(
  // A pushpin — the settings rows' pin toggle (#160). Distinct from the grid's column-pin
  // affordance, which is a chevron: that pins a column to an edge, this pins a control to a surface.
  'pin',
  'M16 9V4h1a1 1 0 000-2H7a1 1 0 000 2h1v5c0 1.66-1.34 3-3 3v2h5.97v7l1 1 1-1v-7H19v-2c-1.66 0-3-1.34-3-3z'
);
// Dialog present-as switcher glyphs (ADR-0022 dialogs.md): a centered pane (floating), a pane
// docked to either edge (the drawers). `dialog-window` joins in slice 4 with the window host.
builtin('dialog-floating', 'M5 7h14v10H5V7zm2 2v6h10V9H7z');
builtin('dialog-drawer-right', 'M4 5h16v14H4V5zm2 2v10h7V7H6zm9 0v10h3V7h-3z');
builtin('dialog-drawer-left', 'M4 5h16v14H4V5zm2 2v10h3V7H6zm5 0v10h7V7h-7z');
