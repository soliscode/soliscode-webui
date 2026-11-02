import {
  createFrameScheduler,
  type ConnectionClient,
  type SubscribeSpec,
} from '@soliscode/connection';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { ViewModel, ViewParam } from './interpreter.js';
import type { ParamChoice } from './param-control.js';
import type { MountPortal } from './portal-mount.js';
import type { MountedView, PanelHost } from './panel-host.js';
import { createPanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection } from './panel-selection.js';
import { mountScopedTableView } from './scoped-table-view.js';
import type { ViewScope } from './view-scope.js';

/**
 * Re-scoping a table view (#317, ADR-0035 §4): a param change REMOUNTS the inner table on the new
 * scope, so the old subscription is disposed and a fresh one opens. The inner mount is a recorder
 * here; `table-view.test.ts` pins what a scope puts on the wire.
 */
describe('mountScopedTableView — re-scoping (#317)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    container.remove();
  });

  /** A master-detail list: the agents of the selected run. `runId` is NOT a source param. */
  function agents(overrides: Partial<ViewModel> = {}): ViewModel {
    return {
      id: 'agents',
      title: 'Agents',
      type: 'table',
      table: 'agents',
      columns: [{ ref: 'runId', flashOnChange: false }],
      defaultSort: [],
      params: { run: { scopes: 'runId' } },
      ...overrides,
    };
  }

  function host(
    initialViewState?: unknown,
    setViewState: (state: unknown) => void = vi.fn()
  ): PanelHost {
    return {
      initialViewState,
      setViewState,
      selection: createPanelSelection(),
      link: createPanelLinkOverlay(),
      requestReload: vi.fn(),
    } as unknown as PanelHost;
  }

  /** Records each inner mount's scope and whether it has been disposed. */
  function recorder(): {
    mounts: { scope: ViewScope; disposed: boolean }[];
    mountInner: (into: HTMLElement, scope: ViewScope) => MountedView;
  } {
    const mounts: { scope: ViewScope; disposed: boolean }[] = [];
    return {
      mounts,
      mountInner: (_into, scope) => {
        const entry = { scope, disposed: false };
        mounts.push(entry);
        return {
          dispose: () => {
            entry.disposed = true;
          },
        };
      },
    };
  }

  const runClause = (run: string): ViewScope => ({
    clauses: [{ column: 'runId', op: 'eq', values: [run] }],
    params: {},
  });

  it('mounts UNSET, with no subscription, until a value arrives', () => {
    const r = recorder();
    mountScopedTableView(container, agents(), r.mountInner, host());
    expect(r.mounts).toHaveLength(0);
    expect(container.querySelector('[data-testid="scoped-table-unset"]')).not.toBeNull();
  });

  it('a new value re-scopes: the old mount is disposed and a fresh one opens on the new scope', () => {
    const r = recorder();
    const setViewState = vi.fn();
    const view = mountScopedTableView(
      container,
      agents(),
      r.mountInner,
      host(undefined, setViewState)
    );

    view.params.set({ run: 'R1' });
    expect(r.mounts.map((m) => m.scope)).toEqual([runClause('R1')]);

    view.params.set({ run: 'R2' });
    expect(r.mounts.map((m) => m.scope)).toEqual([runClause('R1'), runClause('R2')]);
    expect(r.mounts.map((m) => m.disposed)).toEqual([true, false]);
    expect(setViewState).toHaveBeenLastCalledWith({ params: { run: 'R2' } });
  });

  it('re-delivering the same value does not tear the subscription down and re-open it', () => {
    const r = recorder();
    const view = mountScopedTableView(container, agents(), r.mountInner, host());
    view.params.set({ run: 'R1' });
    view.params.set({ run: 'R1' });
    expect(r.mounts).toHaveLength(1);
    expect(r.mounts[0]?.disposed).toBe(false);
  });

  it('a source param travels as a param, a plain column as a clause — one view, both channels', () => {
    const r = recorder();
    const view = mountScopedTableView(
      container,
      agents({
        params: { run: { scopes: 'runId' }, desk: { scopes: 'deskCol' } },
        sourceParams: [{ id: 'desk', column: 'deskCol', required: false }],
      }),
      r.mountInner,
      host()
    );
    view.params.set({ run: 'R1', desk: 'D9' });
    expect(r.mounts[0]?.scope).toEqual({
      clauses: [{ column: 'runId', op: 'eq', values: ['R1'] }],
      params: { desk: 'D9' },
    });
  });

  it('restores the persisted scope on remount, so a reload comes back scoped rather than UNSET', () => {
    const r = recorder();
    mountScopedTableView(container, agents(), r.mountInner, host({ params: { run: 'R7' } }));
    expect(r.mounts.map((m) => m.scope)).toEqual([runClause('R7')]);
  });

  /** A param with a dropdown fed from the `runs` table (ADR-0033 §2 on a table view, #323). */
  const controlled = (label: string, scopes: string): ViewParam => ({
    scopes,
    control: {
      kind: 'dropdown',
      label,
      from: {
        table: 'runs',
        value: scopes,
        label: 'name',
        orderBy: { column: 'started', direction: 'desc' },
        limit: 50,
      },
    },
  });

  /** A connection that records each subscribe and answers nothing — enough for the choice feed. */
  function connection(): {
    connection: ConnectionClient;
    specs: SubscribeSpec[];
    closed: number[];
  } {
    const specs: SubscribeSpec[] = [];
    const closed: number[] = [];
    const off = (): (() => void) => () => undefined;
    return {
      specs,
      closed,
      connection: {
        subscribe: (spec: SubscribeSpec) => {
          const index = specs.push(spec) - 1;
          return {
            onSubscribed: off,
            onDelta: off,
            onResnapshot: off,
            onReject: off,
            unsubscribe: () => closed.push(index),
          };
        },
      } as unknown as ConnectionClient,
    };
  }

  /** A portal recording each mount and its last render, so the control's props can be asserted. */
  function portal(): { mountPortal: MountPortal; mounts: string[]; last: () => unknown[] } {
    const mounts: string[] = [];
    let last: unknown[] = [];
    return {
      mounts,
      last: () => last,
      mountPortal: (key: string) => {
        mounts.push(key);
        return {
          render: (node: unknown) => {
            last = node as unknown[];
          },
          dispose: () => undefined,
        };
      },
    };
  }

  interface ControlProps {
    label: string;
    value: string | undefined;
    choices: ParamChoice[];
    onPick: (value: string) => void;
  }
  const controlsOf = (rendered: unknown[]): ControlProps[] =>
    rendered.map((element) => (element as { props: ControlProps }).props);

  const frames = createFrameScheduler({
    raf: (cb: () => void) => {
      cb();
      return 0;
    },
  });

  function mountControlled(params: Record<string, ViewParam>, initialViewState?: unknown) {
    const r = recorder();
    const c = connection();
    const p = portal();
    const toolbarHost = document.createElement('div');
    const action = document.createElement('span'); // what the action toolbar already put there
    toolbarHost.append(action);
    const view = mountScopedTableView(
      container,
      agents({ params }),
      r.mountInner,
      host(initialViewState),
      {
        toolbarHost,
        mountPortal: p.mountPortal,
        viewKey: 'panel.agents/agents',
        connection: c.connection,
        frames,
      }
    );
    return { r, c, p, toolbarHost, action, view };
  }

  describe('a param control (#323)', () => {
    it('mounts in the view toolbar, before the actions, with its own bounded choice feed', () => {
      const { c, p, toolbarHost, action } = mountControlled({ run: controlled('Run', 'runId') });
      expect(toolbarHost.firstElementChild?.className).toBe('sc-param-controls');
      expect(toolbarHost.lastElementChild).toBe(action);
      // Keyed by the view INSTANCE the host names, never the bare view id (#288).
      expect(p.mounts).toEqual(['panel.agents/agents:params']);
      expect(c.specs).toEqual([
        expect.objectContaining({
          tableRef: 'runs',
          sort: [{ column: 'started', dir: 'desc' }],
          first: 0,
          last: 49,
        }),
      ]);
      expect(controlsOf(p.last()).map((control) => control.label)).toEqual(['Run']);
    });

    it('a pick re-scopes the list and keeps the strip: the grid remounts, the dropdown does not', () => {
      const { r, p, toolbarHost, view } = mountControlled({ run: controlled('Run', 'runId') });
      const strip = toolbarHost.firstElementChild;
      controlsOf(p.last())[0]?.onPick('R1');
      expect(r.mounts.map((m) => m.scope)).toEqual([runClause('R1')]);
      controlsOf(p.last())[0]?.onPick('R2');
      expect(r.mounts.map((m) => m.scope)).toEqual([runClause('R1'), runClause('R2')]);
      expect(r.mounts.map((m) => m.disposed)).toEqual([true, false]);
      expect(toolbarHost.firstElementChild).toBe(strip);
      expect(p.mounts).toHaveLength(1);
      expect(controlsOf(p.last())[0]?.value).toBe('R2');
      view.dispose();
    });

    it('a link moves the dropdown: the strip renders the one slot the parameter reaction writes', () => {
      const { p, view } = mountControlled({ run: controlled('Run', 'runId') });
      expect(controlsOf(p.last())[0]?.value).toBeUndefined();
      view.params.set({ run: 'R9' });
      expect(controlsOf(p.last())[0]?.value).toBe('R9');
      // Outside the (empty) bounded list, so it is injected rather than left blank.
      expect(controlsOf(p.last())[0]?.choices).toEqual([
        { value: 'R9', label: 'R9', injected: true },
      ]);
    });

    it('with two controlled params, a pick is a DRAFT until the picks cover every param', () => {
      // Without the draft no single pick is a whole answer, so this view could never leave UNSET.
      const { r, p, view } = mountControlled({
        run: controlled('Run', 'runId'),
        env: controlled('Env', 'envCol'),
      });
      controlsOf(p.last())[0]?.onPick('R1');
      expect(r.mounts).toHaveLength(0); // still UNSET: half a scope is not a scope
      expect(container.querySelector('[data-testid="scoped-table-unset"]')).not.toBeNull();
      expect(controlsOf(p.last()).map((control) => control.value)).toEqual(['R1', undefined]);
      controlsOf(p.last())[1]?.onPick('E1');
      expect(r.mounts.map((m) => m.scope)).toEqual([
        {
          clauses: [
            { column: 'runId', op: 'eq', values: ['R1'] },
            { column: 'envCol', op: 'eq', values: ['E1'] },
          ],
          params: {},
        },
      ]);
      // A later link supersedes everything the strip showed.
      view.params.set({ run: 'R2', env: 'E2' });
      expect(controlsOf(p.last()).map((control) => control.value)).toEqual(['R2', 'E2']);
    });

    it('a draft fills the gap a partial restore leaves', () => {
      const { r, p } = mountControlled(
        { run: controlled('Run', 'runId'), env: controlled('Env', 'envCol') },
        { params: { run: 'R7' } }
      );
      expect(r.mounts).toHaveLength(0);
      expect(controlsOf(p.last())[0]?.value).toBe('R7');
      controlsOf(p.last())[1]?.onPick('E1');
      expect(r.mounts[0]?.scope.clauses).toEqual([
        { column: 'runId', op: 'eq', values: ['R7'] },
        { column: 'envCol', op: 'eq', values: ['E1'] },
      ]);
    });

    it('a pick beats a PARTIAL restore for its own param — the dropdown and the write keep it', () => {
      // Restored {run: R7} with `env` unset (a document that added a param after the state was
      // saved). The user's pick is newer than the restore: if the restored value won, the dropdown
      // would snap back to R7 and the next pick would write R7 in place of R8.
      const { r, p } = mountControlled(
        { run: controlled('Run', 'runId'), env: controlled('Env', 'envCol') },
        { params: { run: 'R7' } }
      );
      controlsOf(p.last())[0]?.onPick('R8');
      expect(controlsOf(p.last())[0]?.value).toBe('R8');
      controlsOf(p.last())[1]?.onPick('E1');
      expect(r.mounts[0]?.scope.clauses).toEqual([
        { column: 'runId', op: 'eq', values: ['R8'] },
        { column: 'envCol', op: 'eq', values: ['E1'] },
      ]);
    });

    it('a link while a draft is held supersedes the draft: once scoped, the view is the one state', () => {
      const { p, view } = mountControlled({
        run: controlled('Run', 'runId'),
        env: controlled('Env', 'envCol'),
      });
      controlsOf(p.last())[0]?.onPick('R1'); // a draft: env has no value yet
      view.params.set({ run: 'R2', env: 'E2' });
      expect(controlsOf(p.last()).map((control) => control.value)).toEqual(['R2', 'E2']);
    });

    it('dispose closes the choice feed and removes the strip', () => {
      const { c, toolbarHost, view } = mountControlled({ run: controlled('Run', 'runId') });
      view.dispose();
      expect(c.closed).toEqual([0]);
      expect(toolbarHost.querySelector('.sc-param-controls')).toBeNull();
    });

    it('a param with no control mounts no strip and opens no feed — link-driven only', () => {
      const { c, p, toolbarHost } = mountControlled({ run: { scopes: 'runId' } });
      expect(p.mounts).toHaveLength(0);
      expect(c.specs).toHaveLength(0);
      expect(toolbarHost.querySelector('.sc-param-controls')).toBeNull();
    });
  });
});
