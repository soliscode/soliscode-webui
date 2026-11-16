/**
 * `kpi`, the KPI or stat tile (#278; docs/design/features/kpi-tile.md): one value, its change against a
 * reference, and a trend line.
 *
 * A DECLARED core type (ADR-0052): written on the public panel contract only, as a pack panel is, which is
 * the doc 16 G4 proof for core types. Rendering is plain DOM. Every author string (`label`, `prefix`,
 * `suffix`) is written with `textContent`, and every colour is checked by `CSS.supports` and assigned
 * through the CSSOM, never written into markup (T4, T8). Each paint is a function of the window and the
 * options (kpi-model.ts), so the tile keeps no history of its own.
 */
import type { MountPanel, PanelContext, PanelInstance } from '@soliscode/panel-sdk';

import { EMPTY_TEXT, kpiOptions, kpiPaint, sparkPoints, type Tone } from './kpi-model.js';

const SVG_NS = 'http://www.w3.org/2000/svg';

const ROOT_STYLE =
  'height:100%;box-sizing:border-box;padding:8px 12px;overflow:hidden;container-type:size;' +
  'display:flex;flex-direction:column;justify-content:center;gap:2px;font-variant-numeric:tabular-nums';
const LINE_STYLE = 'white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:100%';
const LABEL_STYLE = `${LINE_STYLE};font-size:clamp(12px,9cqmin,18px)`;
const VALUE_STYLE = `${LINE_STYLE};font-size:clamp(16px,30cqmin,72px);font-weight:600;line-height:1.15`;
const CHANGE_STYLE = `${LINE_STYLE};font-size:clamp(12px,11cqmin,24px)`;
const TREND_STYLE = 'width:100%;height:clamp(16px,22cqh,72px);flex:none;overflow:visible';

const TONE_TOKENS: Record<Tone, string> = {
  good: '--sc-color-success',
  bad: '--sc-color-error',
  neutral: '--sc-color-text-secondary',
};

/** A theme colour the tile may paint, or '' (inherit): only a value the browser parses as a colour (T4). */
export function paintable(value: string | undefined): string {
  if (value === undefined || value === '') {
    return '';
  }
  const supported =
    typeof CSS === 'undefined' ||
    typeof CSS.supports !== 'function' ||
    CSS.supports('color', value);
  return supported ? value : '';
}

export const mountKpi: MountPanel = (element: HTMLElement, ctx: PanelContext): PanelInstance => {
  const options = kpiOptions(ctx.options);
  const timeBound = ctx.bound('time');

  const root = document.createElement('div');
  root.className = 'sc-kpi';
  root.setAttribute('role', 'group');
  root.style.cssText = ROOT_STYLE;
  const label = document.createElement('div');
  label.className = 'sc-kpi-label';
  label.style.cssText = LABEL_STYLE;
  const value = document.createElement('div');
  value.className = 'sc-kpi-value';
  value.style.cssText = VALUE_STYLE;
  const change = document.createElement('div');
  change.className = 'sc-kpi-change';
  change.style.cssText = CHANGE_STYLE;
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('class', 'sc-kpi-trend');
  svg.setAttribute('viewBox', '0 0 100 100');
  svg.setAttribute('preserveAspectRatio', 'none');
  svg.setAttribute('aria-hidden', 'true');
  svg.setAttribute('focusable', 'false');
  svg.style.cssText = TREND_STYLE;
  const line = document.createElementNS(SVG_NS, 'polyline');
  line.setAttribute('fill', 'none');
  line.setAttribute('stroke-width', '1.5');
  line.setAttribute('stroke-linejoin', 'round');
  line.setAttribute('vector-effect', 'non-scaling-stroke');
  svg.appendChild(line);
  if (options.label !== '') {
    label.textContent = options.label;
    root.appendChild(label);
  }
  root.append(value, change, svg);
  element.appendChild(root);

  const name = (): void => {
    const accessible = options.label !== '' ? options.label : (ctx.regionLabel.get() ?? '');
    if (accessible === '') {
      root.removeAttribute('aria-label');
    } else {
      root.setAttribute('aria-label', accessible);
    }
  };

  let failed = false;
  let stopped = false;
  const paint = (): void => {
    if (failed || stopped || !ctx.visibility.visible) {
      return;
    }
    try {
      const view = kpiPaint(ctx.data.mode === 'rows' ? ctx.data.rows() : [], timeBound, options);
      label.style.color = paintable(ctx.theme.token(TONE_TOKENS.neutral));
      value.textContent = view.empty
        ? EMPTY_TEXT
        : `${options.prefix}${view.value}${options.suffix}`;
      if (view.change === undefined) {
        change.textContent = '';
        change.hidden = true;
      } else {
        const arrow =
          view.change.direction === 'up' ? '▲ ' : view.change.direction === 'down' ? '▼ ' : '';
        change.textContent = `${arrow}${view.change.text}`;
        change.style.color = paintable(ctx.theme.token(TONE_TOKENS[view.change.tone]));
        change.hidden = false;
      }
      const points = sparkPoints(view.trend);
      line.setAttribute('points', points);
      line.style.stroke = paintable(ctx.theme.token('--sc-color-primary')) || 'currentColor';
      svg.style.display = points === '' ? 'none' : '';
    } catch (error) {
      // One report, then the tile stops painting (T11): a paint that throws once throws again.
      failed = true;
      ctx.reportProblem({
        title: 'The KPI tile could not draw its value.',
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };

  name();
  paint();
  const offs = [
    ctx.data.onChange(paint),
    ctx.visibility.onChange((visible) => {
      if (visible) {
        paint();
      }
    }),
    ctx.theme.onChange(paint),
    ctx.regionLabel.onChange(name),
  ];
  return {
    dispose: () => {
      stopped = true;
      for (const off of offs) {
        off();
      }
      root.remove();
    },
  };
};
