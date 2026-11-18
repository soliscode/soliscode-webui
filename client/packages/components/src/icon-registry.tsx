import type { ReactElement } from 'react';

import { isSafeAssetRef } from '@soliscode/theme/asset-ref';
import { BUILTIN_ICONS, UNKNOWN_ICON, type BuiltinIcon } from './gen/icons-builtin.js';

/**
 * An icon reference (actions-framework.md): a **named** token resolved through the inline-SVG
 * registry, or a `{ asset }` URL rendered as an image.
 *
 * The named set is **open** (ADR-0030 / #162): any icon in the shipped Phosphor regular set can be
 * named in metadata with no pre-registration and no client release. A name that is in no set falls
 * back to a placeholder glyph (the "you referenced an icon that doesn't exist" signal); an **absent**
 * ref resolves to nothing, so its affordance shows text instead of a placeholder ({@link resolveIcon}).
 */
export type IconRef = string | { asset: string };

/** The name of the fallback glyph used for an unknown icon. */
const FALLBACK = 'unknown';

/** Phosphor's coordinate space. The framework's own hand-drawn 24x24 glyphs are gone (ADR-0030). */
const VIEW_BOX = '0 0 256 256';

/**
 * `name -> path`, the single source of truth for both renderers.
 *
 * Seeded with the built-ins — the glyphs the shell's own chrome draws **before it has connected**
 * (L7), which is why those cannot be lazy — and extended to the complete set by {@link loadIconSet}.
 *
 * The grid renders inline row affordances imperatively (grid.md), not as a React tree, so
 * `resolveIcon`'s `ReactElement` is unusable there. Rather than draw the set twice, the path is the
 * source of truth and each renderer builds from it.
 */
const paths = new Map<string, string>(BUILTIN_ICONS);

/** Built React elements, memoized — 1,512 icons must not be constructed to look one up. */
const elements = new Map<string, ReactElement>();

let loaded = false;
let loading: Promise<void> | undefined;

/**
 * Load the complete icon set (ADR-0030). Idempotent, and safe to call concurrently.
 *
 * **This must be awaited before anything renders a metadata-named icon.** An icon that renders as
 * the `unknown` placeholder for one frame and then corrects itself is indistinguishable from a
 * mistyped name, which is why this is an ordering invariant and not a preload hint.
 *
 * For **metadata-driven** rendering the guarantee is structural, and it lives in `interpret()` in
 * `@soliscode/app-shell`: an `AppModel` cannot be obtained without having awaited this, so no route
 * into metadata-backed UI — including the ETag-cached one, which reaches interpretation with no
 * network wait at all — can outrun the chunk.
 *
 * That is the *only* thing enforced, and the scope is worth stating precisely because the shorter
 * claim is false. {@link resolveIcon} and {@link iconElement} are public and synchronous: a consumer
 * of this package that renders a named icon **outside** the shell's metadata flow can reach one
 * before the chunk lands, and it is that caller's job to await this first. The framework itself
 * never does, because every name it draws unprompted is a {@link builtinIcon}.
 */
export async function loadIconSet(): Promise<void> {
  if (loaded) {
    return;
  }
  loading ??= import('./gen/icons-all.js')
    .then(({ ALL_ICONS }) => {
      for (const [name, path] of ALL_ICONS) {
        // Never overwrite: the built-in aliases and anything registered through
        // `registerIconPath` outrank the generated set, and both were established first.
        if (!paths.has(name)) {
          paths.set(name, path);
        }
      }
      loaded = true;
    })
    // `.catch` rather than `.then`'s second argument, which would see a rejected import but not a
    // handler that threw while reading the module it resolved to.
    //
    // Clearing the latch makes a later call retry rather than reject from a held promise. Be exact
    // about what that buys, because it is less than it looks: a **fetch** failure is recorded in the
    // browser's module map against this specifier, so re-importing it returns the same error and no
    // amount of latch-clearing recovers within the page. What retries is the narrower case where the
    // module resolved and reading it threw.
    //
    // The network case is handled by being loud instead. The only moment this load matters is boot —
    // `interpret` awaits it, so a rejection fails `bootShell`, which shows "Failed to load
    // application definition" instead of an app with no icons. By the time a `METADATA_UPDATE`
    // refresh can call this, boot has already succeeded and it is a no-op.
    .catch((error: unknown) => {
      loading = undefined;
      throw error;
    });
  await loading;
}

/** Whether the complete set has loaded. Exposed so the ordering invariant can be **tested**. */
export function iconSetLoaded(): boolean {
  return loaded;
}

/** A 1em, currentColor inline SVG from a single path — the shape every icon takes. */
function glyph(path: string): ReactElement {
  return (
    <svg
      viewBox={VIEW_BOX}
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

/** The memoized React element for a name, or `undefined` when the name is in no set. */
function elementFor(name: string): ReactElement | undefined {
  const cached = elements.get(name);
  if (cached !== undefined) {
    return cached;
  }
  const path = paths.get(name);
  if (path === undefined) {
    return undefined;
  }
  const built = glyph(path);
  elements.set(name, built);
  return built;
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
      return domGlyph(UNKNOWN_ICON);
    }
    const img = document.createElement('img');
    // nosemgrep: swp-unvalidated-url-sink
    img.src = ref.asset;
    img.alt = '';
    img.setAttribute('aria-hidden', 'true');
    img.style.cssText = 'width:1em;height:1em;display:inline-block;object-fit:contain';
    return img;
  }
  return domGlyph(paths.get(ref) ?? UNKNOWN_ICON);
}

/** A 1em, currentColor inline SVG from a single path — the DOM twin of {@link glyph}. */
function domGlyph(path: string): Element {
  const NS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(NS, 'svg');
  svg.setAttribute('viewBox', VIEW_BOX);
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
 * Register (or override) a named icon by its SVG path, in Phosphor's `0 0 256 256` space.
 *
 * Available to **both** renderers, which is the whole contract: the React-element form that used to
 * sit beside this (`registerIcon`) had no DOM twin, so a registered icon silently became the fallback
 * glyph in a grid row. ADR-0030 retired it rather than keep an extension point that works on one
 * surface out of two.
 *
 * Applications extend the set through `{ asset }` (ADR-0026); this is for the framework's own use,
 * and it outranks the generated set for the same name (see {@link loadIconSet}).
 */
export function registerIconPath(name: string, path: string): void {
  paths.set(name, path);
  elements.delete(name);
}

/**
 * Resolve an icon the **framework itself** names, rather than one metadata named.
 *
 * The type is the point. Chrome renders before the shell connects (L7), and only the built-ins are
 * in the main bundle — so a framework icon named outside {@link BuiltinIcon} would live in the lazy
 * chunk and paint the unknown placeholder until it landed. That is `dialog-window` (#163) in its
 * subtler form: the switcher's map was typed `string`, which let it name a glyph that did not exist,
 * and would equally let one name a glyph that has not arrived yet.
 *
 * It also returns a non-optional element: a built-in is present by construction.
 */
export function builtinIcon(name: BuiltinIcon): ReactElement {
  return elementFor(name) ?? glyph(UNKNOWN_ICON);
}

/**
 * Resolve an icon ref to a renderable element, or `undefined` when there is nothing to render:
 *  - a named icon from the open set; a name in **no** set resolves to the fallback glyph (a metadata
 *    typo signal — the token was asked for but doesn't exist);
 *  - a `{ asset }` rendered as an `<img>` (the browser fetches it — metadata is **never** injected as raw
 *    HTML);
 *  - `undefined` for an **absent** ref, so the caller shows text rather than a placeholder glyph.
 *
 * A name is a **lookup key, never markup** (ADR-0030): a metadata-derived string only ever indexes a
 * `Map`, so there is no sink for it to escape into.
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
      return elementFor(FALLBACK) ?? glyph(UNKNOWN_ICON);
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
  return elementFor(ref) ?? elementFor(FALLBACK) ?? glyph(UNKNOWN_ICON);
}
