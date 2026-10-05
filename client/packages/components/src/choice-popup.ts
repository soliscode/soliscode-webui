/**
 * The value list a **dropdown** affordance opens, for hosts that are not React trees (ADR-0029 §3,
 * #148 slice 1c).
 *
 * React surfaces render a dropdown as an AntD `Select`. The grid cannot: its action cells are pooled
 * and rewritten per row bind, so anything that must survive an open interaction has to live **outside**
 * the cell. This popup is therefore appended to `document.body` and positioned against the anchor —
 * the same shape the row context menu and the grid's own column chooser already use, and for the same
 * reason.
 *
 * **Focus is the interesting part.** Opening moves focus out of the grid root, so the grid's
 * `focusout` exits cell-interaction mode and restores its tab stop. Closing focuses the anchor again,
 * and the grid's `focusin` on an affordance re-enters the mode — so the round trip needs no
 * cooperation from the grid, provided the anchor really is refocused on **every** exit path: select,
 * Escape, Tab, and an outside click. A path that forgets leaves the user on `document.body`.
 */
import { UI_FONT_FAMILY } from '@soliscode/theme';

import { pushEscapeLayer } from './escape-layers.js';
import type { ActionChoice } from './labeled-action.js';

/** How a popup is being closed — see {@link ClosePopup}. */
export interface ClosePopupOptions {
  /**
   * Suppress the owner notification, for a REBUILD — the caller closing and immediately reopening the
   * same list. Notifying would cancel the very request whose reply caused the rebuild.
   */
  silent?: boolean;
  /**
   * Put focus back on the trigger. §7 asks for it by name when an error closes the list, and the grid
   * re-enters cell-interaction mode from an affordance's `focusin` — so without it the keyboard user
   * is left on `document.body` with no way back in.
   */
  restoreFocus?: boolean;
}

/** An open popup. Calling it closes and cleans up; closing twice is a no-op. */
export type ClosePopup = (options?: ClosePopupOptions) => void;

const STYLE_ID = 'sc-choice-popup-styles';

/**
 * The popup's own stylesheet (#226).
 *
 * <p>This package used to ship NO `sc-choice-*` rules at all, deliberately: #119's review made the
 * option separator an inline border rather than a class, noting that "a class here would have been a
 * divider that draws nothing" and that these names were "hooks, not rules". That observation was right
 * and the workaround was right — but the question one level up went unasked, and the container it
 * holds was positioned by JS (`left`/`top` from the anchor's rect) on an element with **no
 * `position`**, so those writes did nothing and the list rendered in normal flow at the end of
 * `<body>`, transparent, nowhere near its anchor.
 *
 * <p><b>Why "hooks for hosts" could not hold.</b> The only production path here is metadata-driven —
 * a `rowActions` entry with `control: "dropdown"` and `placement: "row-inline"`, through
 * `row-inline-actions.ts` and `createInlineAffordance` — and metadata carries no stylesheet hook. So
 * on the only path that reaches this popup there is no host who *can* style it. Shipping rules also
 * makes them OVERRIDABLE, which the inline styles they replace were not.
 *
 * <p>Modelled on `.sc-col-menu`, the grid's other body-appended popover, token for token and fallback
 * for fallback, so the two read as one family and an unthemed host still gets a legible list.
 *
 * <p><b>Every selector is wrapped in `:where()`, so each rule has specificity ZERO</b> (MR review).
 * These are DEFAULTS, and the sheet is injected on first open — which is to say AFTER the host's own
 * stylesheet. Without `:where()` an equal-specificity host rule would lose the tie on source order,
 * purely because of when this package happened to inject: "overridable" would have meant "overridable
 * if you outrank us", which is not what a default is. At zero, anything the host writes wins. Within
 * this sheet the rules are all zero too, so they resolve among themselves by source order — base
 * first, then the state variants, which is the order they are written in.
 */
const STYLES = `
:where(.sc-choice-popup){position:fixed;background:var(--sc-color-bg-elevated, #fff);color:var(--sc-color-text, inherit);border:1px solid var(--sc-color-border, #ccc);box-shadow:0 2px 8px rgba(0,0,0,0.2);z-index:10;padding:4px 0;min-width:120px;font-size:13px;line-height:1.5;font-family:${UI_FONT_FAMILY};font-weight:normal;font-style:normal;max-height:min(50vh,320px);overflow-y:auto}
:where(.sc-choice-option){padding:4px 14px;white-space:nowrap;user-select:none;cursor:pointer}
:where(.sc-choice-option:hover){background:var(--sc-color-selected, #f4f4f4)}
:where(.sc-choice-option[aria-selected="true"]){font-weight:600}
:where(.sc-choice-option[aria-disabled="true"]){color:var(--sc-color-text-disabled, #aaa);cursor:default;opacity:0.5}
:where(.sc-choice-option[aria-disabled="true"]:hover){background:transparent}
:where(.sc-choice-option[data-separator-before="true"]){border-top:1px solid var(--sc-color-border, #ccc)}
:where(.sc-choice-status,.sc-choice-note){padding:4px 14px;white-space:nowrap;color:var(--sc-color-text-secondary, #8c8c8c)}
`;

/**
 * Inject the sheet once per document — keyed off the ANCHOR's document, not the global one.
 *
 * <p>A panel moved to another window (#119) puts its grid in that window's document, so the opener's
 * `document` is the wrong one to style, append to and listen on. That was already true of every other
 * global reference in this module and invisible while the popup rendered nowhere; it stops being
 * invisible the moment the popup is positioned (MR design review).
 */
/**
 * Keep a coordinate inside `[0, max]`. `max` can go NEGATIVE when the list is larger than the
 * viewport, and the lower bound wins — pinning the list to the top/left edge, where the sheet's
 * `overflow-y` makes the rest reachable, rather than pushing its first rows off the opposite edge.
 */
function clamp(value: number, max: number): number {
  return Math.max(0, Math.min(value, max));
}

function injectStyles(doc: Document): void {
  if (doc.getElementById(STYLE_ID) !== null) {
    return;
  }
  const style = doc.createElement('style');
  style.id = STYLE_ID;
  style.textContent = STYLES;
  doc.head.appendChild(style);
}

/**
 * Open the list. Returns a closer, so the caller can dismiss it without knowing how it is built —
 * which is what the affordance needs when its cell is recycled underneath an open list.
 */
export function openChoicePopup(anchor: HTMLElement, choice: ActionChoice): ClosePopup {
  // The ANCHOR's document and view, never the globals: a panel moved to another window (#119) puts
  // its grid — and so this anchor — in that window's document, and the opener's `document` is the
  // wrong one to create in, append to and listen on (MR design review).
  const doc = anchor.ownerDocument;
  // NOT `?? window`. A document with no `defaultView` is detached or inert — there is no viewport it
  // belongs to — so falling back to the ambient one would wire this list's resize/scroll listeners and
  // its placement arithmetic to a viewport the anchor is not in, producing coordinates against the
  // wrong screen (MR review). No view means no clamping and no listeners; the list still opens,
  // positioned naively, which is all that can be meant where there is nothing to be on screen of.
  const view = doc.defaultView;
  injectStyles(doc);
  const list = doc.createElement('div');
  list.className = 'sc-choice-popup';
  list.setAttribute('role', 'listbox');
  // Focusable, because a list can legitimately have NO options: §7's in-flight state renders a busy
  // row and no choices. Key handling is bound to this element, so focus falling out of it (to
  // `document.body`, where the rebuild left it) is a list that cannot be cancelled from the
  // keyboard — the opposite of what §7 promises.
  list.tabIndex = -1;
  const label = anchor.getAttribute('aria-label');
  if (label !== null) {
    list.setAttribute('aria-label', label);
  }

  const options: HTMLElement[] = [];
  let closed = false;
  // The selected row's index among the PICKABLE rows, which is what `options` holds and what the
  // roving focus walks. Indexing `values` instead would drift the moment a list carries a disabled
  // row (ADR-0031): focus would land one row off, and could land on the inert row itself.
  let current = Math.max(
    choice.values
      .filter((option) => option.disabled !== true)
      .findIndex((option) => option.value === choice.value),
    0
  );

  const close = (restoreFocus: boolean, silent = false): void => {
    if (closed) {
      return; // every exit path routes here, and several can race (select + outside mousedown)
    }
    closed = true;
    disposeEscapeLayer();
    doc.removeEventListener('mousedown', onDocMouseDown, true);
    view?.removeEventListener('resize', onReposition, true);
    view?.removeEventListener('scroll', onReposition, true);
    list.remove();
    anchor.setAttribute('aria-expanded', 'false');
    if (restoreFocus) {
      // The grid re-enters cell-interaction mode from its `focusin` on an affordance, so this IS the
      // keyboard user's way back in. Without it they are left on `document.body`.
      anchor.focus();
    }
    // EVERY DISMISSAL tells the owner — including the ones the popup handles itself: Escape, Tab, an
    // outside mousedown. Without this a server-backed list (ADR-0029 §7, #152) kept its request in
    // flight after the user closed it, and a late reply was rebuilt into a list that is gone.
    //
    // A REBUILD is not a dismissal, and must not notify: the caller closes and immediately reopens
    // the same list with resolved values, and telling the owner would cancel the very request whose
    // arrival caused the rebuild. That is not hypothetical — it is what the first version did.
    if (!silent) {
      choice.onClose?.();
    }
  };

  const focusAt = (index: number): void => {
    if (options.length === 0) {
      list.focus();
      return;
    }
    const next = ((index % options.length) + options.length) % options.length;
    options.forEach((el, i) => {
      el.tabIndex = i === next ? 0 : -1;
    });
    current = next;
    options[next]?.focus();
  };

  /** A row that is not a choice: announced, never focusable, never selectable. */
  const statusRow = (className: string, text: string): void => {
    const el = doc.createElement('div');
    el.className = className;
    el.textContent = text;
    // Out of the roving focus deliberately. A status that joined it would be reachable by arrow, and
    // Enter on it would index past the end of `values`.
    el.tabIndex = -1;
    list.appendChild(el);
  };

  if (choice.busy === true) {
    // `aria-live`, not `role="option"`: the answer replaces this row a moment later, and a screen
    // reader should hear that it is waiting rather than be offered a choice it cannot make.
    const el = doc.createElement('div');
    el.className = 'sc-choice-status';
    el.setAttribute('role', 'status');
    el.setAttribute('aria-live', 'polite');
    el.textContent = 'Loading…';
    el.tabIndex = -1;
    list.appendChild(el);
  }

  // While in flight the busy row is the WHOLE list. The resolver already returns no values when it
  // is busy, but the rule belongs at the sink too: a renderer that trusts a distant producer for
  // "never the declared values as a placeholder" is one refactor from showing a list that changes
  // under the user's cursor mid-pick.
  const renderedValues = choice.busy === true ? [] : choice.values;

  renderedValues.forEach((choiceOption) => {
    const value = choiceOption.value;
    const option = doc.createElement('div');
    option.className = 'sc-choice-option';
    if (choiceOption.separatorBefore === true) {
      // The data attribute alone now: #119 drew this border INLINE because "a class here would have
      // been a divider that draws nothing" — this package shipped no `sc-choice-*` rules. That premise
      // is what #226 removed, so the rule draws it and the attribute is what it keys off.
      option.dataset['separatorBefore'] = 'true';
    }
    option.setAttribute('role', 'option');
    option.setAttribute('aria-selected', String(value === choice.value));
    option.dataset['value'] = value;
    if (choiceOption.disabled === true) {
      // Shown but unpickable (ADR-0031). Honoured HERE as well as in the header and the menu because
      // the flag lives on the shared `ChoiceOption`: a renderer that ignored it would let a list say
      // "this would do nothing" on one surface and hand back the pick on another — the two-gate
      // drift this codebase keeps paying for. Out of the roving focus, announced, and inert.
      option.setAttribute('aria-disabled', 'true');
      option.dataset['disabled'] = 'true';
      // The dimming is a RULE now (`[aria-disabled="true"]`), for the same reason as the separator.
    }
    // The LABEL is what a reader sees; the value is what is picked. They are the same string for
    // every declared and server-resolved list, and deliberately not for a framework one (#119).
    option.textContent = choiceOption.label;
    // Every row starts out of the tab order; `focusAt(current)` below sets the one that gets it, and
    // it walks `options`, which holds only the pickable rows. The load-bearing half of this is the
    // `current` computation above — indexing `values` instead put focus one row off, and could put
    // it on an inert row.
    option.tabIndex = -1;
    option.addEventListener('click', () => {
      if (choiceOption.disabled === true) {
        return; // shown, announced, inert — the pick is refused rather than the row hidden
      }
      // Close BEFORE selecting. `onSelect` submits, which re-renders the surface that owns this
      // anchor; closing afterwards would race a cell that may already have been rebound.
      close(true);
      choice.onSelect(value);
    });
    if (choiceOption.disabled !== true) {
      options.push(option); // the roving focus walks pickable rows only
    }
    list.appendChild(option);
  });

  if (choice.truncatedNote !== undefined) {
    // Said out loud. A silently rendered prefix is indistinguishable from a short list, which is the
    // one thing a cap must never be.
    statusRow('sc-choice-note', choice.truncatedNote);
  }

  list.addEventListener('keydown', (event) => {
    switch (event.key) {
      case 'ArrowDown':
        event.preventDefault();
        focusAt(current + 1);
        break;
      case 'ArrowUp':
        event.preventDefault();
        focusAt(current - 1);
        break;
      case 'Home':
        event.preventDefault();
        focusAt(0);
        break;
      case 'End':
        event.preventDefault();
        focusAt(options.length - 1);
        break;
      case 'Enter':
      case ' ':
        event.preventDefault();
        options[current]?.click();
        break;
      case 'Escape':
      case 'Tab':
        // Tab closes rather than moving on: the list is outside the grid's DOM, so tabbing out of it
        // would land somewhere unrelated to where the user was.
        event.preventDefault();
        close(true);
        break;
      default:
        break;
    }
  });

  function onDocMouseDown(event: MouseEvent): void {
    if (list.contains(event.target as Node) || event.target === anchor) {
      return;
    }
    // Restore focus only when the LIST currently holds it. Removing a focused element strands focus
    // on `document.body`, and the grid never re-enters cell-interaction mode from there — so the
    // user would click away from an open list and quietly lose their place in the grid. If the
    // outside target is focusable the browser moves focus there a moment later anyway, so this does
    // not fight them; if it is not, the anchor is a far better resting place than `body`.
    //
    // A first version passed `false` unconditionally, and its test pre-focused an input before the
    // mousedown — which is precisely the case where the restore does not matter.
    close(list.contains(doc.activeElement));
  }

  /**
   * Place the list against its anchor, CLAMPED to the viewport and flipped above when below will not
   * fit (#226).
   *
   * <p>The naive version — left/top straight from the rect — is what this module had, and it was
   * invisible for as long as the list had no `position` to apply it to. The moment it lands on screen
   * the edges matter: a row near the bottom of a grid is exactly where a dropdown opens, and an
   * un-clamped list there opens below the fold with its options unreachable (MR design review). Same
   * for a right-aligned action column against the right edge.
   *
   * <p>Deliberately NOT a collision library: flip vertically, clamp both axes, and let the sheet's
   * `max-height` + `overflow-y` handle a list taller than the viewport. `position: fixed` makes these
   * viewport coordinates, which is what `getBoundingClientRect()` already returns — no scroll offset
   * enters the arithmetic, which is why the capture-phase `scroll` listener only has to re-run this.
   */
  function onReposition(): void {
    const rect = anchor.getBoundingClientRect();
    if (view === null) {
      // No viewport to clamp against (see the `defaultView` note above): place it on the anchor and
      // leave the edges alone rather than inventing a screen.
      list.style.top = `${String(Math.round(rect.bottom))}px`;
      list.style.left = `${String(Math.round(rect.left))}px`;
      return;
    }
    const size = list.getBoundingClientRect();
    const viewportW = view.innerWidth;
    const viewportH = view.innerHeight;
    // Below the anchor by default; above it when below would overflow AND above has more room. The
    // second half matters: with neither side roomy, staying below keeps the usual direction.
    const below = viewportH - rect.bottom;
    const flip = size.height > below && rect.top > below;
    const top = flip ? rect.top - size.height : rect.bottom;
    list.style.top = `${String(Math.round(clamp(top, viewportH - size.height)))}px`;
    list.style.left = `${String(Math.round(clamp(rect.left, viewportW - size.width)))}px`;
  }

  // The popup JOINS the claim stack (escape-layers). Its own Escape handler is bound to the list, so
  // it only ever fires when focus is inside — but a host listening on `document` in the capture phase
  // runs first regardless and would take the key, closing the menu around this list instead of the
  // list. Reachability is not the argument: a dismissable that does not claim is one refactor away
  // from being the innermost thing on screen.
  const disposeEscapeLayer = pushEscapeLayer(() => {
    close(true);
  });
  anchor.setAttribute('aria-expanded', 'true');
  doc.body.appendChild(list);
  onReposition();
  // Capture phase, so a handler that stops propagation on the way up cannot keep the list open — the
  // grid's action cell stops exactly those gestures (grid.ts, the action-cell carve-out).
  doc.addEventListener('mousedown', onDocMouseDown, true);
  view?.addEventListener('resize', onReposition, true);
  view?.addEventListener('scroll', onReposition, true);
  focusAt(current);
  return (options) => {
    close(options?.restoreFocus ?? false, options?.silent ?? false);
  };
}
