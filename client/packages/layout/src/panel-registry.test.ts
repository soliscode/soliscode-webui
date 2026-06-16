import { describe, expect, it, vi } from 'vitest';

import { PanelRegistry, type PanelSpec } from './panel-registry.js';

function spec(id: string, over: Partial<PanelSpec> = {}): PanelSpec {
  return { id, title: id.toUpperCase(), contentId: `view.${id}`, ...over };
}

describe('PanelRegistry', () => {
  it('opens a new panel, tracks order, and makes it active', () => {
    const reg = new PanelRegistry();
    expect(reg.open(spec('a'))).toBe(true);
    expect(reg.open(spec('b'))).toBe(true);
    expect(reg.list().map((p) => p.id)).toEqual(['a', 'b']);
    expect(reg.size()).toBe(2);
    expect(reg.active()).toBe('b');
    expect(reg.has('a')).toBe(true);
    expect(reg.get('a')?.title).toBe('A');
  });

  it('focuses (does not duplicate) when re-opening an existing id', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    reg.open(spec('b'));
    expect(reg.open(spec('a'))).toBe(false);
    expect(reg.size()).toBe(2);
    expect(reg.active()).toBe('a');
    // The original spec is retained (re-open focuses, it does not replace content).
    expect(reg.list().map((p) => p.id)).toEqual(['a', 'b']);
  });

  it('closes a panel and advances active to the most recent remaining', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    reg.open(spec('b'));
    reg.open(spec('c'));
    expect(reg.active()).toBe('c');
    expect(reg.close('c')).toBe(true);
    expect(reg.active()).toBe('b');
    expect(reg.list().map((p) => p.id)).toEqual(['a', 'b']);
  });

  it('closing a non-active panel leaves the active id unchanged', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    reg.open(spec('b'));
    expect(reg.active()).toBe('b');
    reg.close('a');
    expect(reg.active()).toBe('b');
  });

  it('closing the last panel clears the active id', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    reg.close('a');
    expect(reg.active()).toBeUndefined();
    expect(reg.size()).toBe(0);
  });

  it('close/setActive are no-ops for unknown ids', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    const listener = vi.fn();
    reg.onChange(listener);
    expect(reg.close('missing')).toBe(false);
    reg.setActive('missing');
    expect(listener).not.toHaveBeenCalled();
    expect(reg.active()).toBe('a');
  });

  it('setActive changes the active panel and notifies', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    reg.open(spec('b'));
    const listener = vi.fn();
    reg.onChange(listener);
    reg.setActive('a');
    expect(reg.active()).toBe('a');
    expect(listener).toHaveBeenCalledTimes(1);
    // Re-asserting the same active panel does not notify.
    reg.setActive('a');
    expect(listener).toHaveBeenCalledTimes(1);
  });

  it('clear removes every panel and notifies once when non-empty', () => {
    const reg = new PanelRegistry();
    reg.open(spec('a'));
    reg.open(spec('b'));
    const listener = vi.fn();
    reg.onChange(listener);
    reg.clear();
    expect(reg.size()).toBe(0);
    expect(reg.active()).toBeUndefined();
    expect(listener).toHaveBeenCalledTimes(1);
    // Clearing an already-empty registry does not notify.
    reg.clear();
    expect(listener).toHaveBeenCalledTimes(1);
  });

  it('notifies on open and close, and stops after unsubscribe', () => {
    const reg = new PanelRegistry();
    const listener = vi.fn();
    const off = reg.onChange(listener);
    reg.open(spec('a'));
    reg.close('a');
    expect(listener).toHaveBeenCalledTimes(2);
    off();
    reg.open(spec('b'));
    expect(listener).toHaveBeenCalledTimes(2);
  });
});
