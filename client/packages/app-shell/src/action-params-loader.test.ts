import type { ActionParamsResult } from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { createActionParamsLoader, type ActionParamsQuery } from './action-params-loader.js';

/** A connection whose replies a test releases by hand, so two can be in flight at once. */
function deferrable() {
  const settles: ((r: ActionParamsResult) => void)[] = [];
  const actionParams = vi.fn(
    () => new Promise<ActionParamsResult>((resolve) => settles.push(resolve))
  );
  return { connection: { actionParams }, actionParams, settles };
}

const query = (over: Partial<ActionParamsQuery> = {}): ActionParamsQuery => ({
  action: 'view:p/v#a',
  tableRef: 't',
  selectionKeys: ['k1'],
  metadataVersion: '3',
  metadataEtag: 'e',
  ...over,
});

const ok: ActionParamsResult = { kind: 'ok', defaults: {}, options: { venue: ['LSE'] } };

describe('createActionParamsLoader (ADR-0029 §7)', () => {
  it('passes the query through and resolves the answer', async () => {
    const { connection, actionParams, settles } = deferrable();
    const loader = createActionParamsLoader(connection);
    const pending = loader.request('surface', query({ timeoutMs: 5_000 }));
    expect(actionParams).toHaveBeenCalledWith(expect.objectContaining({ timeoutMs: 5_000 }));
    settles[0]?.(ok);
    await expect(pending).resolves.toEqual(ok);
  });

  it('a NEWER request supersedes an older one, whose reply is then dropped', async () => {
    // §7's rule. Without it a slow first reply paints over a second question's answer, which looks
    // exactly like a correct answer to the wrong selection.
    const { connection, settles } = deferrable();
    const loader = createActionParamsLoader(connection);
    const first = loader.request('surface', query({ selectionKeys: ['k1'] }));
    const second = loader.request('surface', query({ selectionKeys: ['k2'] }));
    settles[1]?.(ok);
    settles[0]?.({ kind: 'error', code: 'X', message: 'stale' });
    await expect(first).resolves.toBeUndefined(); // superseded — not an outcome to render
    await expect(second).resolves.toEqual(ok);
  });

  it('supersedes per SURFACE — two surfaces do not evict each other', async () => {
    const { connection, settles } = deferrable();
    const loader = createActionParamsLoader(connection);
    const a = loader.request('surface-a', query());
    const b = loader.request('surface-b', query());
    settles[0]?.(ok);
    settles[1]?.(ok);
    await expect(a).resolves.toEqual(ok);
    await expect(b).resolves.toEqual(ok);
  });

  it('cancel drops the in-flight reply without settling it as an outcome', async () => {
    // Closing the popup or the form. The surface stops caring, and a late reply must not re-open or
    // repaint anything — so it resolves `undefined`, which every caller ignores.
    const { connection, settles } = deferrable();
    const loader = createActionParamsLoader(connection);
    const pending = loader.request('surface', query());
    loader.cancel('surface');
    settles[0]?.(ok);
    await expect(pending).resolves.toBeUndefined();
    expect(loader.inFlight('surface')).toBeUndefined();
  });

  it('a RE-ORDERED selection is the same question', () => {
    // A user dragging a selection would otherwise re-ask a question already in flight on every
    // intermediate state — the same canonicalisation the bound-toggle observer needs, for the same
    // reason.
    const { connection } = deferrable();
    const loader = createActionParamsLoader(connection);
    void loader.request('surface', query({ selectionKeys: ['k1', 'k2'] }));
    const first = loader.inFlight('surface');
    void loader.request('surface', query({ selectionKeys: ['k2', 'k1'] }));
    expect(loader.inFlight('surface')).toBe(first);
  });

  it('two IDENTICAL questions in flight settle by token, not by signature', async () => {
    // They share a signature, so matching on it would let the FIRST reply satisfy the second —
    // usually harmlessly, and wrongly the once it matters.
    const { connection, settles } = deferrable();
    const loader = createActionParamsLoader(connection);
    const first = loader.request('surface', query());
    const second = loader.request('surface', query());
    settles[0]?.({ kind: 'error', code: 'FIRST', message: 'first' });
    await expect(first).resolves.toBeUndefined();
    settles[1]?.(ok);
    await expect(second).resolves.toEqual(ok);
  });

  it('clears its in-flight record once an answer lands', async () => {
    // Left behind, the map grows one entry per surface ever asked — and `cancel` on a settled
    // surface would report an in-flight request that is not.
    const { connection, settles } = deferrable();
    const loader = createActionParamsLoader(connection);
    const pending = loader.request('surface', query());
    expect(loader.inFlight('surface')).toBeDefined();
    settles[0]?.(ok);
    await pending;
    expect(loader.inFlight('surface')).toBeUndefined();
  });
});
