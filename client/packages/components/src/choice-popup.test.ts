import { afterEach, describe, expect, it, vi } from 'vitest';

import { openChoicePopup } from './choice-popup.js';
import { UI_FONT_FAMILY } from '@soliscode/theme';
import { plainOptions } from './labeled-action.js';

/** An anchor in the document, so focus moves are real. */
function anchor(): HTMLButtonElement {
  const el = document.createElement('button');
  el.type = 'button';
  el.setAttribute('aria-label', 'Venue');
  document.body.appendChild(el);
  return el;
}

const list = (): HTMLElement | null => document.body.querySelector('.sc-choice-popup');
/** The sheet the popup injects (#226) — where its rules live now that it ships some. */
const styleSheetText = (): string =>
  document.getElementById('sc-choice-popup-styles')?.textContent ?? '';
const options = (): HTMLElement[] => [
  ...document.querySelectorAll<HTMLElement>('.sc-choice-option'),
];

afterEach(() => {
  document.body.replaceChildren();
});

describe('openChoicePopup (ADR-0029 §3, slice 1c)', () => {
  it('renders a listbox on the BODY, not inside the anchor', () => {
    // The grid's action cells are pooled and rewritten per row bind, so anything that must survive an
    // open interaction cannot live in the cell.
    const el = anchor();
    openChoicePopup(el, { values: plainOptions(['LSE', 'XETR']), onSelect: vi.fn() });
    expect(list()?.parentElement).toBe(document.body);
    expect(el.contains(list())).toBe(false);
    expect(options().map((o) => o.textContent)).toEqual(['LSE', 'XETR']);
  });

  it('marks the current value selected and opens focus on it', () => {
    const el = anchor();
    openChoicePopup(el, {
      values: plainOptions(['LSE', 'XETR', 'BATS']),
      value: 'XETR',
      onSelect: vi.fn(),
    });
    const [lse, xetr] = options();
    expect(xetr?.getAttribute('aria-selected')).toBe('true');
    expect(lse?.getAttribute('aria-selected')).toBe('false');
    expect(document.activeElement).toBe(xetr); // not the first option — the CURRENT one
  });

  it('shows a DISABLED option, refuses the pick, and keeps it out of the roving focus (ADR-0031)', () => {
    // The third renderer of the shared `ChoiceOption`. The header and the menu both honour the flag;
    // a renderer that ignored it would let one surface say "this would do nothing" and another hand
    // back the pick — the two-gate drift this codebase keeps paying for.
    const onSelect = vi.fn();
    const el = anchor();
    openChoicePopup(el, {
      values: [
        { value: 'i-a', label: 'Watchlist', disabled: true },
        { value: 'i-b', label: 'Blotter' },
      ],
      value: 'i-b',
      onSelect,
    });

    const [inert, pickable] = options();
    expect(inert?.getAttribute('aria-disabled')).toBe('true');
    inert?.click();
    expect(onSelect).not.toHaveBeenCalled();

    // Out of the tab order, and focus opened on the pickable row rather than one index off — the
    // selected value's position among the PICKABLE rows is what the roving focus walks.
    expect(inert?.tabIndex).toBe(-1);
    expect(document.activeElement).toBe(pickable);

    pickable?.click();
    expect(onSelect).toHaveBeenCalledWith('i-b');
  });

  it('says the anchor is expanded, and un-says it on close', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['LSE']), onSelect: vi.fn() });
    expect(el.getAttribute('aria-expanded')).toBe('true');
    close();
    expect(el.getAttribute('aria-expanded')).toBe('false');
    expect(list()).toBeNull();
  });

  it('selects on click, closing FIRST and restoring focus to the anchor', () => {
    // Closing first is deliberate: `onSelect` submits, which re-renders the surface owning this
    // anchor — closing afterwards would race a cell that may already have been rebound.
    const el = anchor();
    const onSelect = vi.fn(() => {
      expect(list()).toBeNull(); // already closed by the time the caller runs
    });
    openChoicePopup(el, { values: plainOptions(['LSE', 'XETR']), onSelect });
    options()[1]?.click();
    expect(onSelect).toHaveBeenCalledWith('XETR');
    expect(document.activeElement).toBe(el);
  });

  it('roves with arrows and wraps at both ends', () => {
    const el = anchor();
    openChoicePopup(el, { values: plainOptions(['A', 'B', 'C']), onSelect: vi.fn() });
    const key = (k: string): void => {
      list()?.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true }));
    };
    key('ArrowDown');
    expect(document.activeElement).toBe(options()[1]);
    key('ArrowUp');
    key('ArrowUp'); // past the start
    expect(document.activeElement).toBe(options()[2]);
    key('End');
    expect(document.activeElement).toBe(options()[2]);
    key('Home');
    expect(document.activeElement).toBe(options()[0]);
  });

  it('exactly one option is the tab stop', () => {
    const el = anchor();
    openChoicePopup(el, { values: plainOptions(['A', 'B', 'C']), onSelect: vi.fn() });
    expect(options().filter((o) => o.tabIndex === 0)).toHaveLength(1);
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(options().filter((o) => o.tabIndex === 0)).toHaveLength(1);
  });

  it('Enter selects the roved option', () => {
    const el = anchor();
    const onSelect = vi.fn();
    openChoicePopup(el, { values: plainOptions(['A', 'B']), onSelect });
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    expect(onSelect).toHaveBeenCalledWith('B');
  });

  it('Escape and Tab both close and BOTH return focus to the anchor', () => {
    // The grid re-enters cell-interaction mode from its `focusin` on an affordance, so this is the
    // keyboard user's way back in. A path that forgets leaves them on document.body.
    for (const key of ['Escape', 'Tab']) {
      const el = anchor();
      openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
      list()?.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }));
      expect(list()).toBeNull();
      expect(document.activeElement).toBe(el);
      document.body.replaceChildren();
    }
  });

  it('an outside click on a NON-focusable target still returns focus to the anchor', () => {
    // The real failure path. Removing the focused option strands focus on `document.body`, and the
    // grid never re-enters cell-interaction mode from there — so the user clicks away from an open
    // list and quietly loses their place. My first version of this test pre-focused an input before
    // the mousedown, which is exactly the case where the restore does not matter, and it passed with
    // the restore hard-coded off.
    const el = anchor();
    const plain = document.createElement('div');
    document.body.appendChild(plain);
    openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    plain.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
    expect(document.activeElement).toBe(el);
  });

  it('an outside click does NOT fight a target that takes focus itself', () => {
    const el = anchor();
    const elsewhere = document.createElement('input');
    document.body.appendChild(elsewhere);
    openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    elsewhere.focus(); // the browser has already moved focus off the list
    elsewhere.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
    expect(document.activeElement).toBe(elsewhere);
  });

  it('dismisses through a handler that stops propagation', () => {
    // The grid's action cell stops mousedown/click/dblclick/contextmenu on the way up. A bubble-phase
    // document listener would never see the outside click, and the list would stay open forever.
    const el = anchor();
    const shield = document.createElement('div');
    shield.addEventListener('mousedown', (e) => {
      e.stopPropagation();
    });
    document.body.appendChild(shield);
    openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    shield.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
  });

  it('closing twice is a no-op, and the select path cannot double-close', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    options()[0]?.click(); // closes via select
    expect(() => {
      close();
    }).not.toThrow();
    expect(list()).toBeNull();
  });

  it('releases its document and window listeners on close', () => {
    // Left attached, each popup ever opened keeps a closure over its anchor alive and re-runs on every
    // later outside click. The listeners are the thing to assert: closing is idempotent, so the
    // *behaviour* after a leak is identical — which is exactly why an unreleased listener is invisible
    // to a behavioural test. (My first version of this spied on `document.body.contains`, which this
    // popup never calls; it passed with the release deleted.)
    const el = anchor();
    const offDoc = vi.spyOn(document, 'removeEventListener');
    const offWin = vi.spyOn(window, 'removeEventListener');
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    close();
    expect(offDoc).toHaveBeenCalledWith('mousedown', expect.any(Function), true);
    expect(offWin).toHaveBeenCalledWith('resize', expect.any(Function), true);
    expect(offWin).toHaveBeenCalledWith('scroll', expect.any(Function), true);
    offDoc.mockRestore();
    offWin.mockRestore();
  });
});

describe('onClose — who is told when the list goes away (ADR-0029 §7, #152)', () => {
  const choiceWith = (onClose: () => void) => ({
    values: plainOptions(['A', 'B']),
    onSelect: () => undefined,
    onClose,
  });

  it('tells the owner when the USER dismisses with Escape', () => {
    // A server-backed list keeps a request in flight; dismissing it has to cancel, or a late reply
    // is rebuilt into a list that is gone.
    const onClose = vi.fn();
    openChoicePopup(anchor(), choiceWith(onClose));
    (list() as HTMLElement).dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })
    );
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('tells the owner on an outside mousedown', () => {
    const onClose = vi.fn();
    openChoicePopup(anchor(), choiceWith(onClose));
    document.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('does NOT tell the owner on a silent close — a rebuild is not a dismissal', () => {
    // The caller closes and immediately reopens the same list with resolved values. Notifying would
    // cancel the very request whose arrival caused the rebuild: `onOpen` asks, the redraw sees
    // `busy` change, this closes, the owner cancels, the answer is dropped. Two fixes, each right
    // alone, wrong together.
    const onClose = vi.fn();
    const close = openChoicePopup(anchor(), choiceWith(onClose));
    close({ silent: true });
    expect(onClose).not.toHaveBeenCalled();
    expect(list()).toBeNull(); // it really did close
  });

  it('tells the owner on an ordinary programmatic close', () => {
    const onClose = vi.fn();
    const close = openChoicePopup(anchor(), choiceWith(onClose));
    close();
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});

describe('§7 in-flight and truncation are things the user can SEE (#152)', () => {
  const status = (): HTMLElement | null => document.body.querySelector('.sc-choice-status');
  const note = (): HTMLElement | null => document.body.querySelector('.sc-choice-note');

  it('renders a busy row while in flight, instead of an empty box', () => {
    // §7's own words, already on `ActionChoice.busy`: "one non-selectable busy row". The list opens
    // with the declared values, the reply's BUSY state rebuilds it with none, and this renderer drew
    // nothing at all — a white rectangle, for the whole round trip.
    openChoicePopup(anchor(), { values: plainOptions([]), busy: true, onSelect: () => undefined });
    expect(status()).not.toBeNull();
    expect(options()).toHaveLength(0); // a status is not a choice
  });

  it('keeps focus INSIDE the list while busy, so Escape can still cancel', () => {
    // The popup's key handling is bound to the list. With no options, `focusAt` had nothing to focus
    // and focus fell to `document.body` on the rebuild — leaving a list that cannot be dismissed
    // from the keyboard at all, which is the opposite of §7's "Escape cancels".
    const el = anchor();
    el.focus();
    openChoicePopup(el, { values: plainOptions([]), busy: true, onSelect: () => undefined });
    expect(list()?.contains(document.activeElement)).toBe(true);
  });

  it('can still be cancelled from the keyboard while busy', () => {
    const onClose = vi.fn();
    openChoicePopup(anchor(), {
      values: plainOptions([]),
      busy: true,
      onSelect: () => undefined,
      onClose,
    });
    (list() as HTMLElement).dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })
    );
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(list()).toBeNull();
  });

  it('says out loud that the list was truncated', () => {
    openChoicePopup(anchor(), {
      values: plainOptions(['A', 'B']),
      truncatedNote: 'showing the first 500',
      onSelect: () => undefined,
    });
    expect(note()?.textContent).toBe('showing the first 500');
    expect(options()).toHaveLength(2); // the note is not one of them
  });

  it('leaves arrow navigation over the VALUES only', () => {
    // A status or note row that joined the roving focus would be reachable, and Enter on it would
    // index past the end of `values`.
    openChoicePopup(anchor(), {
      values: plainOptions(['A', 'B']),
      truncatedNote: 'more',
      onSelect: () => undefined,
    });
    expect(options()).toHaveLength(2);
    expect(note()?.tabIndex).toBe(-1);
  });

  it('while BUSY the busy row is the whole list, even if values are handed to it', () => {
    // §7: in flight is "one non-selectable busy row", never the declared values as a placeholder —
    // a list that changes under the user's cursor mid-pick is worse than a bare one. The resolver
    // already returns no values while busy; the rule belongs at the sink as well, because a renderer
    // that trusts a distant producer for this is one refactor from breaking it.
    openChoicePopup(anchor(), {
      values: plainOptions(['A', 'B']),
      busy: true,
      onSelect: () => undefined,
    });
    expect(status()).not.toBeNull();
    expect(status()?.tabIndex).toBe(-1);
    expect(options()).toHaveLength(0);
  });

  it('draws no busy row when nothing is in flight', () => {
    openChoicePopup(anchor(), { values: plainOptions(['A']), onSelect: () => undefined });
    expect(status()).toBeNull();
    expect(note()).toBeNull();
  });
});

describe('restoreFocus is the caller’s call (§7’s "focus returns to the trigger")', () => {
  it('leaves focus alone by default, so a rebuild does not fight the list it is about to reopen', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: () => undefined });
    close();
    expect(document.activeElement).not.toBe(el);
  });

  it('puts focus back on the trigger when asked — the grid re-enters cell mode from there', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: () => undefined });
    close({ restoreFocus: true });
    expect(document.activeElement).toBe(el);
  });

  it('renders the LABEL and selects by the VALUE, which are not always the same string', () => {
    // The whole point of the option type (#119): a window id reads as a window name. Matching on the
    // displayed string instead would make two windows holding the same panels one entry.
    const onSelect = vi.fn();
    const el = document.createElement('div');
    document.body.appendChild(el);
    openChoicePopup(el, {
      values: [
        { value: 'w1', label: 'Main window — Prices' },
        { value: 'w2', label: 'Blotter', separatorBefore: true },
      ],
      onSelect,
    });
    const options = [...document.querySelectorAll('.sc-choice-option')];
    expect(options.map((o) => o.textContent)).toEqual(['Main window — Prices', 'Blotter']);
    expect(options.map((o) => (o as HTMLElement).dataset['value'])).toEqual(['w1', 'w2']);
    // The separator is a RULE now, keyed off the data attribute. It was an inline border because this
    // package shipped no `sc-choice-*` rules (#119) — the premise #226 removed, along with the
    // container's missing `position`, which is what made every one of those rules necessary.
    expect((options[1] as HTMLElement).dataset['separatorBefore']).toBe('true');
    expect(styleSheetText()).toContain('[data-separator-before="true"]){border-top:');
    (options[1] as HTMLElement).click();
    expect(onSelect).toHaveBeenCalledWith('w2');
    document.body.replaceChildren();
  });
});

/**
 * The popup is appended to `document.body`, so it is not a descendant of `.sc-grid` and inherits from
 * wherever it lands — the document root inside the shell, but the HOST's font for a grid embedded in a
 * page that never boots the ThemeEngine. Same reason `.sc-col-menu` asserts the family (MR review).
 */
describe('openChoicePopup font (#225)', () => {
  it('states the UI font rather than inheriting it', () => {
    const close = openChoicePopup(anchor(), {
      values: plainOptions(['LSE', 'XETR']),
      onSelect: vi.fn(),
    });
    // In the SHEET since #226, not inline. Same reason either way: the list is appended to the body,
    // so it is not a descendant of `.sc-grid` and inherits from wherever it lands — the document root
    // in the shell, the HOST's font for a grid on a page that never boots the ThemeEngine.
    expect(styleSheetText()).toContain(`font-family:${UI_FONT_FAMILY}`);
    close();
  });
});

/**
 * #226: the popup is positioned by JS and had no `position` to apply it to, because this package
 * shipped no `sc-choice-*` rules at all — deliberately (#119), and correctly as far as that went: the
 * separator was made an inline border for exactly this reason. What went unasked is what made the
 * CONTAINER visible, so `left`/`top` wrote to a statically-positioned element and did nothing.
 *
 * jsdom computes no layout, so these pin the rules and the arithmetic; the e2e pins the result.
 */
describe('the popup ships its own stylesheet (#226)', () => {
  const sheet = (): string => styleSheetText();

  it('positions the container, which is what makes its left/top writes do anything', () => {
    const close = openChoicePopup(anchor(), { values: plainOptions(['A']), onSelect: vi.fn() });
    expect(sheet()).toContain(':where(.sc-choice-popup){position:fixed');
    // Without a stacking position it would also paint under the grid it opens over.
    expect(sheet()).toMatch(/:where\(\.sc-choice-popup\)\{[^}]*z-index:/);
    close();
  });

  /** A list taller than the viewport must scroll, not run off the bottom with its rows unreachable. */
  it('caps its height and scrolls', () => {
    const close = openChoicePopup(anchor(), { values: plainOptions(['A']), onSelect: vi.fn() });
    expect(sheet()).toMatch(/:where\(\.sc-choice-popup\)\{[^}]*max-height:/);
    expect(sheet()).toMatch(/:where\(\.sc-choice-popup\)\{[^}]*overflow-y:auto/);
    close();
  });

  /** Injected once per document, like every other sheet in this package. */
  it('injects once', () => {
    const a = openChoicePopup(anchor(), { values: plainOptions(['A']), onSelect: vi.fn() });
    a();
    const b = openChoicePopup(anchor(), { values: plainOptions(['B']), onSelect: vi.fn() });
    expect(document.querySelectorAll('#sc-choice-popup-styles')).toHaveLength(1);
    b();
  });

  /**
   * Into the ANCHOR's document. A panel moved to another window (#119) puts its grid in that window,
   * and the opener's `document` is the wrong one to style, create in, append to and listen on — which
   * was true of every global reference here and invisible while the popup rendered nowhere.
   *
   * <p>What this does and does not prove (MR review): `createHTMLDocument()` has
   * `defaultView === null`, so it is an INERT document, not a second window. It pins the document
   * threading — create, inject, append — and the no-view case below pins what a missing view must not
   * do. A real moved-window `defaultView` is only reachable end to end.
   */
  it("uses the anchor's document, not the global one", () => {
    const other = document.implementation.createHTMLDocument('dialog window');
    const el = other.createElement('button');
    other.body.appendChild(el);

    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });

    expect(other.querySelector('.sc-choice-popup')).not.toBeNull();
    expect(other.getElementById('sc-choice-popup-styles')).not.toBeNull();
    // ...and it did not reach into this document on the way.
    expect(document.querySelector('.sc-choice-popup')).toBeNull();
    close();
  });
});

/**
 * The placement arithmetic (#226). jsdom reports zero-size rects, so each case stubs the two rects and
 * the viewport — the point is the DECISION (flip? clamp?), which is pure arithmetic over those inputs.
 */
/**
 * An inert document has NO viewport, so the ambient one must not be borrowed (MR review). The first
 * version wrote `doc.defaultView ?? window`, which wired this list's resize/scroll listeners and its
 * clamping to a viewport the anchor is not in — coordinates against the wrong screen.
 */
describe('a document with no view (#226, MR review)', () => {
  it('does not borrow the ambient window', () => {
    const other = document.implementation.createHTMLDocument('inert');
    expect(other.defaultView).toBeNull();
    const el = other.createElement('button');
    other.body.appendChild(el);
    const added = vi.spyOn(window, 'addEventListener');

    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });

    const types = added.mock.calls.map(([type]) => type);
    expect(types).not.toContain('resize');
    expect(types).not.toContain('scroll');
    // ...and it still opens, placed on the anchor rather than throwing.
    expect(other.querySelector('.sc-choice-popup')).not.toBeNull();
    added.mockRestore();
    close();
  });
});

/**
 * The defaults are specificity ZERO, so a host's own rule wins (MR review).
 *
 * The sheet is injected on first open, i.e. AFTER the host's stylesheet — so without `:where()` an
 * equal-specificity host rule would lose the tie on source order, purely because of when this package
 * happened to inject. "Overridable" would have meant "overridable if you outrank us".
 */
describe('the defaults are overridable (#226, MR review)', () => {
  it('lets an equal-specificity host rule win', () => {
    const hostSheet = document.createElement('style');
    hostSheet.textContent = '.sc-choice-popup{background:rgb(1, 2, 3);}';
    document.head.appendChild(hostSheet);

    const close = openChoicePopup(anchor(), { values: plainOptions(['A']), onSelect: vi.fn() });
    const popup = list() as HTMLElement;
    expect(getComputedStyle(popup).backgroundColor).toBe('rgb(1, 2, 3)');
    expect(styleSheetText()).toContain(':where(.sc-choice-popup){');
    close();
    hostSheet.remove();
  });
});

describe('placement: clamped to the viewport, flipped when below will not fit (#226)', () => {
  const place = (opts: {
    anchorRect: { left: number; top: number; bottom: number };
    listSize: { width: number; height: number };
    viewport: { w: number; h: number };
  }): { left: number; top: number } => {
    const el = anchor();
    el.getBoundingClientRect = () => ({
      left: opts.anchorRect.left,
      top: opts.anchorRect.top,
      bottom: opts.anchorRect.bottom,
      right: opts.anchorRect.left,
      width: 0,
      height: opts.anchorRect.bottom - opts.anchorRect.top,
      x: opts.anchorRect.left,
      y: opts.anchorRect.top,
      toJSON: () => ({}),
    });
    const originalW = window.innerWidth;
    const originalH = window.innerHeight;
    Object.defineProperty(window, 'innerWidth', { value: opts.viewport.w, configurable: true });
    Object.defineProperty(window, 'innerHeight', { value: opts.viewport.h, configurable: true });
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    const popup = list() as HTMLElement;
    popup.getBoundingClientRect = () => ({
      width: opts.listSize.width,
      height: opts.listSize.height,
      left: 0,
      top: 0,
      right: 0,
      bottom: 0,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    });
    window.dispatchEvent(new Event('resize')); // re-runs onReposition with the stubs in place
    const placed = { left: parseInt(popup.style.left, 10), top: parseInt(popup.style.top, 10) };
    close();
    Object.defineProperty(window, 'innerWidth', { value: originalW, configurable: true });
    Object.defineProperty(window, 'innerHeight', { value: originalH, configurable: true });
    return placed;
  };

  it('opens below the anchor when there is room', () => {
    expect(
      place({
        anchorRect: { left: 100, top: 40, bottom: 60 },
        listSize: { width: 150, height: 100 },
        viewport: { w: 1000, h: 800 },
      })
    ).toEqual({ left: 100, top: 60 });
  });

  /** The case a row near the bottom of a grid hits — and a dropdown's most ordinary position. */
  it('flips ABOVE the anchor when below would overflow and above has more room', () => {
    expect(
      place({
        anchorRect: { left: 100, top: 700, bottom: 720 },
        listSize: { width: 150, height: 200 },
        viewport: { w: 1000, h: 760 },
      })
    ).toEqual({ left: 100, top: 500 });
  });

  it('clamps against the right edge rather than opening off-screen', () => {
    expect(
      place({
        anchorRect: { left: 940, top: 40, bottom: 60 },
        listSize: { width: 150, height: 100 },
        viewport: { w: 1000, h: 800 },
      }).left
    ).toBe(850);
  });

  /**
   * A list TALLER than the viewport pins to the top edge, where `overflow-y` makes the rest reachable
   * — the lower clamp bound must win over a negative upper one, or the first rows go off the top.
   */
  it('pins to the top edge when the list is taller than the viewport', () => {
    expect(
      place({
        anchorRect: { left: 10, top: 300, bottom: 320 },
        listSize: { width: 150, height: 900 },
        viewport: { w: 1000, h: 400 },
      }).top
    ).toBe(0);
  });
});
