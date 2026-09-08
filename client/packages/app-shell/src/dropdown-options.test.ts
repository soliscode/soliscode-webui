/**
 * §7's option contract (#152), clause by clause. The resolver is pure on purpose: every one of these
 * is a rule the ADR states in a sentence, and a sentence with no test is how `optionsFromServer` came
 * to be validated on both sides, gated in `WELCOME`, decoded by the worker — and read by nothing.
 */
import { describe, expect, it, vi } from 'vitest';

import type { ActionParamsResult } from '@soliscode/connection';
import type { ChoiceOption } from '@soliscode/components';
import { ACTION_PARAMS_STALE_METADATA, createActionParamsLoader } from './action-params-loader.js';
import type { DropdownSurface } from './dropdown-options.js';
import {
  currentOptions,
  dropdownDepsFor,
  panelOfSurface,
  dropdownSurfaceKey,
  MAX_RENDERED_OPTIONS,
  optionsFrom,
  paramOf,
  requestOptions,
} from './dropdown-options.js';
import type { ActionModel } from './interpreter.js';
import { plainOptions } from '@soliscode/components';

const action = (over: Partial<ActionModel> = {}): ActionModel =>
  ({
    id: 'side',
    label: 'Side',
    control: 'dropdown',
    choiceValues: ['BUY', 'SELL'],
    optionsFromServer: true,
    scopedId: 'view:panel.x/grid#side',
    target: { kind: 'command', command: 'cmd.order', param: 'side' },
    ...over,
  }) as ActionModel;

const QUERY = {
  tableRef: 'prices',
  selectionKeys: ['SIM1'],
  metadataVersion: '1',
  metadataEtag: 'e',
};

describe('optionsFrom — what a reply means', () => {
  it('falls back to the DECLARED values when the server does not advertise the capability', () => {
    // §7: "a deployment fact, not a failure". Collapsing this into an error would let a deployment
    // without the feature brick every action that declares it.
    expect(optionsFrom(action(), 'side', { kind: 'unsupported' }).values).toEqual(
      plainOptions(['BUY', 'SELL'])
    );
  });

  it('falls back to the declared values on STALE_METADATA, which §7 calls INERT', () => {
    // Metadata moved under a request in flight. That is a race, not something a user can act on.
    const stale: ActionParamsResult = {
      kind: 'error',
      code: ACTION_PARAMS_STALE_METADATA,
      message: 'moved',
    };
    const state = optionsFrom(action(), 'side', stale);
    expect(state.values).toEqual(plainOptions(['BUY', 'SELL']));
    expect(state.disabledReason).toBeUndefined();
  });

  it('DISABLES with the message on any other error', () => {
    const state = optionsFrom(action(), 'side', {
      kind: 'error',
      code: 'TIMEOUT',
      message: 'took too long',
    });
    expect(state.values).toEqual([]);
    expect(state.disabledReason).toBe('took too long');
  });

  it('uses the error CODE when the message is empty, so support has something to act on', () => {
    expect(
      optionsFrom(action(), 'side', { kind: 'error', code: 'DENIED', message: '' }).disabledReason
    ).toBe('DENIED');
  });

  it('renders the server values for THIS param', () => {
    expect(
      optionsFrom(action(), 'side', {
        kind: 'ok',
        defaults: {},
        options: { side: ['BUY'], other: ['X'] },
      }).values
    ).toEqual(plainOptions(['BUY']));
  });

  it('FAILS CLOSED when the reply is ok but says nothing about this param', () => {
    // Different from `unsupported`: the server answered a question about this action and omitted the
    // one value set the control exists to show. Falling back to declared would hide that.
    const state = optionsFrom(action(), 'side', { kind: 'ok', defaults: {}, options: {} });
    expect(state.values).toEqual([]);
    expect(state.disabledReason).toContain('side');
  });

  it('treats an EMPTY list as a valid answer that disables rather than errors', () => {
    const state = optionsFrom(action(), 'side', {
      kind: 'ok',
      defaults: {},
      options: { side: [] },
    });
    expect(state.values).toEqual([]);
    expect(state.disabledReason).toBe('No choices here');
  });

  it('caps what it renders and SAYS it truncated', () => {
    const many = Array.from({ length: MAX_RENDERED_OPTIONS + 1 }, (_, i) => `v${String(i)}`);
    const state = optionsFrom(action(), 'side', {
      kind: 'ok',
      defaults: {},
      options: { side: many },
    });
    expect(state.values).toHaveLength(MAX_RENDERED_OPTIONS);
    // Silently rendering a prefix is a guard that cannot fail: the user cannot tell it from a short
    // list, so the surface has to be able to say so.
    expect(state.truncated).toBe(true);
  });

  it('ignores `defaults`, which belong to the form', () => {
    expect(
      optionsFrom(action(), 'side', {
        kind: 'ok',
        defaults: { side: { kind: 'string', v: 'BUY' } as never },
        options: { side: ['SELL'] },
      }).values
    ).toEqual(plainOptions(['SELL']));
  });
});

describe('currentOptions / requestOptions — the §7 latches', () => {
  const loaderWith = (result: ActionParamsResult) =>
    createActionParamsLoader({ actionParams: vi.fn().mockResolvedValue(result) });
  const deps = (loader: ReturnType<typeof loaderWith>) => ({
    loader,
    surface: {
      container: 'view-toolbar',
      instance: 'panel.x/grid',
      selectionKeys: () => QUERY.selectionKeys,
    },
    query: QUERY,
  });

  it('shows the declared values, and asks nothing, when the action does not opt in', () => {
    const loader = loaderWith({ kind: 'ok', defaults: {}, options: { side: ['X'] } });
    const a = action({ optionsFromServer: false });
    expect(currentOptions(a, deps(loader)).values).toEqual(plainOptions(['BUY', 'SELL']));
    expect(requestOptions(a, deps(loader))).toBeUndefined();
  });

  it('is BUSY with an empty list while in flight — never the declared values as a placeholder', () => {
    const loader = loaderWith({ kind: 'ok', defaults: {}, options: { side: ['X'] } });
    void requestOptions(action(), deps(loader));
    const state = currentOptions(action(), deps(loader));
    expect(state.busy).toBe(true);
    expect(state.values).toEqual([]); // a list that changes under the cursor is worse than a bare one
  });

  it('retains the answer for THIS question, and re-asks when the question changes', async () => {
    const loader = loaderWith({ kind: 'ok', defaults: {}, options: { side: [] } });
    await requestOptions(action(), deps(loader));
    // Disabled, and it STAYS disabled without re-asking — the latch §7 describes.
    expect(currentOptions(action(), deps(loader)).disabledReason).toBe('No choices here');
    expect(requestOptions(action(), deps(loader))).toBeUndefined();

    // A different selection is a different question, so the latch does not apply to it. This is the
    // clause that matters: a disabled control cannot be opened, so it can never clear a latch that is
    // keyed by anything other than the question itself.
    const moved = {
      loader,
      surface: {
        container: 'view-toolbar',
        instance: 'panel.x/grid',
        selectionKeys: () => QUERY.selectionKeys,
      },
      query: { ...QUERY, selectionKeys: ['SIM2'] },
    };
    expect(currentOptions(action(), moved).disabledReason).toBeUndefined();
    expect(requestOptions(action(), moved)).not.toBeUndefined();
  });
});

describe('dropdownSurfaceKey', () => {
  it('separates two live copies of one action, so neither cancels the other', () => {
    // Since slice 3 the same action is inline in a strip AND an item in that surface's menu.
    const strip = dropdownSurfaceKey(
      { container: 'view-toolbar', instance: 'p/v', selectionKeys: () => [] },
      'view:p/v#side'
    );
    const menu = dropdownSurfaceKey(
      { container: 'row', instance: 'p/v', selectionKeys: () => [] },
      'view:p/v#side'
    );
    expect(strip).not.toBe(menu);
  });

  it('separates the same action in two panels', () => {
    expect(
      dropdownSurfaceKey(
        { container: 'view-toolbar', instance: 'a/v', selectionKeys: () => [] },
        'x'
      )
    ).not.toBe(
      dropdownSurfaceKey(
        { container: 'view-toolbar', instance: 'b/v', selectionKeys: () => [] },
        'x'
      )
    );
  });
});

describe('paramOf', () => {
  it('is the command target’s param — the one key of `options` a dropdown may read', () => {
    expect(paramOf(action())).toBe('side');
    expect(paramOf(action({ target: { kind: 'builtin', action: 'settings' } as never }))).toBe('');
  });
});

describe('the request carries the command deadline §7 asks for', () => {
  it('passes the target command’s timeoutMs, which the form path already did', () => {
    // "The deadline is the target command's `timeoutMs`, capped" — a bound the dropdown omitted, so
    // every dropdown used the connection default instead. A bound with a comment and no effect is
    // the shape this ADR has removed twice already.
    const actionParams = vi.fn().mockResolvedValue({ kind: 'unsupported' });
    const loader = createActionParamsLoader({ actionParams });
    const deps = dropdownDepsFor(
      {
        loader: () => loader,
        metadataVersion: () => '1',
        metadataEtag: () => '',
        timeoutMsFor: (id) => (id === 'cmd.order' ? 4321 : undefined),
      },
      action(),
      { container: 'view-toolbar', instance: 'p/v', selectionKeys: () => [] }
    );
    void requestOptions(action(), deps as NonNullable<typeof deps>);
    expect(actionParams.mock.calls[0]?.[0]).toMatchObject({ timeoutMs: 4321 });
  });

  it('omits it when the app declares none, rather than inventing a deadline', () => {
    const actionParams = vi.fn().mockResolvedValue({ kind: 'unsupported' });
    const loader = createActionParamsLoader({ actionParams });
    const deps = dropdownDepsFor(
      {
        loader: () => loader,
        metadataVersion: () => '1',
        metadataEtag: () => '',
      },
      action(),
      { container: 'view-toolbar', instance: 'p/v', selectionKeys: () => [] }
    );
    void requestOptions(action(), deps as NonNullable<typeof deps>);
    expect(actionParams.mock.calls[0]?.[0]).not.toHaveProperty('timeoutMs');
  });
});

describe('the disabled reason is SHOWN, not just used to disable', () => {
  it('becomes the control’s description, which is its tooltip', async () => {
    // §7 disables "with the error in its tooltip". Gating `enabled` alone leaves a dead control and
    // no reason — the half of that sentence that a user actually needs.
    const { presentAction } = await import('./action-presentation.js');
    const model = presentAction(action(), {
      enabled: false,
      onInvoke: () => undefined,
      options: { values: plainOptions([]), busy: false, disabledReason: 'took too long' },
    });
    expect(model.description).toBe('took too long');
  });

  it('WINS over the action’s own description — the reason is the thing to explain', async () => {
    const { presentAction } = await import('./action-presentation.js');
    const model = presentAction(action({ description: 'Pick a side' }), {
      enabled: false,
      onInvoke: () => undefined,
      options: { values: plainOptions([]), busy: false, disabledReason: 'took too long' },
    });
    expect(model.description).toBe('took too long');
  });

  it('leaves the action’s own description alone when there is no reason', async () => {
    const { presentAction } = await import('./action-presentation.js');
    const model = presentAction(action({ description: 'Pick a side' }), {
      enabled: true,
      onInvoke: () => undefined,
      options: { values: plainOptions(['BUY']), busy: false },
    });
    expect(model.description).toBe('Pick a side');
  });
});

describe('the retained-answer map is bounded', () => {
  it('evicts oldest-first, because a row-inline surface key carries a row id', async () => {
    // Scrolling a large grid would otherwise retain one entry per row per action, forever — a latch
    // that is also a leak. An evicted entry simply re-asks, which is what a changed question does too.
    const loader = createActionParamsLoader({
      actionParams: vi
        .fn()
        .mockResolvedValue({ kind: 'ok', defaults: {}, options: { side: ['X'] } }),
    });
    const q = { ...QUERY, action: 'view:p/v#side' };
    for (let i = 0; i < 300; i += 1) {
      await loader.request(`dropdown:row-inline:row${String(i)}:view:p/v#side`, q);
    }
    expect(loader.retained('dropdown:row-inline:row0:view:p/v#side', q)).toBeUndefined();
    expect(loader.retained('dropdown:row-inline:row299:view:p/v#side', q)).not.toBeUndefined();
  });
});

describe('a menu with no surface resolves NOTHING, rather than sharing one (#143, #152)', () => {
  const runtime = () => {
    const loader = createActionParamsLoader({
      actionParams: vi.fn().mockResolvedValue({ kind: 'unsupported' }),
    });
    return { loader: () => loader, metadataVersion: () => '1', metadataEtag: () => 'e' };
  };

  it('resolves undefined outside a surface provider, EVEN with a runtime present', async () => {
    // It used to substitute `{container:'none', instance:'none'}`. That reads as harmless and is the
    // shape #143 says to delete: two provider-less menus would share ONE surface key and cancel each
    // other's requests, which presents as a dropdown that intermittently fails to populate.
    // Unreachable today — every `MenuNodes` site sits inside a provider — and that is precisely why
    // it needs pinning: a refactor changes the reachability, not the rule.
    //
    // The runtime is present on purpose: without it the resolver returns undefined anyway, and the
    // test would pass against the sentinel it exists to forbid.
    const { renderHook } = await import('@testing-library/react');
    const { DropdownOptionsProvider, useMenuOptionsOf } = await import('./dropdown-options.js');
    const { result } = renderHook(() => useMenuOptionsOf(() => undefined), {
      wrapper: ({ children }) => DropdownOptionsProvider({ runtime: runtime(), children }),
    });
    expect(result.current(action())).toBeUndefined();
  });

  it('resolves for real inside one, so the guard above is not merely always-undefined', async () => {
    // The accept direction. Asserting only the refusal would pass against a hook that never resolves
    // anything at all.
    const { renderHook } = await import('@testing-library/react');
    const { DropdownOptionsProvider, DropdownSurfaceProvider, useMenuOptionsOf } =
      await import('./dropdown-options.js');
    const { result } = renderHook(() => useMenuOptionsOf(() => undefined), {
      wrapper: ({ children }) =>
        DropdownOptionsProvider({
          runtime: runtime(),
          children: DropdownSurfaceProvider({
            surface: { container: 'view-toolbar', instance: 'p/v', selectionKeys: () => ['r1'] },
            children,
          }),
        }),
    });
    expect(result.current(action())).not.toBeUndefined();
  });
});

describe('an EMPTY framework list disables the control and says why (#173)', () => {
  const runtimeWith = (values: ChoiceOption[]) => {
    const loader = createActionParamsLoader({
      actionParams: vi.fn().mockResolvedValue({ kind: 'unsupported' }),
    });
    return {
      loader: () => loader,
      metadataVersion: () => '1',
      metadataEtag: () => 'e',
      localOptionsFor: () => values,
    };
  };

  const resolve = async (
    values: ChoiceOption[],
    id: string
  ): Promise<{ values: readonly ChoiceOption[]; disabledReason?: string } | undefined> => {
    const { renderHook } = await import('@testing-library/react');
    const { DropdownOptionsProvider, DropdownSurfaceProvider, useMenuOptionsOf } =
      await import('./dropdown-options.js');
    const { result } = renderHook(() => useMenuOptionsOf(() => undefined), {
      wrapper: ({ children }) =>
        DropdownOptionsProvider({
          runtime: runtimeWith(values),
          children: DropdownSurfaceProvider({
            surface: {
              container: 'panel-header',
              instance: 'panel.prices',
              selectionKeys: () => [],
            },
            children,
          }),
        }),
    });
    return result.current(action({ id, optionsFromServer: false }));
  };

  it('disables an empty list, with a reason true of BOTH ways it can empty', async () => {
    // A submenu with no rows opens as a blank `role="menu"` box with focus stranded in it — the
    // shape `MenuNodes` documents for §7's error path — and an AntD `Select` shows "No data".
    // Both read as broken rather than as "there is nothing to pick".
    //
    // The wording matters and was wrong first time round. "No other panels to choose from" is false
    // in the most ordinary workspace there is: two panels, one linked to the other, reopen the list
    // on the sink. There IS another panel; it is already a source.
    const state = await resolve([], 'chrome.link-panel-from-list');
    expect(state?.disabledReason).toBe('No panels available to follow');
  });

  it('leaves a NON-empty list enabled — the accept direction', async () => {
    // Without this, a resolver that disabled unconditionally would satisfy the test above.
    const state = await resolve(
      [{ value: 'i-1', label: 'Watchlist' }],
      'chrome.link-panel-from-list'
    );
    expect(state?.disabledReason).toBeUndefined();
    expect(state?.values).toHaveLength(1);
  });

  it('gives a NEUTRAL reason to any other framework list, not one about panels', async () => {
    // The resolver is generic; only this list is about panels. A second framework list must not
    // inherit its sentence.
    const state = await resolve([], 'chrome.some-future-list');
    expect(state?.disabledReason).toBe('Nothing to choose from');
  });
});

describe('panelOfSurface — which panel a framework list answers for (#173)', () => {
  const surface = (container: string): DropdownSurface => ({
    container,
    instance: 'panel.prices',
    selectionKeys: () => [],
  });

  it('answers for a panel header', () => {
    expect(panelOfSurface(surface('panel-header'))).toBe('panel.prices');
  });

  it('answers for a NESTED panel-header surface — the overflow menu', () => {
    // The defect this function exists for, and it was live. `DropdownSurfaceNested` suffixes the
    // container, so the overflow menu's copy of a header dropdown is `panel-header:menu`. The call
    // site tested `=== 'panel-header'`, answered `undefined` for it, and rendered a BLANK submenu —
    // invisible to every test, because they all drive the pinned strip copy beside it rather than
    // the body-portalled popup.
    expect(panelOfSurface(surface('panel-header:menu'))).toBe('panel.prices');
    // `:menu` is the only suffix anything produces today; a second one is asserted so the rule is
    // "the root before the colon" rather than "this one string", which is what a future nested
    // surface would rely on.
    expect(panelOfSurface(surface('panel-header:future'))).toBe('panel.prices');
  });

  it('refuses a surface with no panel to answer for, rather than guessing', () => {
    expect(panelOfSurface(undefined)).toBeUndefined();
    expect(panelOfSurface(surface('topbar'))).toBeUndefined();
    expect(panelOfSurface(surface('view-toolbar'))).toBeUndefined();
  });

  it('splits on the separator rather than prefix-matching', () => {
    // A future `panel-header-extra` would be a DIFFERENT surface; `startsWith` would claim it.
    expect(panelOfSurface(surface('panel-header-extra'))).toBeUndefined();
  });
});
