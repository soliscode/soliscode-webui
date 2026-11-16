/**
 * The KPI tile's mount (features/kpi-tile.md T4, T7, T8, T10, T11; #278), against a fake public
 * `PanelContext`: the tile is written on the contract alone, so the contract is all a test needs.
 */
import { slotRow, type PanelContext, type PanelProblem, type SlotRow } from '@soliscode/panel-sdk';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { mountKpi } from './kpi.js';

interface Fake {
  ctx: PanelContext;
  setRows(rows: SlotRow[]): void;
  setVisible(visible: boolean): void;
  setTokens(tokens: Record<string, string>): void;
  problems: PanelProblem[];
  listeners(): number;
}

const row = (fields: Record<string, unknown>, key = 'k'): SlotRow =>
  slotRow({ key, fields } as Parameters<typeof slotRow>[0], {
    value: 'value',
    reference: 'reference',
    time: 'time',
  });

function fake(options: Record<string, unknown> = {}, bound: string[] = ['value']): Fake {
  let rows: SlotRow[] = [];
  let visible = true;
  let tokens: Record<string, string> = {};
  const data = new Set<() => void>();
  const vis = new Set<(v: boolean) => void>();
  const theme = new Set<() => void>();
  const label = new Set<() => void>();
  const add = <T>(set: Set<T>, cb: T): (() => void) => {
    set.add(cb);
    return () => set.delete(cb);
  };
  const problems: PanelProblem[] = [];
  const ctx = {
    data: {
      mode: 'rows',
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb: () => void) => add(data, cb),
    },
    bound: (slot: string) => bound.includes(slot),
    options,
    settings: {} as PanelContext['settings'],
    theme: {
      token: (name: string) => tokens[name],
      echarts: () => ({}),
      onChange: (cb: () => void) => add(theme, cb),
    },
    visibility: {
      get visible() {
        return visible;
      },
      onChange: (cb: (v: boolean) => void) => add(vis, cb),
    },
    regionLabel: { get: () => 'Equity panel', onChange: (cb: () => void) => add(label, cb) },
    selection: { report: () => undefined },
    render: () => undefined,
    reportProblem: (p: PanelProblem) => problems.push(p),
  } as unknown as PanelContext;
  return {
    ctx,
    problems,
    setRows: (r) => {
      rows = r;
      for (const cb of data) cb();
    },
    setVisible: (v) => {
      visible = v;
      for (const cb of vis) cb(v);
    },
    setTokens: (t) => {
      tokens = t;
      for (const cb of theme) cb();
    },
    listeners: () => data.size + vis.size + theme.size + label.size,
  };
}

let el: HTMLElement;
beforeEach(() => {
  el = document.createElement('div');
  document.body.append(el);
});
afterEach(() => {
  el.remove();
  vi.unstubAllGlobals();
});

const q = (sel: string): Element | null => el.querySelector(sel);
const text = (sel: string): string | null | undefined => q(sel)?.textContent;

describe('kpi mount', () => {
  it('shows the empty text, then the value between prefix and suffix', () => {
    const f = fake({ prefix: '$', suffix: ' USD' });
    mountKpi(el, f.ctx);
    expect(text('.sc-kpi-value')).toBe('No value');
    f.setRows([row({ value: 1234.5 })]);
    expect(text('.sc-kpi-value')).toBe('$1,234.5 USD');
  });

  it('T8: label, prefix and suffix are text, never markup', () => {
    const hostile = '<img src=x onerror=alert(1)>';
    const f = fake({ label: hostile, prefix: hostile });
    mountKpi(el, f.ctx);
    f.setRows([row({ value: 1 })]);
    expect(el.querySelector('img')).toBeNull();
    expect(text('.sc-kpi-label')).toBe(hostile);
    expect(text('.sc-kpi-value')).toBe(`${hostile}1`);
  });

  it('T7: the accessible name is the label, else the region label', () => {
    mountKpi(el, fake({ label: 'Equity' }).ctx);
    expect(q('.sc-kpi')?.getAttribute('aria-label')).toBe('Equity');
    el.replaceChildren();
    mountKpi(el, fake().ctx);
    expect(q('.sc-kpi')?.getAttribute('aria-label')).toBe('Equity panel');
    expect(q('.sc-kpi-label')).toBeNull();
    expect(q('.sc-kpi-trend')?.getAttribute('aria-hidden')).toBe('true');
  });

  it('T3/T4: the change has an arrow and the tone colour; a refused colour inherits', () => {
    vi.stubGlobal('CSS', { supports: (_p: string, v: string) => v.startsWith('#') });
    const f = fake({ change: 'both' }, ['value', 'reference']);
    f.setTokens({ '--sc-color-success': '#00aa00', '--sc-color-error': 'url(javascript:x)' });
    mountKpi(el, f.ctx);
    f.setRows([row({ value: 110, reference: 100 })]);
    const change = q('.sc-kpi-change') as HTMLElement;
    expect(change.textContent).toBe('▲ +10 (+10.00%)');
    expect(change.style.color).toBe('rgb(0, 170, 0)');
    f.setRows([row({ value: 90, reference: 100 })]);
    expect(change.textContent).toBe('▼ -10 (-10.00%)');
    expect(change.style.color).toBe('');
  });

  it('hides the change line when there is none', () => {
    const f = fake({}, ['value']);
    mountKpi(el, f.ctx);
    f.setRows([row({ value: 5 })]);
    expect((q('.sc-kpi-change') as HTMLElement).hidden).toBe(true);
  });

  it('T5: a trend with time bound, none without', () => {
    const f = fake({}, ['value', 'time']);
    mountKpi(el, f.ctx);
    f.setRows([row({ value: 2 }, 'b'), row({ value: 1 }, 'a')]);
    expect(q('.sc-kpi-trend polyline')?.getAttribute('points')).toBe('0.00,100.00 100.00,0.00');
    expect((q('.sc-kpi-trend') as SVGElement).style.display).toBe('');
    el.replaceChildren();
    const g = fake({}, ['value']);
    mountKpi(el, g.ctx);
    g.setRows([row({ value: 2 }, 'b'), row({ value: 1 }, 'a')]);
    expect((q('.sc-kpi-trend') as SVGElement).style.display).toBe('none');
  });

  it('T10: no paint while hidden, one on being shown, and one on a theme change', () => {
    const f = fake();
    mountKpi(el, f.ctx);
    f.setVisible(false);
    f.setRows([row({ value: 7 })]);
    expect(text('.sc-kpi-value')).toBe('No value');
    f.setVisible(true);
    expect(text('.sc-kpi-value')).toBe('7');
  });

  it('T10: a theme change repaints with the new token', () => {
    vi.stubGlobal('CSS', { supports: () => true });
    const f = fake({ change: 'both' }, ['value', 'reference']);
    mountKpi(el, f.ctx);
    f.setRows([row({ value: 110, reference: 100 })]);
    const change = q('.sc-kpi-change') as HTMLElement;
    expect(change.style.color).toBe('');
    f.setTokens({ '--sc-color-success': '#123456' });
    expect(change.style.color).toBe('rgb(18, 52, 86)');
  });

  it('T4: an empty token leaves the change in the inherited colour', () => {
    vi.stubGlobal('CSS', { supports: (_p: string, v: string) => v !== '' });
    const f = fake({}, ['value', 'reference']);
    f.setTokens({ '--sc-color-success': '' });
    mountKpi(el, f.ctx);
    f.setRows([row({ value: 110, reference: 100 })]);
    expect((q('.sc-kpi-change') as HTMLElement).style.color).toBe('');
  });

  it('T11: a paint that throws reports once, then the tile stops painting', () => {
    const f = fake();
    mountKpi(el, f.ctx);
    const bad = {
      key: 'x',
      get: () => {
        throw new Error('boom');
      },
      num: () => 1,
      time: () => undefined,
    } as SlotRow;
    f.setRows([bad]);
    f.setRows([bad]);
    expect(f.problems).toHaveLength(1);
    expect(f.problems[0]?.detail).toBe('boom');
  });

  it('dispose removes every listener and the DOM', () => {
    const f = fake();
    const tile = mountKpi(el, f.ctx);
    expect(f.listeners()).toBe(4);
    tile.dispose();
    expect(f.listeners()).toBe(0);
    expect(q('.sc-kpi')).toBeNull();
  });
});
