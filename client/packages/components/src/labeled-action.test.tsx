import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { claimEscape } from './escape-layers.js';
import { resolveIcon } from './icon-registry.js';
import { LabeledAction, type LabeledActionModel, plainOptions } from './labeled-action.js';

const action = (over: Partial<LabeledActionModel> = {}): LabeledActionModel => ({
  label: 'Settings',
  icon: 'settings',
  description: 'Application settings',
  onInvoke: vi.fn(),
  ...over,
});

describe('LabeledAction', () => {
  it('renders icon-only with the label as the accessible name (aria-label) and no visible text', () => {
    render(<LabeledAction action={action()} labelStyle="icon" />);
    const button = screen.getByRole('button', { name: 'Settings' }); // name from aria-label
    expect(button.querySelector('svg')).not.toBeNull();
    expect(button.textContent).toBe(''); // icon-only: no text node
  });

  it('renders text-only with no icon', () => {
    render(<LabeledAction action={action()} labelStyle="text" />);
    const button = screen.getByRole('button', { name: 'Settings' }); // name from text
    expect(button.textContent).toContain('Settings');
    expect(button.querySelector('svg')).toBeNull();
  });

  it('renders both icon and text', () => {
    render(<LabeledAction action={action()} labelStyle="both" />);
    const button = screen.getByRole('button', { name: 'Settings' });
    expect(button.querySelector('svg')).not.toBeNull();
    expect(button.textContent).toContain('Settings');
  });

  it('a pending toggle is ARIA-disabled, keeps focus, and still refuses the click', () => {
    // The React twin of the grid affordance's rule (ADR-0029 §2). A native disabled button cannot be
    // focused, and on the inline surface losing focus ejects a keyboard user from the grid — so the
    // model's `disabled` has to be honoured by the handler, not by the browser.
    const onInvoke = vi.fn();
    render(
      <LabeledAction
        action={action({ onInvoke, disabled: true, pending: true, pressed: true })}
        labelStyle="both"
      />
    );
    const button = screen.getByRole('button');
    expect(button).not.toBeDisabled();
    expect(button).toHaveAttribute('aria-disabled', 'true');
    expect(button).toHaveAttribute('aria-busy', 'true');
    expect(button).toHaveAttribute('aria-pressed', 'true'); // still the OLD state
    fireEvent.click(button);
    expect(onInvoke).not.toHaveBeenCalled();
  });

  it('invokes on click and respects disabled', () => {
    const onInvoke = vi.fn();
    const { rerender } = render(
      <LabeledAction action={action({ onInvoke })} labelStyle="both" name="app-settings" />
    );
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    expect(onInvoke).toHaveBeenCalledOnce();
    expect(document.querySelector('[data-action="app-settings"]')).not.toBeNull();

    rerender(<LabeledAction action={action({ onInvoke, disabled: true })} labelStyle="both" />);
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    expect(onInvoke).toHaveBeenCalledOnce(); // still once — disabled swallows the click
  });

  it('falls back to a placeholder glyph for an unknown *named* icon (a metadata-typo signal)', () => {
    render(<LabeledAction action={action({ icon: 'no-such-icon' })} labelStyle="icon" />);
    expect(screen.getByRole('button', { name: 'Settings' }).querySelector('svg')).not.toBeNull();
  });

  it('falls back to text when the icon is absent, even under an icon-only style (never a blank button)', () => {
    render(<LabeledAction action={action({ icon: undefined })} labelStyle="icon" />);
    const button = screen.getByRole('button', { name: 'Settings' }); // name from text now
    expect(button.querySelector('svg')).toBeNull();
    expect(button.textContent).toContain('Settings');
  });

  it('shows text (no placeholder glyph) under `both` when the icon is absent', () => {
    render(<LabeledAction action={action({ icon: undefined })} labelStyle="both" />);
    const button = screen.getByRole('button', { name: 'Settings' });
    expect(button.querySelector('svg')).toBeNull();
    expect(button.textContent).toContain('Settings');
  });

  it('spreads extra data-* hooks but never lets them shadow data-action/data-label-style', () => {
    render(
      <LabeledAction
        action={action()}
        labelStyle="icon"
        name="settings"
        data={{ 'data-panel': 'panel.x', 'data-action': 'HACK', 'data-label-style': 'HACK' }}
      />
    );
    const button = screen.getByRole('button', { name: 'Settings' });
    expect(button.getAttribute('data-panel')).toBe('panel.x'); // caller hook lands
    expect(button.getAttribute('data-action')).toBe('settings'); // fixed attr wins
    expect(button.getAttribute('data-label-style')).toBe('icon'); // fixed attr wins
  });
});

describe('resolveIcon', () => {
  it('renders a built-in named icon as an inline svg', () => {
    render(<div data-testid="host">{resolveIcon('settings')}</div>);
    expect(screen.getByTestId('host').querySelector('svg')).not.toBeNull();
  });

  describe('LabeledAction — toggle state (ADR-0029 §1)', () => {
    it('an ordinary button carries NO aria-pressed', () => {
      // The absence is the discriminator: a button that reports aria-pressed="false" tells a screen
      // reader it is an unpressed toggle, which is a different control from a button.
      render(<LabeledAction action={action()} labelStyle="text" />);
      expect(screen.getByRole('button').hasAttribute('aria-pressed')).toBe(false);
    });

    it('exposes the on state as a pressed toggle', () => {
      render(<LabeledAction action={action({ pressed: true })} labelStyle="text" />);
      // Queried BY ROLE with the pressed state — this is the assertion an assistive technology makes,
      // and it fails if the attribute is present but not a real boolean value.
      expect(screen.getByRole('button', { pressed: true })).toBeInTheDocument();
    });

    it('exposes the off state as an unpressed toggle, not as a plain button', () => {
      render(<LabeledAction action={action({ pressed: false })} labelStyle="text" />);
      expect(screen.getByRole('button', { pressed: false })).toBeInTheDocument();
    });

    it('carries a data-pressed hook for the theme in both states', () => {
      const { rerender } = render(
        <LabeledAction action={action({ pressed: false })} labelStyle="icon" />
      );
      expect(screen.getByRole('button').getAttribute('data-pressed')).toBe('false');
      rerender(<LabeledAction action={action({ pressed: true })} labelStyle="icon" />);
      expect(screen.getByRole('button').getAttribute('data-pressed')).toBe('true');
    });

    it('renders whichever icon the SURFACE resolved — this primitive never sees `icons: {on, off}`', () => {
      // The registry holds both glyphs; the surface picks one. Asserted by passing a different icon with
      // each state and checking the rendered glyph follows the icon, not the pressed flag.
      // Two REGISTERED tokens: an unregistered name resolves to the shared fallback glyph, so a pair of
      // typos would render identically and this assertion would pass for the wrong reason.
      const { rerender } = render(
        <LabeledAction action={action({ pressed: false, icon: 'eye-off' })} labelStyle="icon" />
      );
      // The glyph's own path, not innerHTML — it names what actually differs, and innerHTML is banned
      // by the security lint (doc 09) for the XSS surface it opens elsewhere.
      const path = () => screen.getByRole('button').querySelector('svg path')?.getAttribute('d');
      const off = path();
      expect(off).toBeTruthy();
      rerender(<LabeledAction action={action({ pressed: true, icon: 'eye' })} labelStyle="icon" />);
      expect(path()).not.toBe(off);
    });

    it('still invokes, and a disabled toggle does not', () => {
      const onInvoke = vi.fn();
      const { rerender } = render(
        <LabeledAction action={action({ pressed: false, onInvoke })} labelStyle="text" />
      );
      fireEvent.click(screen.getByRole('button'));
      expect(onInvoke).toHaveBeenCalledTimes(1);
      rerender(
        <LabeledAction
          action={action({ pressed: false, disabled: true, onInvoke })}
          labelStyle="text"
        />
      );
      fireEvent.click(screen.getByRole('button'));
      expect(onInvoke).toHaveBeenCalledTimes(1); // unchanged
    });

    it('a caller-supplied `data` map cannot shadow data-pressed', () => {
      render(
        <LabeledAction
          action={action({ pressed: true })}
          labelStyle="text"
          data={{ 'data-pressed': 'false' }}
        />
      );
      expect(screen.getByRole('button').getAttribute('data-pressed')).toBe('true');
    });
  });

  it('renders an asset ref as an img (never raw HTML)', () => {
    render(<div data-testid="host">{resolveIcon({ asset: 'icons/x.svg' })}</div>);
    const img = screen.getByTestId('host').querySelector('img');
    expect(img?.getAttribute('src')).toBe('icons/x.svg');
  });

  it('falls back to a glyph for an unknown *named* ref, but renders nothing for an absent ref', () => {
    render(
      <div data-testid="host">
        {resolveIcon('nope')}
        {resolveIcon(undefined)}
      </div>
    );
    expect(screen.getByTestId('host').querySelectorAll('svg').length).toBe(1); // named-unknown only
  });
});

describe('a Select dropdown is a dismissable like any other (ADR-0029 §7, #152)', () => {
  const choiceAction = (over: Partial<LabeledActionModel> = {}): LabeledActionModel =>
    action({
      choice: { values: plainOptions(['BUY', 'SELL']), onSelect: vi.fn(), ...(over.choice ?? {}) },
      ...over,
    });

  const openIt = (): void => {
    fireEvent.mouseDown(screen.getByRole('combobox'));
  };

  it('re-picking the SAME value fires onSelect again — a command list, not a setting', () => {
    // AntD reads `value === undefined` as "uncontrolled" and keeps its own selection, so the second
    // pick of an option it believes is already selected fires nothing. Every action dropdown is a
    // COMMAND list (no surface sets `choice.value`; there is no state source for one), so that made
    // re-issuing a command a silent no-op — found when a second "Pick on screen…" did nothing at
    // all, and invisible to every test that picked once.
    const onSelect = vi.fn();
    render(
      <LabeledAction
        action={choiceAction({ choice: { values: plainOptions(['BUY']), onSelect } })}
        labelStyle="text"
      />
    );
    openIt();
    fireEvent.click(screen.getByTitle('BUY'));
    expect(onSelect).toHaveBeenCalledTimes(1);

    openIt();
    fireEvent.click(screen.getByTitle('BUY'));
    expect(onSelect).toHaveBeenCalledTimes(2);
    expect(onSelect).toHaveBeenLastCalledWith('BUY');
  });

  it('shows no retained value after a pick — the list does not read as a setting', () => {
    const onSelect = vi.fn();
    render(
      <LabeledAction
        action={choiceAction({ choice: { values: plainOptions(['BUY']), onSelect } })}
        labelStyle="text"
      />
    );
    openIt();
    fireEvent.click(screen.getByTitle('BUY'));
    // The closed face stays empty: a command that has been issued is not a current selection.
    expect(screen.getByRole('combobox').closest('.ant-select')?.textContent).not.toContain('BUY');
  });

  it('shows each option by its LABEL and reports the VALUE that was picked', () => {
    // A framework dropdown picks an id and reads as a name (#119: window ids, window names). Every
    // other list's values are their own labels, which is why this went unnoticed as a distinction —
    // and why selecting by the displayed string would look right until two windows read alike.
    const onSelect = vi.fn();
    render(
      <LabeledAction
        action={choiceAction({
          choice: {
            values: [
              { value: 'w1', label: 'Main window — Prices' },
              { value: 'w2', label: 'Blotter', separatorBefore: true },
            ],
            onSelect,
          },
        })}
        labelStyle="both"
        size="small"
        name="move"
      />
    );
    openIt();
    const option = screen.getByTitle('Blotter');
    expect(option).toBeInTheDocument();
    expect(screen.queryByTitle('w2')).toBeNull(); // the id is never what a reader sees
    fireEvent.click(option);
    expect(onSelect).toHaveBeenCalledWith('w2');
  });

  it('shows a DISABLED option and refuses to pick it (ADR-0031)', () => {
    // A choice that is real but would do nothing — a panel offered as a link source that emits no
    // context. Dropping it would make a panel the user can see unaccountably absent from the list;
    // leaving it selectable would let them draw a link that can never fire, and (with only an
    // unlink-ALL control) make the way out of that mistake cutting every other link on the panel.
    const onSelect = vi.fn();
    render(
      <LabeledAction
        action={choiceAction({
          choice: {
            values: [
              { value: 'i-a', label: 'Watchlist' },
              { value: 'i-b', label: 'Blotter (emits nothing to follow)', disabled: true },
            ],
            onSelect,
          },
        })}
        labelStyle="both"
        size="small"
        name="link"
      />
    );
    openIt();

    const inert = screen.getByTitle('Blotter (emits nothing to follow)');
    expect(inert).toBeInTheDocument(); // shown, with the reason
    fireEvent.click(inert);
    expect(onSelect).not.toHaveBeenCalled();

    // …while its neighbour still picks, so this is a per-OPTION state and not a dead control.
    fireEvent.click(screen.getByTitle('Watchlist'));
    expect(onSelect).toHaveBeenCalledWith('i-a');
  });

  it('closes when the model becomes disabled, rather than staying open over a dead control', () => {
    // §7: an error, a timeout or an empty answer disables the control and CLOSES its list. The
    // controlled `open` made that this component's job — an uncontrolled `Select` at least had AntD's
    // own behaviour to fall back on.
    const onClose = vi.fn();
    const { rerender } = render(
      <LabeledAction
        action={choiceAction({
          choice: { values: plainOptions(['BUY']), onSelect: vi.fn(), onClose },
        })}
        labelStyle="both"
        size="small"
        name="side"
      />
    );
    openIt();
    expect(screen.getByRole('combobox')).toHaveAttribute('aria-expanded', 'true');

    rerender(
      <LabeledAction
        action={choiceAction({
          disabled: true,
          choice: { values: plainOptions([]), onSelect: vi.fn(), onClose },
        })}
        labelStyle="both"
        size="small"
        name="side"
      />
    );
    expect(screen.getByRole('combobox')).toHaveAttribute('aria-expanded', 'false');
    // ...and it released its Escape claim, or every later Escape is swallowed.
    expect(claimEscape()).toBe(false);
  });

  it('tells its owner when it is unmounted with a request in flight', () => {
    // A menu dismissing around this control, or a recycled cell, unmounts it with no close event.
    // Without this the request outlives the control and its reply lands on nothing — the same defect
    // the submenu had, in the renderer next door.
    const onClose = vi.fn();
    const { unmount } = render(
      <LabeledAction
        action={choiceAction({
          choice: { values: plainOptions([]), busy: true, onSelect: vi.fn(), onClose },
        })}
        labelStyle="both"
        size="small"
        name="side"
      />
    );
    openIt();
    unmount();
    expect(onClose).toHaveBeenCalled();
  });

  it('does not tell its owner on unmount when its list was never open', () => {
    // The other direction: notifying unconditionally would cancel a request some OTHER copy of this
    // action has in flight, since the loader is keyed by surface and not by component instance.
    const onClose = vi.fn();
    const { unmount } = render(
      <LabeledAction
        action={choiceAction({
          choice: { values: plainOptions(['BUY']), onSelect: vi.fn(), onClose },
        })}
        labelStyle="both"
        size="small"
        name="side"
      />
    );
    unmount();
    expect(onClose).not.toHaveBeenCalled();
  });
});

describe('the close a list owes is the one it took ON OPEN (Codex round 8)', () => {
  const withChoice = (onClose: () => void, onSelect = vi.fn()): LabeledActionModel =>
    action({ choice: { values: plainOptions(['BUY']), onSelect, onClose } });

  it('notifies the callback owed at open, not whichever the current render holds', () => {
    // `onClose` is rebuilt every render (the surface builds it from the loader). Calling the CURRENT
    // one on close can cancel a question other than the one this list actually asked — the loader is
    // keyed by surface, and a re-render can hand this component a closure for a different one.
    const owed = vi.fn();
    const later = vi.fn();
    const { rerender } = render(
      <LabeledAction action={withChoice(owed)} labelStyle="both" size="small" name="side" />
    );
    fireEvent.mouseDown(screen.getByRole('combobox'));
    rerender(
      <LabeledAction action={withChoice(later)} labelStyle="both" size="small" name="side" />
    );
    expect(claimEscape()).toBe(true); // dismissed

    expect(owed).toHaveBeenCalledTimes(1);
    expect(later).not.toHaveBeenCalled();
  });

  it('notifies exactly ONCE when two close paths fire in sequence', () => {
    // Real sequence: the user presses Escape, the claim closes this list, and the menu around it
    // dismisses a moment later — unmounting a control that has already reported its close. Each path
    // notifying for itself cancelled twice, and a second cancel can land on a question the control
    // has since re-asked.
    const onClose = vi.fn();
    const { unmount } = render(
      <LabeledAction action={withChoice(onClose)} labelStyle="both" size="small" name="side" />
    );
    fireEvent.mouseDown(screen.getByRole('combobox'));

    expect(claimEscape()).toBe(true); // the claim closes it and reports...
    unmount(); // ...and the surface goes away underneath it
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
