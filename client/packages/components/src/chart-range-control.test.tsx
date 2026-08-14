import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ChartRangeControl, formatRangeLabel } from './chart-range-control.js';

const OPTIONS = [
  { span: 60_000, label: '1m' },
  { span: 300_000, label: '5m' },
  { span: null, label: 'All' },
];

describe('formatRangeLabel (T24, #137)', () => {
  it('picks the largest unit the span divides exactly', () => {
    expect(formatRangeLabel(1000)).toBe('1s');
    expect(formatRangeLabel(90_000)).toBe('90s'); // not 1.5m — a fraction of a unit is not a label
    expect(formatRangeLabel(300_000)).toBe('5m');
    expect(formatRangeLabel(3_600_000)).toBe('1h');
    expect(formatRangeLabel(86_400_000)).toBe('1d');
  });

  it('falls back to fractional seconds rather than rounding', () => {
    // A rounded label on a control that claims to select a precise window would be a small lie.
    expect(formatRangeLabel(1500)).toBe('1.5s');
  });
});

describe('ChartRangeControl (T24, #137)', () => {
  it('is a radiogroup whose selected entry is the only tab stop', () => {
    render(<ChartRangeControl options={OPTIONS} active={300_000} onSelect={() => undefined} />);

    const group = screen.getByRole('radiogroup');
    expect(group).toHaveAttribute('aria-label', 'Chart range');
    const radios = screen.getAllByRole('radio');
    expect(radios.map((r) => r.getAttribute('aria-checked'))).toEqual(['false', 'true', 'false']);
    // Roving tabindex: the group is ONE tab stop, arrows move within it.
    expect(radios.map((r) => r.getAttribute('tabindex'))).toEqual(['-1', '0', '-1']);
  });

  it('names the group after the view when the shell knows a title', () => {
    render(
      <ChartRangeControl
        options={OPTIONS}
        active={null}
        onSelect={() => undefined}
        label="Memory"
      />
    );
    expect(screen.getByRole('radiogroup')).toHaveAttribute('aria-label', 'Memory range');
  });

  it('reports a click, including the All entry as null', () => {
    const onSelect = vi.fn();
    render(<ChartRangeControl options={OPTIONS} active={60_000} onSelect={onSelect} />);

    fireEvent.click(screen.getByText('5m'));
    expect(onSelect).toHaveBeenCalledWith(300_000);

    fireEvent.click(screen.getByText('All'));
    // `null` is the value that means "no active range" all the way down to the view state.
    expect(onSelect).toHaveBeenCalledWith(null);
  });

  /** The radio a keyboard user would be on: the checked one owns the group's single tab stop. */
  const focused = (): HTMLElement => {
    const radios = screen.getAllByRole('radio');
    const stop = radios.find((r) => r.getAttribute('tabindex') === '0') ?? radios[0];
    if (stop === undefined) {
      throw new Error('the control rendered no radios');
    }
    return stop;
  };

  it('moves the selection with the arrow keys, and wraps', () => {
    const onSelect = vi.fn();
    const { unmount } = render(
      <ChartRangeControl options={OPTIONS} active={300_000} onSelect={onSelect} />
    );

    fireEvent.keyDown(focused(), { key: 'ArrowRight' });
    expect(onSelect).toHaveBeenLastCalledWith(null); // 5m → All

    fireEvent.keyDown(focused(), { key: 'ArrowLeft' });
    expect(onSelect).toHaveBeenLastCalledWith(60_000); // 5m → 1m
    unmount();

    onSelect.mockClear();
    render(<ChartRangeControl options={OPTIONS} active={null} onSelect={onSelect} />);
    fireEvent.keyDown(focused(), { key: 'ArrowRight' });
    expect(onSelect).toHaveBeenLastCalledWith(60_000); // All wraps round to 1m
  });

  it('ignores keys that are not arrows', () => {
    const onSelect = vi.fn();
    render(<ChartRangeControl options={OPTIONS} active={60_000} onSelect={onSelect} />);
    fireEvent.keyDown(focused(), { key: 'Enter' });
    expect(onSelect).not.toHaveBeenCalled();
  });

  it('selects nothing when the active span is not on offer, but stays keyboard-reachable', () => {
    // A persisted selection the metadata no longer offers: the control must not invent a selection —
    // and must not become a keyboard dead zone either, which is what `tabIndex={-1}` on EVERY radio
    // would make it.
    const onSelect = vi.fn();
    render(<ChartRangeControl options={OPTIONS} active={999} onSelect={onSelect} />);
    const radios = screen.getAllByRole('radio');
    expect(radios.every((r) => r.getAttribute('aria-checked') === 'false')).toBe(true);
    expect(radios.map((r) => r.getAttribute('tabindex'))).toEqual(['0', '-1', '-1']);

    // …and an arrow from there moves relative to the focused entry rather than wrapping from -1.
    fireEvent.keyDown(focused(), { key: 'ArrowRight' });
    expect(onSelect).toHaveBeenLastCalledWith(300_000);
  });
});
