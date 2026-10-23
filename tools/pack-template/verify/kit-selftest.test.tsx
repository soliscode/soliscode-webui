/**
 * NOT part of the template: verify.sh copies this into its scratch copy only (#276, ADR-0045 §S6).
 *
 * The kit's own tests run in the repo, where vitest INLINES the SDK (a workspace symlink). An author's
 * install is under node_modules, where vitest EXTERNALIZES it: Node loads the kit, no plugin transforms
 * it, and its React is resolved from node_modules. These cases prove each failure the kit claims is
 * still caught THERE, one deliberately broken pack per class, and that the template itself passes with
 * nothing to note. verify.sh asserts every case below ran and passed, by name.
 */
import {
  definePack,
  type MountPanel,
  type PackModule,
  type PanelContext,
} from '@soliscode/panel-sdk';
import { checkPack } from '@soliscode/panel-sdk/testing';
import { createRoot, hydrateRoot } from 'react-dom/client';
import { describe, expect, it } from 'vitest';

import declaration from '../pack.json';

declare module 'vitest' {
  interface TaskMeta {
    /** What the kit ran, read from the JSON report by verify.sh. */
    kitRan?: readonly string[];
  }
}

import { listMount } from './list.js';

const entry = (pack: Partial<PackModule> & { views?: Record<string, MountPanel> }) => ({
  default: {
    ...definePack({ id: 'example', version: '1.0.0', contract: 1, views: { list: listMount } }),
    ...pack,
  },
});
const withList = (list: MountPanel) => entry({ views: { list } });
const failures = async (module: unknown): Promise<string> =>
  (await checkPack(module, declaration)).failures.join('\n');
const nothing = { dispose: () => undefined };

describe('kit selftest (installed kit)', () => {
  it('the template passes with no failures and nothing to note; what ran is recorded', async ({
    task,
  }) => {
    const report = await checkPack(await import('./index.js'), declaration);
    task.meta.kitRan = report.ran;
    expect(report.failures).toEqual([]);
    expect(report.notes).toEqual([]);
  });

  it('not the default export', async () => {
    expect(await failures({ pack: entry({}).default })).toContain('does not export a pack');
  });

  it('another version', async () => {
    expect(await failures(entry({ version: '2.0.0' }))).toContain('example@2.0.0 but pack.json');
  });

  it('another contract', async () => {
    expect(await failures(entry({ contract: 2 }))).toContain('built for contract 2');
  });

  it('a declared type with no mount', async () => {
    expect(await failures(entry({ views: {} }))).toContain("no mount for 'list'");
  });

  it('a misspelt mount', async () => {
    expect(await failures(entry({ views: { list: listMount, lsit: listMount } }))).toContain(
      "mounts 'lsit'"
    );
  });

  it('a mount that throws', async () => {
    expect(
      await failures(
        withList(() => {
          throw new Error('mount-boom');
        })
      )
    ).toContain('mount threw: mount-boom');
  });

  it('a mount that returns nothing', async () => {
    expect(await failures(withList((() => undefined) as unknown as MountPanel))).toContain(
      'did not return { dispose }'
    );
  });

  it('a dispose that throws', async () => {
    expect(
      await failures(
        withList(() => ({
          dispose: () => {
            throw new Error('dispose-boom');
          },
        }))
      )
    ).toContain('dispose threw: dispose-boom');
  });

  it('a data listener that throws', async () => {
    expect(
      await failures(
        withList((_el, ctx) => ({
          dispose: ctx.data.onChange(() => {
            throw new Error('listener-boom');
          }),
        }))
      )
    ).toContain('its data listener threw: listener-boom');
  });

  it('a component that throws while rendering (the kit and the pack share ONE React)', async () => {
    const Boom = (): never => {
      throw new Error('render-boom');
    };
    expect(
      await failures(
        withList((_el, ctx) => {
          ctx.render(<Boom />);
          return nothing;
        })
      )
    ).toContain('threw while rendering: render-boom');
  });

  it('a throw from a frame callback', async () => {
    expect(
      await failures(
        withList(() => {
          requestAnimationFrame(() => {
            throw new Error('frame-boom');
          });
          return nothing;
        })
      )
    ).toContain('an uncaught error while rendering: frame-boom');
  });

  it('createRoot', async () => {
    expect(
      await failures(
        withList((element) => {
          const root = createRoot(element);
          return { dispose: () => root.unmount() };
        })
      )
    ).toContain('called createRoot while mounting');
  });

  it('hydrateRoot', async () => {
    expect(
      await failures(
        withList((element) => {
          const root = hydrateRoot(element, <span />);
          return { dispose: () => root.unmount() };
        })
      )
    ).toContain('called hydrateRoot while mounting');
  });

  it('a problem reported with valid data', async () => {
    expect(
      await failures(
        withList((_el, ctx: PanelContext) => {
          ctx.reportProblem({ title: 'nope' });
          return nothing;
        })
      )
    ).toContain("(every slot bound): reported 'nope'");
  });

  it('a throw on an absent value', async () => {
    expect(
      await failures(
        withList((_el, ctx) => {
          const rows = ctx.data.mode === 'rows' ? ctx.data.rows() : [];
          if (rows.some((r) => r.get('label') === undefined)) {
            throw new Error('absent-boom'); // as `row.get('label').toUpperCase()` would
          }
          return nothing;
        })
      )
    ).toContain('(every value absent): mount threw: absent-boom');
  });

  it('a subscription left after dispose is noted, not failed', async () => {
    const report = await checkPack(
      withList((_el, ctx) => {
        ctx.theme.onChange(() => undefined);
        return nothing;
      }),
      declaration
    );
    expect(report.failures).toEqual([]);
    expect(report.notes.join('\n')).toContain('still subscribed after dispose: theme ×1');
  });
});
