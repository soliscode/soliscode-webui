import { describe, expect, it } from 'vitest';

import type { CommandDefinition } from './command-form.js';
import { buildEditParams, preflightEditBinding } from './edit-binding.js';
import type { EditBinding } from './table-config.js';

const command: CommandDefinition = {
  id: 'cmd.amend',
  timeoutMs: 5000,
  params: [
    { id: 'orderId', type: 'string', required: true },
    { id: 'newQty', type: 'int64', required: true, minimum: 1 },
    { id: 'note', type: 'string' }, // optional
  ],
};

function binding(over: Partial<EditBinding> = {}): EditBinding {
  return {
    column: 'qty',
    command: 'cmd.amend',
    valueParam: 'newQty',
    params: { orderId: 'id' },
    ...over,
  };
}

describe('preflightEditBinding', () => {
  it('accepts a binding that covers every required param', () => {
    expect(preflightEditBinding(binding(), command)).toEqual({ editable: true });
  });

  it('rejects an unknown command', () => {
    expect(preflightEditBinding(binding(), undefined).editable).toBe(false);
  });

  it('rejects a valueParam that is not a command param', () => {
    expect(preflightEditBinding(binding({ valueParam: 'nope' }), command).editable).toBe(false);
  });

  it('rejects a mapped param that is not a command param', () => {
    expect(preflightEditBinding(binding({ params: { bogus: 'id' } }), command).editable).toBe(
      false
    );
  });

  it('rejects when a required param is left uncovered', () => {
    // newQty is the valueParam but orderId (required) is unmapped → incomplete command.
    expect(preflightEditBinding(binding({ params: {} }), command).editable).toBe(false);
  });

  it('allows omitting an optional param', () => {
    expect(preflightEditBinding(binding(), command).editable).toBe(true); // `note` is optional
  });

  it('rejects a binding that also maps the valueParam (would overwrite the edited value)', () => {
    expect(
      preflightEditBinding(binding({ params: { orderId: 'id', newQty: 'x' } }), command).editable
    ).toBe(false);
  });

  it('rejects mapping a timestamp param from a row field (coercion mismatch)', () => {
    const withTs: CommandDefinition = {
      id: 'cmd.ts',
      timeoutMs: 1000,
      params: [
        { id: 'newQty', type: 'int64', required: true },
        { id: 'at', type: 'timestamp', required: true },
      ],
    };
    const b: EditBinding = {
      column: 'qty',
      command: 'cmd.ts',
      valueParam: 'newQty',
      params: { at: 'updated' },
    };
    expect(preflightEditBinding(b, withTs).editable).toBe(false);
  });
});

describe('buildEditParams', () => {
  it('coerces the edited value + mapped row fields to typed wire values', () => {
    const result = buildEditParams(binding(), command, '42', { id: 'O-1', symbol: 'AAPL' });
    expect(result).toEqual({
      ok: true,
      params: { newQty: { t: 'int64', v: 42n }, orderId: { t: 'string', v: 'O-1' } },
    });
  });

  it('blocks on an invalid edited value (per the param contract) with the field + message', () => {
    const result = buildEditParams(binding(), command, 'abc', { id: 'O-1' }); // not an int64
    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.field).toBe('newQty');
      expect(result.message).toBeTruthy();
    }
  });

  it('blocks when the value violates a bound (mirrors the server rule)', () => {
    const result = buildEditParams(binding(), command, '0', { id: 'O-1' }); // minimum 1
    expect(result.ok).toBe(false);
  });

  it('errors (no row-key fallback) when a mapped row field is absent', () => {
    const result = buildEditParams(binding(), command, '42', { symbol: 'AAPL' }); // no `id` field
    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.field).toBe('orderId');
    }
  });
});
