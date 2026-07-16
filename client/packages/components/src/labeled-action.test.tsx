import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { resolveIcon } from './icon-registry.js';
import { LabeledAction, type LabeledActionModel } from './labeled-action.js';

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
