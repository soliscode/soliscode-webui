import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// demo-system gauge acceptance (#123): the System Gauges panel — the demo's FIRST multi-view
// panel — renders two gauge dials (cpu total %, memory used %) over the server-filtered one-row
// subscriptions. Assertions read the ECharts option through the __SC_CHART_DEBUG seam, scoped
// PER VIEW (.sc-panel-view[data-view=…]) — the first-chart-under-panel helper would read the
// wrong view here.

interface GaugeState {
  type: string;
  min: number;
  max: number;
  value: number | null;
}

/** Read one gauge view's series state through the debug seam. */
async function readGauge(page: Page, viewId: string): Promise<GaugeState | undefined> {
  return page.evaluate((view) => {
    const root = document.querySelector(
      `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${view}"]`
    );
    if (!root) {
      return undefined;
    }
    const el = [...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
      (d) => (d as { __scChart?: unknown }).__scChart !== undefined
    ) as { __scChart?: { getOption(): unknown } } | undefined;
    const o = el?.__scChart?.getOption() as
      | { series?: { type?: string; min?: number; max?: number; data?: unknown[] }[] }
      | undefined;
    const s = o?.series?.[0];
    if (!s) {
      return undefined;
    }
    const datum = s.data?.[0];
    const value =
      typeof datum === 'number'
        ? datum
        : ((datum as { value?: number } | undefined)?.value ?? null);
    return {
      type: s.type ?? '',
      min: s.min ?? -1,
      max: s.max ?? -1,
      value: typeof value === 'number' && Number.isFinite(value) ? value : null,
    };
  }, viewId);
}

async function boot(page: Page): Promise<void> {
  await page.addInitScript(() => {
    (globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-tab', { hasText: 'System Gauges' })).toBeVisible({
    timeout: 15_000,
  });
}

/**
 * Read one dial's RENDERED geometry (#132) through zrender's scene graph. The production renderer
 * is CANVAS — there are no DOM nodes for the drawn text, and asserting the ECharts option would
 * only assert the code against itself — but zrender's display list survives the canvas renderer,
 * so the real painted rects are readable here and nowhere else in the test pyramid.
 */
async function readDialGeometry(
  page: Page,
  viewId: string
): Promise<
  | {
      container: { w: number; h: number };
      label?: { text: string; top: number; bottom: number; left: number; right: number };
      detail?: { top: number; bottom: number };
      arc?: { top: number; bottom: number; left: number; right: number };
    }
  | undefined
> {
  return page.evaluate((view) => {
    const root = document.querySelector(
      `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${view}"]`
    );
    const el = root
      ? ([...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
          (d) => (d as { __scChart?: unknown }).__scChart !== undefined
        ) as (HTMLElement & { __scChart?: unknown }) | undefined)
      : undefined;
    const chart = el?.__scChart as
      | {
          getWidth(): number;
          getHeight(): number;
          getZr(): {
            storage: {
              getDisplayList(): {
                type?: string;
                style?: { text?: string };
                getBoundingRect(): { x: number; y: number; width: number; height: number };
                transform?: number[];
              }[];
            };
          };
        }
      | undefined;
    if (!chart) {
      return undefined;
    }
    const rectOf = (
      d: {
        getBoundingRect(): { x: number; y: number; width: number; height: number };
        transform?: number[];
      } & Record<string, unknown>
    ): { top: number; bottom: number; left: number; right: number } => {
      const r = d.getBoundingRect();
      // The display list is in chart space; apply the element's own transform offset when present.
      const dx = d.transform ? (d.transform[4] ?? 0) : 0;
      const dy = d.transform ? (d.transform[5] ?? 0) : 0;
      return {
        left: r.x + dx,
        right: r.x + r.width + dx,
        top: r.y + dy,
        bottom: r.y + r.height + dy,
      };
    };
    const list = chart.getZr().storage.getDisplayList();
    const texts = list.filter((d) => typeof d.style?.text === 'string' && d.style.text !== '');
    const label = texts.find((d) => d.style?.text === 'CPU' || d.style?.text === 'Memory');
    const detail = texts.find((d) => (d.style?.text ?? '').includes('%'));
    // The axis arc is the widest non-text element painted.
    const arcs = list
      .filter((d) => d.style?.text === undefined)
      .map(rectOf)
      .sort((a, b) => b.right - b.left - (a.right - a.left));
    return {
      container: { w: chart.getWidth(), h: chart.getHeight() },
      ...(label ? { label: { text: label.style?.text ?? '', ...rectOf(label) } } : {}),
      ...(detail ? { detail: rectOf(detail) } : {}),
      ...(arcs[0] ? { arc: arcs[0] } : {}),
    };
  }, viewId);
}

// #132 acceptance: each dial DRAWS its region's name on the canvas — bottom for CPU, top for
// Memory — while the DOM band that used to carry it costs the region no height at all.
test('each dial draws its own name at its declared position, and the band costs no height', async ({
  page,
}) => {
  await boot(page);

  for (const [viewId, title] of [
    ['gauge-cpu', 'CPU'],
    ['gauge-memory', 'Memory'],
  ] as [string, string][]) {
    // The caption is accessible-name-only: still named for a screen reader, zero height on screen.
    const band = page.locator(
      `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${viewId}"] .sc-view-caption`
    );
    await expect(band).toHaveAttribute('id', `sc-view-caption:panel.gauges/${viewId}`);
    // POLL: the band is created synchronously at panel mount, but the claim that clips it lands a
    // tick later (React render → effect → claim), so a one-shot read can catch the visible band.
    await expect
      .poll(async () => (await band.boundingBox())?.height ?? 99, { timeout: 15_000 })
      .toBeLessThanOrEqual(1);

    // The name is PAINTED, and it is inside the container, centered on the dial's vertical axis.
    await expect
      .poll(async () => (await readDialGeometry(page, viewId))?.label?.text, { timeout: 20_000 })
      .toBe(title);
    const g = await readDialGeometry(page, viewId);
    const label = g?.label;
    const arc = g?.arc;
    const detail = g?.detail;
    expect(label).toBeDefined();
    expect(arc).toBeDefined();
    // No `!g` here: a truthy `g?.label` already narrows `g` to defined, so testing it again is
    // dead (and typescript-eslint's no-unnecessary-condition rejects it).
    if (!label || !arc || !detail) {
      throw new Error('dial geometry unavailable');
    }
    // Inside the region on every side — the rejected first candidate clipped the top label out.
    expect(label.top).toBeGreaterThanOrEqual(0);
    expect(label.bottom).toBeLessThanOrEqual(g.container.h);
    expect(label.left).toBeGreaterThanOrEqual(0);
    expect(label.right).toBeLessThanOrEqual(g.container.w);
    // Centered on the dial's vertical axis (x offset 0 by construction).
    const labelCx = (label.left + label.right) / 2;
    const arcCx = (arc.left + arc.right) / 2;
    expect(Math.abs(labelCx - arcCx)).toBeLessThanOrEqual(2);
    // Disjoint from the value readout — the two never overprint.
    expect(label.top >= detail.bottom || label.bottom <= detail.top).toBe(true);
    // And on the DECLARED side of the dial.
    if (viewId === 'gauge-cpu') {
      expect(label.top).toBeGreaterThan(arc.top); // bottom placement
    } else {
      expect(label.bottom).toBeLessThan(arc.bottom); // top placement
    }
  }
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
});

// #131 acceptance: the panel's two regions are NAMED. Before this, the panel rendered two
// identical unlabelled dials — the metadata declared "CPU"/"Memory" all along and the shell
// never drew them.
test('each gauge region is captioned with its declared view title and labelled for a11y', async ({
  page,
}) => {
  await boot(page);

  const regions: [string, string][] = [
    ['gauge-cpu', 'CPU'],
    ['gauge-memory', 'Memory'],
  ];
  for (const [viewId, title] of regions) {
    const leaf = page.locator(
      `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${viewId}"]`
    );
    const caption = leaf.locator('.sc-view-caption');
    // Hidden mode (#132) clips the band rather than removing it, so its TEXT is still the region's
    // accessible name — assert the text content, not visibility.
    await expect
      .poll(async () => (await caption.textContent()) ?? '', { timeout: 15_000 })
      .toBe(title);
    // The region is announced by that name (never a bare unlabelled group).
    await expect(leaf).toHaveAttribute('role', 'group');
    const captionId = await caption.getAttribute('id');
    expect(captionId).toBe(`sc-view-caption:panel.gauges/${viewId}`);
    await expect(leaf).toHaveAttribute('aria-labelledby', captionId ?? '');
  }
});

test('both gauge dials render and receive live values via the filtered one-row subscribe', async ({
  page,
}) => {
  await boot(page);

  for (const viewId of ['gauge-cpu', 'gauge-memory']) {
    await expect(
      page
        .locator(
          `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${viewId}"] .sc-chart canvas`
        )
        .first()
    ).toBeVisible({ timeout: 15_000 });
  }
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // Each dial is a gauge series with the declared bounds, and — the #123 blocker's regression
  // guard — the FILTERED subscription delivers the BOUND row's value, not whichever row a
  // positional window happened to land on. (This originally reasoned that cpu 'total' sorts LAST
  // in key order; since #136 made `cpu` a derived table its keys are the aggregate's
  // length-prefixed encoding, under which 'total' is mid-window. The filter is the binding either
  // way — that is the point of the guard.)
  for (const viewId of ['gauge-cpu', 'gauge-memory']) {
    await expect
      .poll(async () => (await readGauge(page, viewId))?.value, { timeout: 20_000 })
      .not.toBeNull();
    const state = await readGauge(page, viewId);
    expect(state?.type).toBe('gauge');
    expect(state?.min).toBe(0);
    expect(state?.max).toBe(100);
    expect(state?.value).toBeGreaterThanOrEqual(0);
    expect(state?.value).toBeLessThanOrEqual(100);
  }
});
