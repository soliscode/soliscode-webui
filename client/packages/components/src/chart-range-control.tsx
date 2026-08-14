/**
 * The chart x-axis range control (features/charts.md T24, #137): the band of selectable trailing
 * windows a chart offers, plus **All**. Rendered by the SHELL above the chart rather than inside
 * {@link SolisChart} — that component returns the element ECharts owns, and shrinking its box from
 * outside is what keeps the measured band stack (T13/#112/#117) from having to re-derive anything.
 *
 * Deliberately NOT built on `LabeledAction` (an action-button primitive with `onInvoke`) and not on
 * AntD: a chart panel mounts through its own `createRoot`, outside the shell's themed AntD tree, so
 * an AntD control here would render unthemed (the #49 lesson). It is a plain radiogroup styled from
 * `--sc-*` tokens, with the roving-tabindex + arrow-key behaviour a radiogroup owes a keyboard user.
 */
import { useCallback, useRef, type KeyboardEvent, type ReactElement } from 'react';

/** One selectable entry: a span in the axis's own units, or `null` for "All" (no range). */
export interface ChartRangeOption {
  span: number | null;
  label: string;
}

export interface ChartRangeControlProps {
  options: readonly ChartRangeOption[];
  /** The active span, or `null` for All. A value not in {@link options} leaves nothing selected. */
  active: number | null;
  onSelect: (span: number | null) => void;
  /** Names the group for a screen reader; the chart's title where the shell knows one. */
  label?: string;
}

/**
 * Format a span as the shortest exact duration label (`90000` → `90s`, `300000` → `5m`). Exact only:
 * a span that is not a whole number of any unit falls back to seconds with a fraction, because a
 * rounded label on a control that claims to select a precise window would be a small lie.
 */
export function formatRangeLabel(span: number): string {
  const units: [number, string][] = [
    [86_400_000, 'd'],
    [3_600_000, 'h'],
    [60_000, 'm'],
    [1000, 's'],
  ];
  for (const [ms, suffix] of units) {
    if (span >= ms && span % ms === 0) {
      return `${String(span / ms)}${suffix}`;
    }
  }
  return `${String(span / 1000)}s`;
}

const ROW_STYLE = {
  display: 'flex',
  gap: '2px',
  alignItems: 'center',
  flex: 'none',
  padding: '2px 6px',
  justifyContent: 'flex-end',
} as const;

function buttonStyle(selected: boolean): Record<string, string> {
  return {
    font: 'inherit',
    fontSize: 'var(--sc-font-size-sm, 12px)',
    lineHeight: '18px',
    padding: '0 8px',
    cursor: 'pointer',
    borderRadius: 'var(--sc-radius-sm, 3px)',
    border: '1px solid transparent',
    background: selected ? 'var(--sc-color-bg-selected, rgba(127,127,127,0.18))' : 'transparent',
    color: selected ? 'var(--sc-color-text, inherit)' : 'var(--sc-color-text-secondary, inherit)',
  };
}

export function ChartRangeControl({
  options,
  active,
  onSelect,
  label,
}: ChartRangeControlProps): ReactElement {
  const rowRef = useRef<HTMLDivElement | null>(null);

  // Arrow keys move BETWEEN the radios (the roving-tabindex contract) — a radiogroup that only
  // responds to Tab+click is one a keyboard user cannot operate as a group. The handler lives on the
  // RADIOS, not the group: under a roving tabindex the group itself never holds focus, so making it
  // the interactive element would be a lie (and jsx-a11y says so).
  const onKeyDown = useCallback(
    (event: KeyboardEvent<HTMLButtonElement>) => {
      const delta = event.key === 'ArrowRight' || event.key === 'ArrowDown' ? 1 : -1;
      if (
        event.key !== 'ArrowRight' &&
        event.key !== 'ArrowDown' &&
        event.key !== 'ArrowLeft' &&
        event.key !== 'ArrowUp'
      ) {
        return;
      }
      event.preventDefault();
      // From an unselected state, move relative to the entry that holds focus rather than from -1.
      const from = options.findIndex((o) => o.span === active);
      const index = from >= 0 ? from : 0;
      const next = options[(index + delta + options.length) % options.length];
      if (next !== undefined) {
        onSelect(next.span);
        // Move focus with the selection, as a radiogroup does.
        const buttons = rowRef.current?.querySelectorAll('button');
        buttons?.[(index + delta + options.length) % options.length]?.focus();
      }
    },
    [options, active, onSelect]
  );

  // Which entry owns the group's single tab stop. Normally the selected one — but when `active` is
  // not on offer (a persisted selection the metadata no longer lists) NOTHING is selected, and
  // giving every radio `tabIndex={-1}` would make the whole control unreachable by keyboard. The
  // first entry takes the stop instead; it is still `aria-checked=false`, so focus is reachable
  // without inventing a selection.
  const selectedIndex = options.findIndex((o) => o.span === active);
  const tabStop = selectedIndex >= 0 ? selectedIndex : 0;

  return (
    <div
      ref={rowRef}
      className="sc-chart-range"
      role="radiogroup"
      aria-label={label === undefined ? 'Chart range' : `${label} range`}
      style={ROW_STYLE}
    >
      {options.map((option, index) => {
        const selected = option.span === active;
        return (
          <button
            key={option.span === null ? 'all' : String(option.span)}
            type="button"
            role="radio"
            aria-checked={selected}
            // Roving tabindex: the group is ONE tab stop, and arrows move within it.
            tabIndex={index === tabStop ? 0 : -1}
            data-sc-range={option.span === null ? 'all' : String(option.span)}
            style={buttonStyle(selected)}
            onKeyDown={onKeyDown}
            onClick={() => {
              onSelect(option.span);
            }}
          >
            {option.label}
          </button>
        );
      })}
    </div>
  );
}
