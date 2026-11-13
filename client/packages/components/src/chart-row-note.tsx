/**
 * The T30 note (features/charts.md, #280): the band below a scatter, histogram or heatmap that says when the
 * drawing is not the whole population — fewer rows than the table holds, or points/values it could not
 * draw. Rendered by the SHELL below the chart, for the reason the range control renders above it: the
 * element {@link SolisChart} returns is the box ECharts owns and measures (the #112/#117 band stack).
 * Plain DOM styled from `--sc-*` tokens, like the range control: a chart panel mounts through its own
 * React root, outside the shell's themed AntD tree.
 */
import type { ReactElement } from 'react';

import type { ChartRowNote } from './solis-chart.js';

/** The note's text, e.g. "1,000 of 4,210 rows · 3 points not drawn". */
export function formatRowNote(note: ChartRowNote, locale?: string): string {
  const n = new Intl.NumberFormat(locale);
  const parts: string[] = [];
  if (note.total > note.shown) {
    parts.push(`${n.format(note.shown)} of ${n.format(note.total)} rows`);
  }
  if (note.notDrawn > 0) {
    const one = note.notDrawn === 1;
    const what =
      note.kind === 'points'
        ? one
          ? 'point not drawn'
          : 'points not drawn'
        : note.kind === 'rows'
          ? one
            ? 'row not drawn'
            : 'rows not drawn'
          : one
            ? 'value not counted'
            : 'values not counted';
    parts.push(`${n.format(note.notDrawn)} ${what}`);
  }
  return parts.join(' · ');
}

const BAND_STYLE = {
  flex: 'none',
  padding: '2px 8px',
  textAlign: 'right',
  fontSize: 'var(--sc-font-size-sm, 12px)',
  lineHeight: '18px',
  color: 'var(--sc-color-text-secondary, inherit)',
} as const;

export function ChartRowNoteBand({ note }: { note: ChartRowNote }): ReactElement {
  return (
    <div className="sc-chart-row-note" role="note" style={BAND_STYLE}>
      {formatRowNote(note)}
    </div>
  );
}
