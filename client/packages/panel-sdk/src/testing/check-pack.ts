/**
 * The pack kit (ADR-0045 D11, §S6; #276): does this pack's module agree with its declaration, and does
 * every view type it declares mount, update and dispose on the context the shell would give it?
 *
 * Every FAILURE here is something the shell turns into a panel problem or refuses outright, so a pack
 * that fails the kit would show a problem to a user. Run it from a test under `panelPackTest()`:
 *
 *   import { assertPack } from '@soliscode/panel-sdk/testing';
 *   it('passes the panel pack kit', async () => assertPack(await import('./index'), declaration));
 *
 * Limits: a throw from a TIMER callback or an unhandled rejection is a Node error under vitest's
 * jsdom, not a window error event, so the kit does not attribute it (vitest reports it and fails the
 * run); work deferred past a frame is not seen; and checks share global hooks, so do not run two at
 * once (`it.concurrent`).
 *
 * It takes the pack's ENTRY MODULE, not the pack: the shell imports the bundle and reads its DEFAULT
 * export, so a pack exported under any other name passes nothing and loads as a problem.
 */
import type { PackModule, PanelContext, PanelContext2, PanelInstance } from '../contract.js';
import {
  SUPPORTED_CONTRACTS,
  parsePackDeclaration,
  type PackDeclaration,
  type ViewTypeDeclaration,
} from '../declaration.js';

import { fakePanel, type FakePanel, type FakePanelOptions } from './fake-panel.js';
import { guardInstalled, takeUnwatchedRoots, watchRoots } from './hook.js';

export interface PackReport {
  readonly ok: boolean;
  /** What the shell would refuse or show as a problem. */
  readonly failures: readonly string[];
  /**
   * What is worth knowing but not a failure: a problem reported where the data allows one, and a
   * subscription still held after dispose (the shell drops those itself, #276).
   */
  readonly notes: readonly string[];
  /** What ran, one line per view type and case: `<type> / <case>: <step>, <step>, …`. */
  readonly ran: readonly string[];
}

/** The cases each view type runs through (§S6). */
interface Case {
  readonly name: string;
  readonly options: FakePanelOptions;
  /** Case 1 only: the data is valid, so a reported problem is a failure. */
  readonly problemIsFailure: boolean;
}

function casesFor(vt: ViewTypeDeclaration): Case[] {
  const slots = Object.entries(vt.slots);
  const required = slots.filter(([, s]) => s.required).map(([name]) => name);
  const out: Case[] = [{ name: 'every slot bound', options: {}, problemIsFailure: true }];
  if (required.length < slots.length) {
    out.push({
      name: 'only the required slots bound',
      options: { bound: required },
      problemIsFailure: false,
    });
  }
  // Not "a required slot unbound": the contract says bound() is always true for one, and the shell's
  // pre-check makes it so (D8). This is the reachable form of a missing value.
  out.push({
    name: 'every value absent',
    options: { values: 'absent' },
    problemIsFailure: false,
  });
  return out;
}

const message = (error: unknown): string =>
  error instanceof Error ? error.message : String(error);

/**
 * Check a pack's entry module (`await import('./index')`) against its raw `pack.json`, parsed with the
 * shared rules the server and the shell use. Never throws for a pack's failure.
 */
export async function checkPack(entry: unknown, declaration: unknown): Promise<PackReport> {
  const failures: string[] = [];
  const notes: string[] = [];
  const ran: string[] = [];
  if (!guardInstalled()) {
    failures.push(
      'the createRoot check cannot run: the kit is not running under panelPackTest() ' +
        "(vitest.config: `export default panelPackTest()` from '@soliscode/panel-sdk/vite')"
    );
  }
  for (const kind of takeUnwatchedRoots()) {
    failures.push(
      `${kind} was called outside any of the kit's mounts (at the pack's import, or in a test, before ` +
        'this check): render React UI with ctx.render, never your own root (D4)'
    );
  }
  const parsed = parsePackDeclaration(declaration);
  if (parsed.declaration === undefined) {
    for (const e of parsed.errors) {
      failures.push(`pack.json ${e.path}: ${e.message}`);
    }
    return { ok: false, failures, notes, ran };
  }
  const decl = parsed.declaration;
  // The shell's operatorLoad (app-shell packs.ts): the bundle's DEFAULT export, a definePack object.
  const pack = (entry as { default?: unknown } | null | undefined)?.default;
  const views = (pack as { views?: unknown } | null | undefined)?.views;
  if (typeof pack !== 'object' || pack === null || typeof views !== 'object' || views === null) {
    failures.push(
      'the entry module does not export a pack (definePack) as its default: pass the module, ' +
        "as `checkPack(await import('./index'), declaration)`"
    );
    return { ok: false, failures, notes, ran };
  }
  return checkModule(pack as PackModule, decl, failures, notes, ran);
}

async function checkModule(
  pack: PackModule,
  decl: PackDeclaration,
  failures: string[],
  notes: string[],
  ran: string[]
): Promise<PackReport> {
  // The shell's checkModule (app-shell packs.ts): refused outright, for every panel of the pack.
  if (!SUPPORTED_CONTRACTS.includes(pack.contract)) {
    failures.push(
      `the module is built for contract ${String(pack.contract)}; shells implement ${SUPPORTED_CONTRACTS.join(', ')}`
    );
  } else if (pack.contract !== decl.contract) {
    failures.push(
      `the module is built for contract ${String(pack.contract)} but pack.json declares contract ${String(decl.contract)}`
    );
  }
  if (pack.id !== decl.id || pack.version !== decl.version) {
    failures.push(
      `the module is ${pack.id}@${pack.version} but pack.json declares ${decl.id}@${decl.version}`
    );
  }
  const declared = new Set([...decl.viewTypes.values()].map((vt) => vt.name));
  for (const name of Object.keys(pack.views)) {
    if (!declared.has(name)) {
      failures.push(
        `the module mounts '${name}', which pack.json does not declare (a misspelt type?)`
      );
    }
  }
  for (const vt of decl.viewTypes.values()) {
    const mount = mounter(pack, vt.name);
    if (mount === undefined) {
      failures.push(`${vt.type}: the module has no mount for '${vt.name}'`);
      continue;
    }
    for (const c of casesFor(vt)) {
      await runCase(vt, mount, c, failures, notes, ran);
    }
  }
  return { ok: failures.length === 0, failures, notes, ran };
}

/** {@link checkPack}, throwing an Error that lists every failure. */
export async function assertPack(entry: unknown, declaration: unknown): Promise<PackReport> {
  const report = await checkPack(entry, declaration);
  if (!report.ok) {
    throw new Error(
      `the panel pack failed the kit:\n${report.failures.map((f) => `  - ${f}`).join('\n')}`
    );
  }
  return report;
}

/** A view's mount, handed the context its contract defines: contract 1's has no `commands` (as in the shell). */
type Mounter = (element: HTMLElement, ctx: PanelContext2) => PanelInstance;

function mounter(pack: PackModule, name: string): Mounter | undefined {
  if (!Object.hasOwn(pack.views, name)) {
    return undefined;
  }
  if (pack.contract === 2) {
    const mount = pack.views[name];
    return typeof mount === 'function' ? (element, ctx) => mount(element, ctx) : undefined;
  }
  const mount = pack.views[name];
  return typeof mount === 'function'
    ? (element, ctx) => mount(element, contractOne(ctx))
    : undefined;
}

/** Contract 1's context: the key itself is absent, not undefined. */
export function contractOne(ctx: PanelContext2): PanelContext {
  // Listed, not spread-and-dropped: a new contract-1 member that is not copied here fails to compile.
  return {
    data: ctx.data,
    bound: (slot) => ctx.bound(slot),
    options: ctx.options,
    settings: ctx.settings,
    theme: ctx.theme,
    visibility: ctx.visibility,
    regionLabel: ctx.regionLabel,
    selection: ctx.selection,
    render: (node) => {
      ctx.render(node);
    },
    reportProblem: (problem) => {
      ctx.reportProblem(problem);
    },
  };
}

async function runCase(
  vt: ViewTypeDeclaration,
  mount: Mounter,
  c: Case,
  failures: string[],
  notes: string[],
  ran: string[]
): Promise<void> {
  const where = `${vt.type} (${c.name})`;
  const done: string[] = [];
  let step = 'mounting';
  const fail = (what: string): void => {
    failures.push(`${where}: ${what}`);
  };
  const stopRoots = watchRoots((kind) => {
    fail(`called ${kind} while ${step}: render React UI with ctx.render, never your own root (D4)`);
  });
  const onError = (event: ErrorEvent): void => {
    // Recorded here, so not reported again by the DOM as an unhandled error.
    event.preventDefault();
    fail(`an uncaught error while ${step}: ${message(event.error ?? event.message)}`);
  };
  window.addEventListener('error', onError);
  let fake: FakePanel | undefined;
  try {
    fake = fakePanel(vt, c.options);
    const panel = fake;
    const reportNew = errorReporter(panel, fail);
    let instance: PanelInstance | undefined;
    try {
      done.push('mounting');
      instance = mount(panel.element, panel.ctx);
    } catch (error) {
      fail(`mount threw: ${message(error)}`);
      return;
    }
    if (typeof (instance as Partial<PanelInstance> | undefined)?.dispose !== 'function') {
      fail('mount did not return { dispose }');
      return;
    }
    const steps: [string, () => void | Promise<void>][] = [
      ['rendering', () => undefined],
      [
        'updating its data',
        () => {
          panel.change();
        },
      ],
      [
        'changing theme',
        () => {
          panel.toggleTheme();
        },
      ],
      [
        'hidden',
        () => {
          panel.setVisible(false);
        },
      ],
      [
        'shown again',
        () => {
          panel.change();
          panel.setVisible(true);
        },
      ],
      [
        'its region label changed',
        () => {
          panel.setRegionLabel('Renamed region');
        },
      ],
      ['its settings changed', () => panel.changeSettings()],
    ];
    for (const [name, run] of steps) {
      step = name;
      done.push(name);
      try {
        await run();
      } catch (error) {
        fail(`threw while ${name}: ${message(error)}`);
      }
      await panel.flush();
      reportNew();
    }
    step = 'disposing';
    done.push('disposing');
    try {
      instance.dispose();
    } catch (error) {
      fail(`dispose threw: ${message(error)}`);
    }
    panel.retire();
    // Two frames: a frame the pack's last step scheduled may schedule one more before it is done.
    await panel.flush(2);
    reportNew();
    // Every step above is the shell's or the data's doing, never the user's: a command is a user's act
    // (ADR-0048 D3), so a send here is one no user asked for.
    for (const s of panel.sent) {
      fail(`sent '${s.intent}' with no user gesture`);
    }
    const held = Object.entries(panel.subscriptions());
    if (held.length > 0) {
      // The shell drops every subscription a pack holds when it disposes it, so this is not a problem a
      // user would see; it is usually a resource the pack's own dispose forgot.
      notes.push(
        `${where}: still subscribed after dispose: ${held.map(([k, n]) => `${k} ×${String(n)}`).join(', ')}`
      );
    }
    for (const p of panel.problems) {
      const text = `reported '${p.title}'${p.detail === undefined ? '' : ` (${p.detail})`}`;
      if (c.problemIsFailure) {
        fail(`${text} although every slot is bound to valid data`);
      } else {
        notes.push(`${where}: ${text}`);
      }
    }
  } finally {
    ran.push(`${vt.type} / ${c.name}: ${done.join(', ')}`);
    stopRoots();
    window.removeEventListener('error', onError);
    await fake?.close();
  }
}

/** Reports each listener and render error of `panel` once, as a failure, as it appears. */
function errorReporter(panel: FakePanel, fail: (what: string) => void): () => void {
  let listeners = 0;
  let renders = 0;
  return () => {
    for (const { kind, error } of panel.listenerErrors.slice(listeners)) {
      fail(`its ${kind} listener threw: ${message(error)}`);
    }
    for (const error of panel.renderErrors.slice(renders)) {
      fail(`threw while rendering: ${message(error)}`);
    }
    listeners = panel.listenerErrors.length;
    renders = panel.renderErrors.length;
  };
}
