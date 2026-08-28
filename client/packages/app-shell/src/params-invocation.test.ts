import { ACTION_PARAMS_STALE_METADATA } from './action-params-loader.js';
import { describe, expect, it, vi } from 'vitest';

import type { CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/data';

import type { ActionParamsLoader } from './action-params-loader.js';
import { resolveParamsDefaults, subjectOf, type ParamsInvocation } from './params-invocation.js';

const COMMAND: CommandDefinition = {
  id: 'cmd.order',
  title: 'Submit Order',
  params: [],
  timeoutMs: 5_000,
};

const TRACKER = {} as CommandTracker;

function invocation(over: Partial<ParamsInvocation> = {}): ParamsInvocation {
  return {
    command: COMMAND,
    initialValues: { symbol: 'SYM1' },
    tracker: TRACKER,
    subject: { keys: ['SYM1'], count: 1 },
    tableRef: 'prices',
    actionId: 'row:panel.prices/view0#row-order',
    token: 1,
    ...over,
  };
}

type Loader = Pick<ActionParamsLoader, 'request'>;

/** A loader stub whose one reply the test chooses. */
function loaderOf(reply: Awaited<ReturnType<Loader['request']>>): Loader & {
  request: ReturnType<typeof vi.fn>;
} {
  return { request: vi.fn().mockResolvedValue(reply) };
}

describe('subjectOf', () => {
  it('captures selection KEYS and the count, never the rows', () => {
    // A key is an identity; a row is a snapshot of values that were true when it was read. §9's whole
    // point is that the form outlives the selection, so it must hold the thing that stays meaningful.
    const subject = subjectOf({
      selection: { count: 2, keys: ['A', 'B'], rows: [{ symbol: 'A' }, { symbol: 'B' }] },
    });

    expect(subject).toEqual({ keys: ['A', 'B'], count: 2 });
    expect(subject).not.toHaveProperty('rows');
  });

  it('is empty for a context with no selection — a global or menu action acts on none', () => {
    expect(subjectOf({})).toEqual({ keys: [], count: 0 });
  });

  it('falls back to the ROW an inline action was invoked on', () => {
    // An inline row action invokes with a row-only context and no selection. Reading only
    // `selection.*` left those forms claiming no subject AND asking §7 about no keys — so the
    // servicer could not name the very row the user clicked, which is the whole point of the prefill.
    expect(subjectOf({ row: { key: 'SIM00007', symbol: 'SIM00007' } })).toEqual({
      keys: ['SIM00007'],
      count: 1,
    });
  });

  it('prefers the SELECTION over the row when both are present', () => {
    // A row action fired over a multi-row selection acts on the selection; the row is only the one
    // the pointer happened to be on.
    expect(
      subjectOf({
        selection: { count: 2, keys: ['A', 'B'], rows: [] },
        row: { key: 'A' },
      })
    ).toEqual({ keys: ['A', 'B'], count: 2 });
  });

  it('keeps the COUNT even when the keys are shorter', () => {
    // `selection.count` can exceed the readable keys. Reporting the count is what stops a form
    // claiming it acts on fewer rows than it does.
    expect(subjectOf({ selection: { count: 9, keys: ['A'], rows: [] } })).toEqual({
      keys: ['A'],
      count: 9,
    });
  });
});

describe('resolveParamsDefaults', () => {
  it('does not ask the server for a command that never opted in', () => {
    const loader = loaderOf({ kind: 'ok', defaults: {}, options: {} });

    return resolveParamsDefaults(loader, 'k', invocation(), '3').then((outcome) => {
      expect(outcome).toEqual({ kind: 'open', values: { symbol: 'SYM1' } });
      // Not "asked and ignored the answer" — never asked. A round trip per form open is a real cost.
      expect(loader.request).not.toHaveBeenCalled();
    });
  });

  it('merges server defaults UNDER the resolved binds', async () => {
    // A `bind` is the DOCUMENT'S instruction about this invocation; a server default is what the
    // command would like when nobody said. The document wins, and the user has not typed yet.
    const loader = loaderOf({
      kind: 'ok',
      defaults: { symbol: { t: 'string', v: 'FROM-SERVER' }, qty: { t: 'int64', v: 100n } },
      options: {},
    });

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true } }),
      '3'
    );

    expect(outcome).toEqual({ kind: 'open', values: { symbol: 'SYM1', qty: 100 } });
  });

  it('asks about the SCOPE-QUALIFIED action, its table and its captured keys', async () => {
    const loader = loaderOf({ kind: 'ok', defaults: {}, options: {} });

    await resolveParamsDefaults(
      loader,
      'surface',
      invocation({ command: { ...COMMAND, defaultsFromServer: true } }),
      '7'
    );

    expect(loader.request).toHaveBeenCalledWith('surface', {
      action: 'row:panel.prices/view0#row-order',
      // The declaring view's table. The server proves a selection's table against it, and selection
      // keys with NO table are refused — so omitting this would fail every row-action request.
      tableRef: 'prices',
      selectionKeys: ['SYM1'],
      metadataVersion: '7',
      metadataEtag: '',
      timeoutMs: 5_000,
    });
  });

  it('opens on the static defaults when the deployment services no action parameters', async () => {
    // `unsupported` is a DEPLOYMENT FACT, not a failure (§7). Refusing here would brick every action
    // declaring the flag against an older server — the one thing §7 says must not happen.
    const loader = loaderOf({ kind: 'unsupported' });

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true } }),
      '3'
    );

    expect(outcome).toEqual({ kind: 'open', values: { symbol: 'SYM1' } });
  });

  it('treats STALE_METADATA as INERT, not a failure', async () => {
    // §7 is explicit: metadata moving under a request in flight is a race, not an error the user can
    // act on. The form opens on what the document declares — refusing would turn a republish landing
    // mid-click into a dead button.
    const loader = loaderOf({
      kind: 'error',
      code: ACTION_PARAMS_STALE_METADATA,
      message: 'the client resolved against metadata version 2',
    });

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true } }),
      '3'
    );

    expect(outcome).toEqual({ kind: 'open', values: { symbol: 'SYM1' } });
  });

  it('REFUSES on a serviced error — fail closed, no form', async () => {
    // The opposite of `unsupported`: the request was serviced and refused. A form opened on values
    // nobody vouched for is what §7's fail-closed rule exists to prevent.
    const loader = loaderOf({
      kind: 'error',
      code: 'ACTION_PARAMS_INVALID',
      message: 'bad default',
    });

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true } }),
      '3'
    );

    expect(outcome).toEqual({ kind: 'refuse', reason: 'Submit Order: bad default' });
  });

  it('IGNORES a superseded request — the newer invocation owns the dialog', async () => {
    const loader = loaderOf(undefined);

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true } }),
      '3'
    );

    // Distinct from `refuse`: nothing failed, so nothing should be reported to the user — the second
    // click is about to open its own form.
    expect(outcome).toEqual({ kind: 'ignore' });
  });

  it('refuses rather than silently falling back when there is no id to ask about', async () => {
    // The command asked for server defaults. Opening on the static ones would answer a different
    // question than the document asked, and would look identical to having asked.
    const loader = loaderOf({ kind: 'ok', defaults: {}, options: {} });

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true }, actionId: undefined }),
      '3'
    );

    expect(outcome.kind).toBe('refuse');
    expect(loader.request).not.toHaveBeenCalled();
  });

  it('drops a default whose carrier has nothing a control could show', async () => {
    const loader = loaderOf({
      kind: 'ok',
      defaults: { blob: { t: 'bytes', v: new Uint8Array([1]) }, qty: { t: 'int64', v: 5n } },
      options: {},
    });

    const outcome = await resolveParamsDefaults(
      loader,
      'k',
      invocation({ command: { ...COMMAND, defaultsFromServer: true }, initialValues: {} }),
      '3'
    );

    expect(outcome).toEqual({ kind: 'open', values: { qty: 5 } });
  });
});
