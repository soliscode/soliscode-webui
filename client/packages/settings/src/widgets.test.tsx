import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';

import type { SettingDeclaration } from './types.js';
import { registerSettingWidget, renderWidget, type SettingWidget } from './widgets.js';

/** Isolated renders do not constrain values, and now have to say so. */
const anyValue = (): boolean => true;

const decl = (over: Partial<SettingDeclaration>): SettingDeclaration => ({
  id: 's',
  title: 'S',
  type: 'string',
  default: '',
  scopes: ['global'],
  ...over,
});

describe('renderWidget registry', () => {
  it('renders a text input for a string declaration', () => {
    render(renderWidget(decl({ type: 'string' }), 'abc', vi.fn(), anyValue));
    expect(screen.getByRole('textbox')).toHaveValue('abc');
  });

  it('renders a color picker for a color declaration', () => {
    render(renderWidget(decl({ type: 'color', default: '#ffffff' }), '#ff0000', vi.fn(), anyValue));
    // The color widget was selected — AntD renders its trigger swatch.
    expect(document.querySelector('.ant-color-picker-trigger')).not.toBeNull();
  });

  it('renders a soundRef picker: Preview disabled until a ref is set; typing commits the ref', () => {
    const commit = vi.fn();
    const { rerender } = render(renderWidget(decl({ type: 'soundRef' }), '', commit, anyValue));
    expect(screen.getByRole('button', { name: 'Preview' })).toBeDisabled();

    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'ding.mp3' } });
    expect(commit).toHaveBeenCalledWith('ding.mp3');

    rerender(renderWidget(decl({ type: 'soundRef' }), 'ding.mp3', commit, anyValue));
    expect(screen.getByRole('button', { name: 'Preview' })).toBeEnabled();
  });

  it('uses a registered custom widget selected by ui.widget (overriding the type default)', () => {
    const custom: SettingWidget = ({ value }) => <span data-testid="custom">{String(value)}</span>;
    registerSettingWidget('stars', custom);
    render(renderWidget(decl({ type: 'integer', ui: { widget: 'stars' } }), 3, vi.fn(), anyValue));
    expect(screen.getByTestId('custom')).toHaveTextContent('3');
  });

  it('renders a registered widget as a component so its hooks work', () => {
    // A custom widget that uses useState — this only works if renderWidget mounts it as a component
    // boundary (<Widget/>) rather than invoking it as a plain function.
    const Stateful: SettingWidget = ({ value }) => {
      const [n, setN] = useState(0);
      return (
        <button
          data-testid="hooky"
          onClick={() => {
            setN(n + 1);
          }}
        >
          {String(value)}:{n}
        </button>
      );
    };
    registerSettingWidget('hooky', Stateful);
    render(renderWidget(decl({ ui: { widget: 'hooky' } }), 'v', vi.fn(), anyValue));
    const btn = screen.getByTestId('hooky');
    expect(btn).toHaveTextContent('v:0');
    fireEvent.click(btn);
    expect(btn).toHaveTextContent('v:1'); // state persisted across re-render → real component boundary
  });
});

describe('soundRef draft state (ADR-0026 §6, #143)', () => {
  // A same-origin-relative-path rule, standing in for the injected isSafeAssetRef.
  const validate = (v: unknown): boolean =>
    typeof v === 'string' && v !== '' && !v.startsWith('//') && !/^[^/?#]*:/.test(v);
  const sound = (value: unknown, commit: (n: unknown) => void) =>
    renderWidget(decl({ type: 'soundRef' }), value, commit, validate);

  it('a field that rejects mid-word stays typeable', () => {
    // The bug this exists for: the control is value-controlled by the cascade, so committing every
    // keystroke against a rule that rejects `https:` snaps the input back at the colon and the
    // field cannot be typed into at all. The draft holds the text; only valid refs commit.
    const commit = vi.fn();
    render(sound('', commit));
    const input = screen.getByRole('textbox');

    for (const step of ['h', 'ht', 'htt', 'http', 'https', 'https:']) {
      fireEvent.change(input, { target: { value: step } });
      expect(input).toHaveValue(step); // never snaps back
    }
    // ...and nothing invalid was written.
    expect(commit).not.toHaveBeenCalledWith('https:');
  });

  it('shows an inline error and disables Preview for an invalid draft', () => {
    const commit = vi.fn();
    render(sound('', commit));
    fireEvent.change(screen.getByRole('textbox'), {
      target: { value: 'https://evil.example/a.mp3' },
    });
    expect(screen.getByRole('alert')).toHaveTextContent('same-origin');
    expect(screen.getByRole('textbox')).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByRole('button', { name: 'Preview' })).toBeDisabled();
    expect(commit).not.toHaveBeenCalled();
  });

  it('commits a valid ref and clears the error', () => {
    const commit = vi.fn();
    render(sound('', commit));
    const input = screen.getByRole('textbox');
    fireEvent.change(input, { target: { value: 'https://x' } });
    expect(screen.queryByRole('alert')).not.toBeNull();

    fireEvent.change(input, { target: { value: 'sounds/ping.mp3' } });
    expect(commit).toHaveBeenCalledWith('sounds/ping.mp3');
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByRole('button', { name: 'Preview' })).toBeEnabled();
  });

  it('blank commits null, so the form resets the override rather than storing an empty ref', () => {
    const commit = vi.fn();
    render(sound('sounds/ping.mp3', commit));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: '' } });
    expect(commit).toHaveBeenCalledWith(null);
    expect(screen.queryByRole('alert')).toBeNull(); // blank is a reset, not an error
  });

  it('adopts a value that changes underneath it', () => {
    // Another window, a scope reset, a metadata update — the draft must not pin a stale value.
    const commit = vi.fn();
    const { rerender } = render(sound('a.mp3', commit));
    expect(screen.getByRole('textbox')).toHaveValue('a.mp3');
    rerender(sound('b.mp3', commit));
    expect(screen.getByRole('textbox')).toHaveValue('b.mp3');
  });

  it('without a validator, behaves as it always did', () => {
    // Isolated renders (and any host that does not pass one) must not become uneditable.
    const commit = vi.fn();
    render(renderWidget(decl({ type: 'soundRef' }), '', commit, anyValue));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'https://x/a.mp3' } });
    expect(commit).toHaveBeenCalledWith('https://x/a.mp3');
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('sound-override tri-state widget (ADR-0027, #145)', () => {
  // The rule the emitted settings run under: sentinels and same-origin paths pass, absolute URLs do
  // not — matching isSafeAssetRef closely enough to exercise the interaction.
  const validate = (v: unknown): boolean =>
    typeof v === 'string' && v !== '' && !v.startsWith('//') && !/^[^/?#]*:/.test(v);
  const sound = (value: unknown, commit: (n: unknown) => void) =>
    renderWidget(
      decl({ type: 'soundRef', ui: { widget: 'sound-override' } }),
      value,
      commit,
      validate
    );
  const mode = (name: string): HTMLElement => screen.getByRole('radio', { name });

  it('renders Default for the default sentinel, not Custom', () => {
    // Defaulting the setting to the declaration's ASSET would land here as Custom on first open.
    render(sound('default', vi.fn()));
    expect(mode('Default')).toBeChecked();
    expect(screen.queryByRole('textbox')).toBeNull();
  });

  it('renders Silent for none, and Custom for a path', () => {
    const { unmount } = render(sound('none', vi.fn()));
    expect(mode('Silent')).toBeChecked();
    unmount();
    render(sound('sounds/ping.mp3', vi.fn()));
    expect(mode('Custom')).toBeChecked();
    expect(screen.getByRole('textbox')).toHaveValue('sounds/ping.mp3');
  });

  it('choosing Custom reveals the input WITHOUT writing an invalid empty ref', () => {
    // The bug this is for: committing '' on the mode switch is rejected by the soundRef rule, so the
    // control would snap back to Silent and the input would be unreachable.
    const commit = vi.fn();
    render(sound('none', commit));
    fireEvent.click(mode('Custom'));
    expect(mode('Custom')).toBeChecked();
    expect(screen.getByRole('textbox')).toHaveValue('');
    expect(commit).not.toHaveBeenCalled(); // nothing stored until a valid path is typed
  });

  it('typing a valid path in Custom commits it', () => {
    const commit = vi.fn();
    render(sound('none', commit));
    fireEvent.click(mode('Custom'));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'sounds/ping.mp3' } });
    expect(commit).toHaveBeenCalledWith('sounds/ping.mp3');
  });

  it('Default and Silent commit their sentinels', () => {
    const commit = vi.fn();
    render(sound('sounds/ping.mp3', commit));
    fireEvent.click(mode('Silent'));
    expect(commit).toHaveBeenCalledWith('none');
    fireEvent.click(mode('Default'));
    expect(commit).toHaveBeenCalledWith('default');
  });

  it('clearing the Custom input does NOT reset a stored Silent override', () => {
    // The destructive sequence: select Custom over a stored Silent, type something invalid, delete
    // it. In a bare soundRef field blank means RESET; here that would destroy a real override —
    // uncovering an inherited global value at app scope, or unsilencing a muted class at global.
    const commit = vi.fn();
    render(sound('none', commit));
    fireEvent.click(mode('Custom'));
    const input = screen.getByRole('textbox');
    fireEvent.change(input, { target: { value: 'https://x' } }); // invalid, holds as a draft
    fireEvent.change(input, { target: { value: '' } }); // ...and cleared
    expect(commit).not.toHaveBeenCalled();
    expect(commit).not.toHaveBeenCalledWith(null); // resetting is what Default is for
  });

  it('clearing the input does not drop a stored custom path either', () => {
    const commit = vi.fn();
    render(sound('sounds/ping.mp3', commit));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: '' } });
    expect(commit).not.toHaveBeenCalledWith(null);
  });

  it('adopts a mode change made in another window', () => {
    const commit = vi.fn();
    const { rerender } = render(sound('sounds/ping.mp3', commit));
    expect(mode('Custom')).toBeChecked();
    rerender(sound('none', commit));
    expect(mode('Silent')).toBeChecked();
  });
});
