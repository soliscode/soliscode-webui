import { compile } from '@soliscode/expr';
import { act, render } from '@testing-library/react';
import type { ReactElement } from 'react';
import { describe, expect, it, vi } from 'vitest';

import type { ActionModel } from './interpreter.js';
import { subjectKeys, useBoundToggle } from './use-bound-toggle.js';

const keys = (source: string, ctx: Record<string, unknown>): string[] =>
  subjectKeys(compile(source), ctx);

describe('subjectKeys (ADR-0029 §2, slice 1b-2)', () => {
  it('a scalar names one subject', () => {
    expect(keys('row.key', { row: { key: 'o1' } })).toEqual(['o1']);
  });

  it('a list names many — `selection.keys` is the reach the bound form exists for', () => {
    expect(keys('selection.keys', { selection: { keys: ['o1', 'o2'] } })).toEqual(['o1', 'o2']);
  });

  it('coerces the scalar types a row key can actually be', () => {
    // Keys arrive as strings on the wire; a numeric or boolean column resolves to the same identity.
    expect(keys('row.id', { row: { id: 42 } })).toEqual(['42']);
    expect(keys('row.id', { row: { id: true } })).toEqual(['true']);
  });

  it('an unresolvable key names NO subjects — the toggle then reads unknown', () => {
    // Fail closed: a toggle over a subject set it could not compute must not answer as though it had.
    expect(keys('row.missing', { row: {} })).toEqual([]);
    expect(keys("'x' in 7", {})).toEqual([]); // throws at runtime
  });

  it('a list with ANY unusable element resolves to nothing', () => {
    // Dropping the bad ones would silently narrow the question: the toggle would answer about a
    // SUBSET and look determinate doing it — a determinate answer to a question nobody asked. The
    // mutation that dropped them instead survived a suite testing only clean lists.
    expect(keys('selection.keys', { selection: { keys: ['o1', null] } })).toEqual([]);
    expect(keys('selection.keys', { selection: { keys: ['o1', { nested: 1 }] } })).toEqual([]);
    expect(keys('selection.keys', { selection: { keys: [] } })).toEqual([]);
  });

  it('refuses a number outside the SAFE-INTEGER range rather than rounding it', () => {
    // An int64 key decodes to a `number`, so 2^53+1 has already become 2^53 by the time it arrives.
    // Sending that as a filter value asks about a DIFFERENT row, and the toggle would confidently
    // show — and set — the wrong one. Unknown is the only honest answer.
    // Written as an expression, because the literal 2^53+1 does not survive being written down —
    // which is the defect, stated in source form.
    expect(keys('row.id', { row: { id: Number.MAX_SAFE_INTEGER + 2 } })).toEqual([]);
    expect(keys('row.id', { row: { id: Number.MAX_SAFE_INTEGER } })).toEqual(['9007199254740991']);
    // A non-integer is not an int64 key at all; it round-trips as itself.
    expect(keys('row.id', { row: { id: 1.5 } })).toEqual(['1.5']);
  });

  it('an OBJECT is not a key', () => {
    // It would stringify to `[object Object]` and filter for a row that does not exist — and a
    // subscription that quietly matches nothing looks exactly like a row whose value is false.
    expect(keys('row.nested', { row: { nested: { a: 1 } } })).toEqual([]);
  });
});

describe('useBoundToggle (the hook, not just its key resolver)', () => {
  function fakeConnection() {
    const specs: unknown[] = [];
    const unsubscribe = vi.fn();
    const subscribe = vi.fn((spec: unknown) => {
      specs.push(spec);
      const ch: Record<string, unknown> = {
        onSubscribed: () => ch,
        onDelta: () => ch,
        onReject: () => ch,
        onStatus: () => ch,
        onResnapshot: () => ch,
        setViewport: () => undefined,
        updateSort: () => undefined,
        updateExpanded: () => undefined,
        updateFilter: () => undefined,
        unsubscribe,
      };
      return ch;
    });
    return { runtime: { subscribe } as never, subscribe, unsubscribe, specs };
  }

  const boundToggle = (): ActionModel => ({
    id: 'active',
    label: 'Active',
    control: 'toggle',
    icons: { on: 'check', off: 'close' },
    state: {
      kind: 'table',
      table: 'orders',
      key: compile('selection.keys'),
      column: 'active',
      keyColumn: 'id',
    },
    target: { kind: 'command', mode: 'form', command: 'c' },
  });

  const plainButton = (): ActionModel => ({
    id: 'b',
    label: 'B',
    target: { kind: 'builtin', action: 'settings' },
  });

  function Harness({
    action,
    ctx,
    connection,
    onBinding,
  }: {
    action: ActionModel;
    ctx: Record<string, unknown>;
    connection: never;
    onBinding: (b: ReturnType<typeof useBoundToggle>) => void;
  }): ReactElement {
    onBinding(useBoundToggle(action, ctx, connection));
    return <span />;
  }

  it('returns undefined for an action that is not a bound toggle, and subscribes to nothing', () => {
    const fake = fakeConnection();
    const seen: unknown[] = [];
    render(
      <Harness
        action={plainButton()}
        ctx={{ selection: { keys: ['o1'] } }}
        connection={fake.runtime}
        onBinding={(b) => seen.push(b)}
      />
    );
    expect(seen[0]).toBeUndefined();
    expect(fake.subscribe).not.toHaveBeenCalled();
  });

  it('subscribes once the effects have run, with the resolved subjects', () => {
    // Ordering matters: the observer is created by one effect and pointed at its subjects by
    // another. If they ran in the wrong order the subscription would open on an empty set and the
    // toggle would sit unknown until something unrelated changed.
    const fake = fakeConnection();
    render(
      <Harness
        action={boundToggle()}
        ctx={{ selection: { keys: ['o1', 'o2'] } }}
        connection={fake.runtime}
        onBinding={() => undefined}
      />
    );
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    expect(JSON.stringify(fake.specs[0])).toContain('o1');
    expect(JSON.stringify(fake.specs[0])).toContain('o2');
  });

  it('reports the subject keys it resolved, so a caller can key pending by them', () => {
    const fake = fakeConnection();
    const seen: ReturnType<typeof useBoundToggle>[] = [];
    render(
      <Harness
        action={boundToggle()}
        ctx={{ selection: { keys: ['o1'] } }}
        connection={fake.runtime}
        onBinding={(b) => seen.push(b)}
      />
    );
    expect(seen.at(-1)?.keys).toEqual(['o1']);
    expect(seen.at(-1)?.state).toBeUndefined(); // nothing observed yet
  });

  it('does NOT re-resolve when only `selection.rows` changes', () => {
    // A key may never read `selection.rows` (both sides reject it at publish), and that snapshot is
    // the largest thing in a context — signing the whole context churned the memo on every data
    // rebind for a value no key can depend on.
    const fake = fakeConnection();
    const seen: ReturnType<typeof useBoundToggle>[] = [];
    // ONE action object across both renders, as production has: `ActionModel`s come from the
    // interpreted model and are stable. A fresh object per render is a changed dependency and the
    // memo rightly recomputes — which is what my first version of this test accidentally asserted.
    const action = boundToggle();
    const view = render(
      <Harness
        action={action}
        ctx={{ selection: { keys: ['o1'], rows: [{ key: 'o1', qty: 1 }] } }}
        connection={fake.runtime}
        onBinding={(b) => seen.push(b)}
      />
    );
    const first = seen.at(-1)?.keys;
    view.rerender(
      <Harness
        action={action}
        ctx={{ selection: { keys: ['o1'], rows: [{ key: 'o1', qty: 999 }] } }}
        connection={fake.runtime}
        onBinding={(b) => seen.push(b)}
      />
    );
    expect(seen.at(-1)?.keys).toBe(first); // the SAME array — the memo held
  });

  it('releases the subscription on unmount', () => {
    const fake = fakeConnection();
    const view = render(
      <Harness
        action={boundToggle()}
        ctx={{ selection: { keys: ['o1'] } }}
        connection={fake.runtime}
        onBinding={() => undefined}
      />
    );
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    act(() => {
      view.unmount();
    });
    expect(fake.unsubscribe).toHaveBeenCalled();
  });

  it('subscribes to nothing when the surface has no connection', () => {
    const seen: ReturnType<typeof useBoundToggle>[] = [];
    render(
      <Harness
        action={boundToggle()}
        ctx={{ selection: { keys: ['o1'] } }}
        connection={undefined as never}
        onBinding={(b) => seen.push(b)}
      />
    );
    expect(seen.at(-1)?.state).toBeUndefined();
    expect(seen.at(-1)?.keys).toEqual([]);
  });
});
