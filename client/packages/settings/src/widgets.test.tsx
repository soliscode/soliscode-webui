import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';

import type { SettingDeclaration } from './types.js';
import { registerSettingWidget, renderWidget, type SettingWidget } from './widgets.js';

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
    render(renderWidget(decl({ type: 'string' }), 'abc', vi.fn()));
    expect(screen.getByRole('textbox')).toHaveValue('abc');
  });

  it('renders a color picker for a color declaration', () => {
    render(renderWidget(decl({ type: 'color', default: '#ffffff' }), '#ff0000', vi.fn()));
    // The color widget was selected — AntD renders its trigger swatch.
    expect(document.querySelector('.ant-color-picker-trigger')).not.toBeNull();
  });

  it('renders a soundRef picker: Preview disabled until a ref is set; typing commits the ref', () => {
    const commit = vi.fn();
    const { rerender } = render(renderWidget(decl({ type: 'soundRef' }), '', commit));
    expect(screen.getByRole('button', { name: 'Preview' })).toBeDisabled();

    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'ding.mp3' } });
    expect(commit).toHaveBeenCalledWith('ding.mp3');

    rerender(renderWidget(decl({ type: 'soundRef' }), 'ding.mp3', commit));
    expect(screen.getByRole('button', { name: 'Preview' })).toBeEnabled();
  });

  it('uses a registered custom widget selected by ui.widget (overriding the type default)', () => {
    const custom: SettingWidget = ({ value }) => <span data-testid="custom">{String(value)}</span>;
    registerSettingWidget('stars', custom);
    render(renderWidget(decl({ type: 'integer', ui: { widget: 'stars' } }), 3, vi.fn()));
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
    render(renderWidget(decl({ ui: { widget: 'hooky' } }), 'v', vi.fn()));
    const btn = screen.getByTestId('hooky');
    expect(btn).toHaveTextContent('v:0');
    fireEvent.click(btn);
    expect(btn).toHaveTextContent('v:1'); // state persisted across re-render → real component boundary
  });
});
