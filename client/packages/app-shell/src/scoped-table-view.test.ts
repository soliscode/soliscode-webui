import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { ViewModel } from './interpreter.js';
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
});
