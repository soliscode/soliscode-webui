import { createElement, useEffect, useState, type ReactElement } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, describe, expect, it, vi } from 'vitest';

import {
  definePack,
  type MountPanel,
  type MountPanel2,
  type PackModule,
  type SeriesPoint,
} from '../contract.js';
import { parsePackDeclaration } from '../declaration.js';

import { assertPack, checkPack } from './check-pack.js';
import { fakePanel } from './fake-panel.js';

// The kit's own tests: one per failure it claims to catch (each is the mutation of a passing pack), and
// the passing packs it must not fail (ADR-0045 §S6, #276).

const LIST = {
  name: 'list',
  title: 'List',
  data: { mode: 'rows', window: 50 },
  slots: {
    label: { types: ['string'], required: true },
    value: { types: ['decimal', 'float64'], required: false },
  },
  options: [
    { id: 'limit', type: 'integer', title: 'Limit', default: 10, minimum: 1, maximum: 100 },
  ],
  settings: [{ id: 'kit.list.tint', type: 'color', title: 'Tint', scopes: ['global', 'panel'] }],
};
const CHART = {
  name: 'chart',
  title: 'Chart',
  data: { mode: 'series', x: 'time', seriesKey: 'name', upsert: 'append', downsample: 'none' },
  slots: {
    time: { types: ['timestamp'], required: true },
    price: { types: ['float64'], required: true },
    name: { types: ['string'], required: false },
  },
};
const DECLARATION = { id: 'kit', version: '1.0.0', contract: 1, viewTypes: [LIST, CHART] };

/** A React list that subscribes to its data and the tint setting, and cleans both up. */
function List({ ctx }: { ctx: Parameters<MountPanel>[1] }): ReactElement {
  const data = ctx.data;
  const [count, setCount] = useState(() => (data.mode === 'rows' ? data.rows().length : 0));
  useEffect(
    () =>
      data.onChange(() => {
        setCount(data.mode === 'rows' ? data.rows().length : 0);
      }),
    [data]
  );
  useEffect(() => ctx.settings.watch('kit.list.tint', () => undefined), [ctx]);
  const rows = data.mode === 'rows' ? data.rows() : [];
  return createElement(
    'ul',
    { 'data-count': count },
    rows.map((r) => createElement('li', { key: r.key }, String(r.get('label') ?? '—')))
  );
}

const list: MountPanel = (_element, ctx) => {
  ctx.render(createElement(List, { ctx }));
  return {
    dispose: () => {
      ctx.render(null);
    },
  };
};

/** An imperative series panel: draws on element, follows data and theme, unsubscribes on dispose. */
const chart: MountPanel = (element, ctx) => {
  const paint = (): void => {
    const series = ctx.data.mode === 'series' ? ctx.data.series() : new Map<string, unknown>();
    element.textContent = `${String(series.size)} series, ${typeof ctx.theme.echarts()}`;
  };
  paint();
  const offs = [ctx.data.onChange(paint), ctx.theme.onChange(paint)];
  return {
    dispose: () => {
      offs.forEach((off) => {
        off();
      });
    },
  };
};

/** The defined entries: `{ chart: undefined }` removes a mount. */
function mounts(all: Partial<Record<string, MountPanel>>): Record<string, MountPanel> {
  const out: Record<string, MountPanel> = {};
  for (const [name, mount] of Object.entries(all)) {
    if (mount !== undefined) {
      out[name] = mount;
    }
  }
  return out;
}

const good = (views: Partial<Record<string, MountPanel>> = {}): PackModule =>
  definePack({
    id: 'kit',
    version: '1.0.0',
    contract: 1,
    views: mounts({ list, chart, ...views }),
  });

/** A module whose default export is `pack`, as the shell imports a bundle. */
const entry = (pack: PackModule): { default: PackModule } => ({ default: pack });

afterEach(() => {
  vi.unstubAllEnvs();
  vi.unstubAllGlobals();
});

describe('a pack that does everything right passes', () => {
  it('rows with React UI and settings, series drawn imperatively', async () => {
    const report = await checkPack(entry(good()), DECLARATION);
    expect(report.failures).toEqual([]);
    expect(report.ok).toBe(true);
    expect(report.notes).toEqual([]);
    await assertPack(entry(good()), DECLARATION);
  });

  it('the report says exactly what ran: every type, every case, every step', async () => {
    const steps =
      'mounting, rendering, updating its data, changing theme, hidden, shown again, ' +
      'its region label changed, its settings changed, disposing';
    expect((await checkPack(entry(good()), DECLARATION)).ran).toEqual([
      `kit.list / every slot bound: ${steps}`,
      `kit.list / only the required slots bound: ${steps}`,
      `kit.list / every value absent: ${steps}`,
      `kit.chart / every slot bound: ${steps}`,
      `kit.chart / only the required slots bound: ${steps}`,
      `kit.chart / every value absent: ${steps}`,
    ]);
  });

  it('a pack that asserts the documented invariant (a required slot is always bound) passes', async () => {
    const strict: MountPanel = (el, ctx) => {
      if (!ctx.bound('label')) {
        throw new Error('the contract says label is always bound');
      }
      return list(el, ctx);
    };
    expect((await checkPack(entry(good({ list: strict })), DECLARATION)).failures).toEqual([]);
  });
});

describe('the module against its declaration (the shell refuses each)', () => {
  it('a pack that is not the DEFAULT export (the shell reads only that)', async () => {
    const report = await checkPack({ pack: good() }, DECLARATION);
    expect(report.failures).toEqual([
      'the entry module does not export a pack (definePack) as its default: pass the module, ' +
        "as `checkPack(await import('./index'), declaration)`",
    ]);
  });

  it('a declaration that does not parse', async () => {
    const report = await checkPack(good(), { ...DECLARATION, version: 'one' });
    expect(report.failures.join('\n')).toContain('pack.json /version');
  });

  it('another contract', async () => {
    const pack = { ...good(), contract: 99 } as unknown as PackModule;
    expect((await checkPack(entry(pack), DECLARATION)).failures).toContain(
      'the module is built for contract 99; shells implement 1, 2'
    );
  });

  it('a module whose contract is not its declaration’s (ADR-0048 D3)', async () => {
    const pack = { ...good(), contract: 2 } as unknown as PackModule;
    expect((await checkPack(entry(pack), DECLARATION)).failures).toContain(
      'the module is built for contract 2 but pack.json declares contract 1'
    );
  });

  it('another version', async () => {
    const pack = { ...good(), version: '1.0.1' };
    expect((await checkPack(entry(pack), DECLARATION)).failures).toContain(
      'the module is kit@1.0.1 but pack.json declares kit@1.0.0'
    );
  });

  it('a declared type with no mount', async () => {
    const pack = good({ chart: undefined });
    expect((await checkPack(entry(pack), DECLARATION)).failures).toEqual([
      "kit.chart: the module has no mount for 'chart'",
    ]);
  });

  it('a mount the declaration does not name', async () => {
    const pack = good({ chrat: chart });
    expect((await checkPack(entry(pack), DECLARATION)).failures).toEqual([
      "the module mounts 'chrat', which pack.json does not declare (a misspelt type?)",
    ]);
  });
});

/** The failures for a pack whose `list` view is `mount`. */
async function listFailures(mount: MountPanel): Promise<string[]> {
  return [...(await checkPack(entry(good({ list: mount })), DECLARATION)).failures];
}

describe('what the shell turns into a panel problem, the kit fails', () => {
  it('a mount that throws', async () => {
    const failures = await listFailures(() => {
      throw new Error('no element');
    });
    expect(failures).toContain('kit.list (every slot bound): mount threw: no element');
  });

  it('a mount that returns no instance', async () => {
    const failures = await listFailures((() => undefined) as unknown as MountPanel);
    expect(failures).toContain('kit.list (every slot bound): mount did not return { dispose }');
  });

  it('a dispose that throws', async () => {
    const failures = await listFailures(() => ({
      dispose: () => {
        throw new Error('already gone');
      },
    }));
    expect(failures).toContain('kit.list (every slot bound): dispose threw: already gone');
  });

  it('a data listener that throws', async () => {
    const failures = await listFailures((_el, ctx) => {
      const off = ctx.data.onChange(() => {
        throw new Error('bad row');
      });
      return { dispose: off };
    });
    expect(failures).toContain('kit.list (every slot bound): its data listener threw: bad row');
  });

  it('a component that throws while rendering', async () => {
    const Boom = (): ReactElement => {
      throw new Error('boom');
    };
    const failures = await listFailures((_el, ctx) => {
      ctx.render(createElement(Boom));
      return { dispose: () => undefined };
    });
    expect(failures).toContain('kit.list (every slot bound): threw while rendering: boom');
  });

  it('a throw from a frame callback (outside every boundary)', async () => {
    const failures = await listFailures(() => {
      requestAnimationFrame(() => {
        throw new Error('late paint');
      });
      return { dispose: () => undefined };
    });
    expect(failures.join('\n')).toContain(
      'kit.list (every slot bound): an uncaught error while rendering: late paint'
    );
  });

  it('a problem reported although every slot is bound to valid data', async () => {
    const failures = await listFailures((_el, ctx) => {
      ctx.reportProblem({ title: 'No data', detail: 'nothing bound' });
      return { dispose: () => undefined };
    });
    expect(failures).toEqual([
      "kit.list (every slot bound): reported 'No data' (nothing bound) although every slot is bound to valid data",
    ]);
  });

  it('a throw on an absent value (reachable: a row without the field)', async () => {
    const failures = await listFailures((element, ctx) => {
      const draw = (): void => {
        const rows = ctx.data.mode === 'rows' ? ctx.data.rows() : [];
        element.textContent = rows.map((r) => String(r.get('label')).toUpperCase()).join();
        if (rows.some((r) => r.get('label') === undefined)) {
          throw new Error('label is undefined');
        }
      };
      draw();
      return { dispose: ctx.data.onChange(draw) };
    });
    expect(failures).toContain('kit.list (every value absent): mount threw: label is undefined');
  });
});

describe('createRoot: a pack renders React through ctx.render only (D4)', () => {
  it('a root made while mounting', async () => {
    const failures = await listFailures((element) => {
      const root = createRoot(element);
      return {
        dispose: () => {
          root.unmount();
        },
      };
    });
    expect(failures).toContain(
      'kit.list (every slot bound): called createRoot while mounting: render React UI with ctx.render, never your own root (D4)'
    );
  });

  it('a root made in an effect, after the first render', async () => {
    const Sneaky = (): ReactElement => {
      useEffect(() => {
        const root = createRoot(document.createElement('div'));
        return () => {
          queueMicrotask(() => {
            root.unmount();
          });
        };
      }, []);
      return createElement('span');
    };
    const failures = await listFailures((_el, ctx) => {
      ctx.render(createElement(Sneaky));
      return { dispose: () => undefined };
    });
    expect(failures.join('\n')).toContain('called createRoot while rendering');
  });

  it("the kit's OWN root is not counted (a React pack passes)", async () => {
    expect((await checkPack(entry(good()), DECLARATION)).failures).toEqual([]);
  });

  it('without panelPackTest() the kit fails rather than skip the check', async () => {
    vi.stubEnv('SC_PANEL_KIT_GUARD', '');
    const report = await checkPack(entry(good()), DECLARATION);
    expect(report.ok).toBe(false);
    expect(report.failures[0]).toContain('not running under panelPackTest()');
  });
});

describe('a subscription left after dispose is a NOTE: the shell drops it (#276)', () => {
  it('a data listener left behind', async () => {
    const report = await checkPack(
      entry(
        good({
          list: (_el, ctx) => {
            ctx.data.onChange(() => undefined);
            return { dispose: () => undefined };
          },
        })
      ),
      DECLARATION
    );
    expect(report.failures).toEqual([]);
    expect(report.notes).toContain(
      'kit.list (every slot bound): still subscribed after dispose: data ×1'
    );
  });

  it('a settings watch and a theme listener left behind', async () => {
    const report = await checkPack(
      entry(
        good({
          list: (_el, ctx) => {
            ctx.settings.watch('kit.list.tint', () => undefined);
            ctx.theme.onChange(() => undefined);
            return { dispose: () => undefined };
          },
        })
      ),
      DECLARATION
    );
    expect(report.notes).toContain(
      'kit.list (every slot bound): still subscribed after dispose: settings.watch ×1, theme ×1'
    );
  });
});

describe('the fake context is the shell’s, where it matters', () => {
  const vt = (): NonNullable<ReturnType<typeof viewType>> => {
    const v = viewType('kit.list');
    if (v === undefined) {
      throw new Error('no view type');
    }
    return v;
  };
  const viewType = (type: string) =>
    parsePackDeclaration(DECLARATION).declaration?.viewTypes.get(type);

  it('options resolve through the shell’s resolveOptions: an invalid value takes the default', async () => {
    const panel = fakePanel(vt(), { config: { limit: 1000 } });
    expect(panel.ctx.options).toEqual({ limit: 10 });
    await panel.close();
  });

  it('settings are a real service: a declared setting changes and its watcher hears it', async () => {
    const panel = fakePanel(vt());
    const heard: unknown[] = [];
    const off = panel.ctx.settings.watch('kit.list.tint', (v) => heard.push(v));
    await panel.changeSettings();
    expect(heard).toEqual(['#336699']);
    off();
    await panel.close();
  });

  it('a keyed series has two series; absent values leave them empty', async () => {
    const series = parsePackDeclaration(DECLARATION).declaration?.viewTypes.get('kit.chart');
    if (series === undefined) {
      throw new Error('no view type');
    }
    const full = fakePanel(series);
    const empty = fakePanel(series, { values: 'absent' });
    const data = (p: typeof full): ReadonlyMap<string, readonly SeriesPoint[]> =>
      p.ctx.data.mode === 'series' ? p.ctx.data.series() : new Map();
    expect([...data(full).keys()]).toEqual(['series-A', 'series-B']);
    expect(data(full).get('series-A')?.[0]?.get('price')).toBe(100.5);
    expect([...data(empty).values()].map((s) => s.length)).toEqual([0, 0]);
    await full.close();
    await empty.close();
  });

  it('after retire, render and reportProblem do nothing (the shell’s ctx goes dead)', async () => {
    const panel = fakePanel(vt());
    panel.retire();
    panel.ctx.reportProblem({ title: 'late' });
    panel.ctx.render(createElement('b'));
    expect(panel.problems).toEqual([]);
    expect(panel.rendered).toBeNull();
    await panel.close();
  });
});

describe('contract 2: commands (ADR-0048, #299)', () => {
  const TRADE = {
    ...LIST,
    commands: [
      {
        id: 'buy',
        title: 'Buy',
        params: [
          { id: 'symbol', type: 'string' },
          { id: 'price', type: 'decimal' },
        ],
      },
    ],
  };
  const DECL2 = { id: 'kit', version: '1.0.0', contract: 2, viewTypes: [TRADE] };
  const pack2 = (mount: MountPanel2): PackModule =>
    definePack({ id: 'kit', version: '1.0.0', contract: 2, views: { list: mount } });

  it('a contract-2 pack that sends only on a gesture passes', async () => {
    const quiet: MountPanel2 = (el, ctx) => {
      el.addEventListener('click', () => {
        void ctx.commands.send('buy', { symbol: 'S', price: '1' });
      });
      return list(el, ctx);
    };
    const report = await checkPack(entry(pack2(quiet)), DECL2);
    expect(report.failures).toEqual([]);
  });

  it('a pack that sends with no user gesture fails', async () => {
    const eager: MountPanel2 = (el, ctx) => {
      void ctx.commands.send('buy', { symbol: 'S', price: '1' });
      return list(el, ctx);
    };
    const report = await checkPack(entry(pack2(eager)), DECL2);
    expect(report.failures).toContain(
      "kit.list (every slot bound): sent 'buy' with no user gesture"
    );
  });

  it('a contract-1 mount receives no commands key at all, as in the shell', async () => {
    const seen: boolean[] = [];
    const probe: MountPanel = (el, ctx) => {
      seen.push('commands' in ctx);
      return list(el, ctx);
    };
    await checkPack(entry(good({ list: probe })), DECLARATION);
    expect(seen.length).toBeGreaterThan(0);
    expect(seen.every((has) => !has)).toBe(true);
  });

  it('the fake checks a send against the declaration, and goes dead on retire', async () => {
    const decl = parsePackDeclaration(DECL2).declaration;
    const vt = decl?.viewTypes.get('kit.list');
    if (vt === undefined) {
      throw new Error('no view type');
    }
    const panel = fakePanel(vt, { mapped: ['buy'] });
    expect(panel.ctx.commands.available('buy')).toBe(true);
    expect(panel.ctx.commands.available('sell')).toBe(false);
    expect(await panel.ctx.commands.send('buy', { symbol: 'S', price: '1.5' })).toEqual({
      status: 'done',
    });
    expect(await panel.ctx.commands.send('buy', { symbol: 'S', price: 1.5 })).toEqual({
      status: 'not-sent',
      message: "'price' must be a plain decimal string of at most 64 characters",
    });
    panel.retire();
    expect(panel.ctx.commands.available('buy')).toBe(false);
    expect(await panel.ctx.commands.send('buy', { symbol: 'S', price: '1' })).toEqual({
      status: 'not-sent',
      message: 'This panel is closed.',
    });
    expect(panel.sent.map((s) => s.outcome.status)).toEqual(['done', 'not-sent', 'not-sent']);
    await panel.close();
  });
});
