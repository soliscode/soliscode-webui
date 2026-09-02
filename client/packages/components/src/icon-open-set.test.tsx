/**
 * The OPEN icon set and its load ordering (ADR-0030, #162).
 *
 * Two distinct claims, and they are only meaningful together:
 *
 *  1. **Open** — an author may name any icon in the shipped Phosphor set with no pre-registration.
 *  2. **Ordered** — the set arrives as a separate chunk, so there is a window in which a
 *     metadata-named icon resolves to the `unknown` placeholder. That window must never contain a
 *     render. Here we prove the window exists and is closed by `loadIconSet`; the app-shell's
 *     `icon-ordering.test.ts` proves nothing can render inside it.
 *
 * Each test re-imports the module (`vi.resetModules`) because "has the set loaded" is process-wide
 * latched state — a test that ran earlier would otherwise decide this one's answer.
 */
import { render } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

type Registry = typeof import('./icon-registry.js');

const fresh = async (): Promise<Registry> => {
  vi.resetModules();
  return await import('./icon-registry.js');
};

const pathOf = (el: ReturnType<Registry['resolveIcon']>): string | undefined => {
  const { container } = render(<div>{el}</div>);
  return container.querySelector('svg path')?.getAttribute('d') ?? undefined;
};

beforeEach(() => {
  vi.resetModules();
});

describe('the built-ins are in the main bundle, and are enough for the shell’s own chrome', () => {
  it('resolve before the set has loaded', async () => {
    // L7: the shell renders its chrome BEFORE it connects. These glyphs cannot be lazy, and the
    // whole lazy-chunk design rests on the claim that the chrome names only these.
    const reg = await fresh();
    expect(reg.iconSetLoaded()).toBe(false);
    // The placeholder is itself a built-in, and has to be: the signal for a missing icon cannot be a
    // missing icon. It is the yardstick for the rest, so it is checked apart from them.
    const unknown = pathOf(reg.resolveIcon('unknown'));
    expect(unknown).toBeTruthy();
    for (const name of ['settings', 'close', 'more', 'plus', 'check', 'trash', 'pin']) {
      expect(pathOf(reg.resolveIcon(name)), name).toBeTruthy();
      expect(pathOf(reg.resolveIcon(name)), name).not.toBe(unknown);
    }
  });

  it('dialog-window has a glyph of its own (#163)', async () => {
    // It was referenced by the presentation switcher and never registered, so that button rendered
    // the unknown placeholder in production. The bug is not "a missing icon" — it is that a closed
    // registry lets the FRAMEWORK name a glyph nobody drew, and only a placeholder on screen says so.
    const reg = await fresh();
    const unknown = pathOf(reg.resolveIcon('unknown'));
    for (const name of [
      'dialog-window',
      'dialog-floating',
      'dialog-drawer-left',
      'dialog-drawer-right',
    ]) {
      expect(pathOf(reg.resolveIcon(name)), name).toBeTruthy();
      expect(pathOf(reg.resolveIcon(name)), name).not.toBe(unknown);
    }
  });
});

describe('the set is open once loaded', () => {
  it('a name nobody registered resolves, and did not before', async () => {
    // `rocket` is the ADR's own example of what an author should be able to write. Asserting BOTH
    // sides matters: "it resolves" alone would also pass if the whole set were eagerly bundled, which
    // is the design the measurement rejected.
    const reg = await fresh();
    const unknown = pathOf(reg.resolveIcon('unknown'));
    expect(pathOf(reg.resolveIcon('rocket'))).toBe(unknown);
    await reg.loadIconSet();
    expect(reg.iconSetLoaded()).toBe(true);
    const rocket = pathOf(reg.resolveIcon('rocket'));
    expect(rocket).toBeTruthy();
    expect(rocket).not.toBe(unknown);
  });

  it('a name in NO set still falls back — the unknown signal survives the widening', async () => {
    // The property the sprite and the font would each have had to rebuild. A row-inline affordance is
    // icon-only by design (metadataVersion 1.10), so an unresolvable name that renders *nothing* is
    // present, focusable and blank.
    const reg = await fresh();
    await reg.loadIconSet();
    const unknown = pathOf(reg.resolveIcon('unknown'));
    expect(pathOf(reg.resolveIcon('not-a-phosphor-icon'))).toBe(unknown);
    expect(reg.iconElement('not-a-phosphor-icon')?.querySelector('path')?.getAttribute('d')).toBe(
      unknown
    );
  });

  it('both renderers widen together', async () => {
    // The grid draws its row affordances imperatively. A lazy set that reached only the React
    // renderer would leave every grid row on the fallback glyph — the exact split ADR-0030 removed
    // from the built-ins, reintroduced by the loader.
    const reg = await fresh();
    await reg.loadIconSet();
    expect(reg.iconElement('rocket')?.querySelector('path')?.getAttribute('d')).toBe(
      pathOf(reg.resolveIcon('rocket'))
    );
  });
});

describe('precedence and idempotence', () => {
  it('the built-in names really are renames onto Phosphor, and still are after loading', async () => {
    // What published documents depend on: `close` is Phosphor's `x`, `settings` its `gear`, `pin` its
    // `push-pin`. Four bundled applications name these, so the mapping is a compatibility contract.
    //
    // Note what this does NOT prove. It looks like a precedence test — "the loader must not overwrite
    // an alias" — and it is not one: measured by mutation, deleting the loader's don't-overwrite guard
    // leaves it green. It cannot fail, because no alias shares a name with a DIFFERENT Phosphor icon,
    // and the generator refuses to build one that does. Precedence is tested one case down, where a
    // registered path genuinely collides. Kept for the mapping, stated plainly so nobody reads it as
    // the guard it resembles.
    const reg = await fresh();
    const RENAMES = [
      ['close', 'x'],
      ['settings', 'gear'],
      ['refresh', 'arrow-clockwise'],
      ['pin', 'push-pin'],
      ['save', 'floppy-disk'],
      ['more', 'dots-three'],
      ['dialog-window', 'app-window'],
    ] as const;
    const before = RENAMES.map(([ours]) => pathOf(reg.resolveIcon(ours)));
    await reg.loadIconSet();
    expect(RENAMES.map(([ours]) => pathOf(reg.resolveIcon(ours)))).toEqual(before);
    for (const [ours, theirs] of RENAMES) {
      expect(pathOf(reg.resolveIcon(ours)), `${ours} -> ${theirs}`).toBe(
        pathOf(reg.resolveIcon(theirs))
      );
    }
  });

  it('a registered path outranks the generated set', async () => {
    const reg = await fresh();
    reg.registerIconPath('rocket', 'M0 0h1v1H0z');
    await reg.loadIconSet();
    expect(pathOf(reg.resolveIcon('rocket'))).toBe('M0 0h1v1H0z');
  });

  it('concurrent callers all observe a fully loaded set', async () => {
    // What is deliberately NOT asserted here: that the chunk is imported exactly once.
    //
    // The review asked for it, and it turns out not to be observable from outside the module. I
    // tried — counting reads of the imported namespace — and then mutated `loading ??=` to
    // `loading =` to check the assertion was live. It stayed green: duplicate dynamic imports of one
    // specifier resolve through the module cache, and the merge is idempotent, so the latch has no
    // effect any caller can see. An assertion that survives the mutation of the line it exists to
    // protect is worse than no assertion, because it reads like coverage.
    //
    // So this pins the contract that IS observable, and the `??=` stands on being the clearer way to
    // write a latch rather than on a test.
    const reg = await fresh();
    const results = await Promise.all([reg.loadIconSet(), reg.loadIconSet(), reg.loadIconSet()]);
    expect(results).toHaveLength(3);
    expect(reg.iconSetLoaded()).toBe(true);
    await reg.loadIconSet();
    expect(pathOf(reg.resolveIcon('rocket'))).toBeTruthy();
  });
});

describe('a chunk load that resolves but cannot be read is recoverable', () => {
  it('clears its latch so a later attempt can retry', async () => {
    // Scoped deliberately, because the broader claim would be false. A **fetch** failure is recorded
    // in the browser's module map against this specifier: re-importing returns the same error, and
    // clearing the latch recovers nothing. What is recoverable is the narrower case injected here —
    // the module resolved and reading it threw — which is also the case `.then(onOk, onErr)` misses
    // entirely, since onErr never sees onOk throw.
    //
    // The fetch case is handled by being loud instead of by retrying: `interpret` awaits this, so a
    // rejection fails boot visibly rather than yielding an app with only the built-in icons.
    vi.resetModules();
    let fail = true;
    vi.doMock('./gen/icons-all.js', async () => {
      const actual =
        await vi.importActual<typeof import('./gen/icons-all.js')>('./gen/icons-all.js');
      return {
        get ALL_ICONS(): typeof actual.ALL_ICONS {
          if (fail) {
            fail = false;
            throw new Error('chunk unreadable');
          }
          return actual.ALL_ICONS;
        },
      };
    });
    try {
      const reg = await import('./icon-registry.js');
      await expect(reg.loadIconSet()).rejects.toThrow('chunk unreadable');
      expect(reg.iconSetLoaded()).toBe(false);
      await reg.loadIconSet();
      expect(reg.iconSetLoaded()).toBe(true);
      expect(pathOf(reg.resolveIcon('rocket'))).toBeTruthy();
    } finally {
      vi.doUnmock('./gen/icons-all.js');
    }
  });
});

describe('the framework’s own chrome never waits', () => {
  it('every name in BuiltinIcon draws a real glyph with no chunk loaded', async () => {
    // The runtime half of the `BuiltinIcon` union. The type stops the framework from NAMING a
    // non-built-in — that half is a compile error, verified by mutation — and this stops the set
    // from being named-but-empty. Both matter, and they fail differently: a bad name is caught at
    // build, an absent glyph only at the moment the shell paints its chrome before connecting.
    const reg = await fresh();
    const { ICON_ALIASES } = await import('./gen/icons-builtin.js');
    expect(reg.iconSetLoaded()).toBe(false);
    const unknown = pathOf(reg.resolveIcon('unknown'));
    const drawn = new Map<string, string | undefined>();
    for (const name of ICON_ALIASES.keys()) {
      const path = pathOf(reg.builtinIcon(name));
      expect(path, name).toBeTruthy();
      if (name !== 'unknown') {
        expect(path, name).not.toBe(unknown);
      }
      drawn.set(name, path);
    }
    expect(drawn.size).toBe(ICON_ALIASES.size);
  });
});
