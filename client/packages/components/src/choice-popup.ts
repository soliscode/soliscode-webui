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

/**
 * Open the list. Returns a closer, so the caller can dismiss it without knowing how it is built —
 * which is what the affordance needs when its cell is recycled underneath an open list.
 */
export function openChoicePopup(anchor: HTMLElement, choice: ActionChoice): ClosePopup {
  const list = document.createElement('div');
  list.className = 'sc-choice-popup';
  list.setAttribute('role', 'listbox');
  // Focusable, because a list can legitimately have NO options: §7's in-flight state renders a busy
  // row and no choices. Key handling is bound to this element, so focus falling out of it (to
  // `document.body`, where the rebuild left it) is a list that cannot be cancelled from the
  // keyboard — the opposite of what §7 promises.
  list.tabIndex = -1;
  // The font has to be STATED, not inherited (#225). This list is appended to `document.body`, so it is
  // not a descendant of `.sc-grid` and inherits from wherever it lands — which is the document root in
  // the shell, but the HOST's font for a grid embedded in a page that never boots the ThemeEngine. That
  // is the same reason `.sc-col-menu`, the grid's other body-appended popover, asserts the family
  // rather than inheriting it (MR review).
  list.style.fontFamily = UI_FONT_FAMILY;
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
    document.removeEventListener('mousedown', onDocMouseDown, true);
    window.removeEventListener('resize', onReposition, true);
    window.removeEventListener('scroll', onReposition, true);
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
    const el = document.createElement('div');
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
    const el = document.createElement('div');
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
    const option = document.createElement('div');
    option.className = 'sc-choice-option';
    if (choiceOption.separatorBefore === true) {
      // INLINE, not a class. This popup carries no stylesheet of its own — `sc-choice-*` are hooks
      // for tests and hosts, not rules — so a class here would have been a divider that draws
      // nothing. The rule above the framework's "New window…" is the only separator any list has
      // asked for so far (#119).
      option.style.borderTop = '1px solid var(--sc-color-border, #ccc)';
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
      option.style.opacity = '0.5';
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
    close(list.contains(document.activeElement));
  }

  function onReposition(): void {
    const rect = anchor.getBoundingClientRect();
    list.style.left = `${String(Math.round(rect.left))}px`;
    list.style.top = `${String(Math.round(rect.bottom))}px`;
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
  document.body.appendChild(list);
  onReposition();
  // Capture phase, so a handler that stops propagation on the way up cannot keep the list open — the
  // grid's action cell stops exactly those gestures (grid.ts, the action-cell carve-out).
  document.addEventListener('mousedown', onDocMouseDown, true);
  window.addEventListener('resize', onReposition, true);
  window.addEventListener('scroll', onReposition, true);
  focusAt(current);
  return (options) => {
    close(options?.restoreFocus ?? false, options?.silent ?? false);
  };
}
