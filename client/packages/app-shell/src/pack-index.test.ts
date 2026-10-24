import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import { SettingsService } from '@soliscode/settings';
import { describe, expect, it, vi } from 'vitest';

import { BUNDLE_URL, fetchPackIndex, parsePackIndex } from './pack-index.js';
import { createPackRegistry, followPackSettings, importModule, startPackIndex } from './packs.js';

/** The index shape both languages pin (the Java PacksIndexShapeTest emits exactly `index`). */
const FIXTURE = JSON.parse(
  readFileSync(
    join(import.meta.dirname, '..', '..', '..', '..', 'metadata', 'vectors', 'packs', 'index.json'),
    'utf8'
  )
) as {
  index: unknown;
  invalid: { name: string; body: unknown }[];
  tolerated: { name: string; body: unknown }[];
};

describe('the pack index shape (metadata/vectors/packs/index.json)', () => {
  it('parses the index the server emits', () => {
    const index = parsePackIndex(FIXTURE.index);
    expect(index?.operator.map((e) => [e.bundle, e.problem])).toEqual([
      ['/packs/probe/probe-abc123.js', null],
      [null, 'the bundle was built from version 0.9.0, the declaration is 1.0.0'],
    ]);
  });

  for (const bad of FIXTURE.invalid) {
    it(`refuses: ${bad.name}`, () => {
      expect(parsePackIndex(bad.body)).toBeUndefined();
    });
  }

  for (const ok of FIXTURE.tolerated) {
    it(`tolerates: ${ok.name}`, () => {
      expect(parsePackIndex(ok.body)).toEqual({ operator: [] });
    });
  }
});

const respond =
  (status: number, type: string | null, body: string): typeof fetch =>
  () =>
    Promise.resolve(
      new Response(body, { status, headers: type === null ? {} : { 'Content-Type': type } })
    );

describe('a failed index (D10): every way the answer can be unusable', () => {
  it('a non-200', async () => {
    expect(await fetchPackIndex(respond(404, 'text/html', ''))).toEqual({
      ok: false,
      reason: 'the server answered 404',
    });
  });

  it('an HTML 200 (a static host answering any path with its index.html)', async () => {
    const result = await fetchPackIndex(respond(200, 'text/html', '<!doctype html>'));
    expect(result).toEqual({ ok: false, reason: 'the server answered text/html, not JSON' });
  });

  it('JSON that is not an index', async () => {
    const result = await fetchPackIndex(respond(200, 'application/json', '{"packs":[]}'));
    expect(result.ok).toBe(false);
  });

  it('a network error', async () => {
    const result = await fetchPackIndex(() => Promise.reject(new TypeError('Failed to fetch')));
    expect(result).toEqual({ ok: false, reason: 'Failed to fetch' });
  });

  it('no answer within the timeout', async () => {
    vi.useFakeTimers();
    try {
      const hang = ((_url: string, init?: RequestInit) =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => {
            reject(new DOMException('aborted', 'AbortError'));
          });
        })) as unknown as typeof fetch;
      const pending = fetchPackIndex(hang, '/packs/index.json', 5000);
      await vi.advanceTimersByTimeAsync(5000);
      expect(await pending).toEqual({ ok: false, reason: 'no answer within 5 s' });
    } finally {
      vi.useRealTimers();
    }
  });

  it('a good answer', async () => {
    const result = await fetchPackIndex(
      respond(200, 'application/json; charset=utf-8', JSON.stringify(FIXTURE.index))
    );
    expect(result.ok).toBe(true);
  });
});

describe('the window registry and the index', () => {
  it('only the first index result counts', () => {
    const registry = createPackRegistry();
    registry.applyIndex({ ok: false, reason: 'first' });
    registry.applyIndex({ ok: true, index: { operator: [] } });
    expect(registry.indexState()).toEqual({ state: 'unavailable', reason: 'first' });
  });

  it('packIndex false settles with no request', async () => {
    const registry = createPackRegistry();
    const fetchFn = vi.fn();
    startPackIndex(false, registry, fetchFn);
    await registry.whenSettled();
    expect(fetchFn).not.toHaveBeenCalled();
    expect(registry.indexState().state).toBe('unavailable');
  });

  it("a settings service built BEFORE the index follows an operator pack's settings when it settles", () => {
    const registry = createPackRegistry();
    const service = new SettingsService();
    const off = followPackSettings(service, registry);
    expect(service.declarations().map((d) => d.id)).toEqual([]);
    const index = parsePackIndex(withSetting());
    if (index === undefined) {
      throw new Error('fixture is not an index');
    }
    registry.applyIndex({ ok: true, index });
    expect(service.declarations().map((d) => d.id)).toEqual(['probe.tint']);
    off();
  });
});

/** The fixture's index, its probe pack declaring one setting. */
function withSetting(): unknown {
  const index = structuredClone(FIXTURE.index) as {
    operator: { declaration: { viewTypes: Record<string, unknown>[] } }[];
  };
  index.operator = index.operator.slice(0, 1);
  const vt = index.operator[0]?.declaration.viewTypes[0];
  if (vt !== undefined) {
    vt['settings'] = [{ id: 'probe.tint', type: 'color', scopes: ['global'] }];
  }
  return index;
}

describe('a bundle URL is exactly what the server mints (#275 review)', () => {
  it('the server-minted shape passes', () => {
    expect(BUNDLE_URL.test('/packs/probe/probe-Dlgl7XOJ.js')).toBe(true);
    expect(BUNDLE_URL.test('/packs/my-pack/my-pack-1a2b.mjs')).toBe(true);
  });

  // Each of these normalises OUT of /packs (or to another origin) when the browser imports it.
  for (const url of [
    '/packs/../api/x.js',
    '/packs/probe/../../x.js',
    '/packs/%2e%2e/x.js',
    '/packs/probe/%2e%2e.js',
    '/packs/probe/..%2fx.js',
    '/packs/..\\swp/x.js',
    '//evil.example/packs/x.js',
    'https://evil.example/packs/p/x.js',
    '/packs/probe/.hidden.js',
    '/packs/Probe/x.js',
    '/packs/probe/x.css',
    '/packs/probe/sub/x.js',
  ]) {
    it(`refused: ${url}`, async () => {
      expect(BUNDLE_URL.test(url)).toBe(false);
      await expect(importModule(url)).rejects.toThrow('refusing to import a pack bundle');
      const index = { operator: [{ declaration: {}, bundle: url, problem: null }] };
      expect(parsePackIndex(index)).toBeUndefined();
    });
  }
});

describe('an index that lists one pack id twice (no server writes one)', () => {
  it('keeps the first entry and ignores the second, saying so', () => {
    const registry = createPackRegistry();
    const info = vi.spyOn(console, 'info').mockImplementation(() => undefined);
    const index = parsePackIndex(withSetting());
    const first = index?.operator[0];
    if (first === undefined) {
      throw new Error('fixture has no pack');
    }
    const second = { ...first, bundle: null, problem: 'the second copy' };
    registry.applyIndex({ ok: true, index: { operator: [first, second] } });
    expect(registry.problem('probe.list')).toBeUndefined(); // the first copy's (no problem), not the second's
    expect(info).toHaveBeenCalledWith(
      "[soliscode] ignored a second operator pack with the id 'probe'"
    );
    info.mockRestore();
  });
});

describe('registry listeners are isolated from each other', () => {
  it('a throwing listener does not stop the ones after it', () => {
    const registry = createPackRegistry();
    const after = vi.fn();
    const error = vi.spyOn(console, 'error').mockImplementation(() => undefined);
    registry.onChange(() => {
      throw new Error('boom');
    });
    registry.onChange(after);
    registry.applyIndex({ ok: true, index: { operator: [] } });
    expect(after).toHaveBeenCalledOnce();
    expect(error).toHaveBeenCalledOnce();
    error.mockRestore();
  });
});
