/**
 * The icon-set ordering invariant (ADR-0030, #162).
 *
 * The complete Phosphor set ships as a separate chunk, so there is a window in which a
 * metadata-named icon would resolve to the `unknown` placeholder. **Nothing may render inside that
 * window.** An icon that shows the placeholder for one frame and then corrects itself is, on screen,
 * indistinguishable from a mistyped name — and a `row-inline` affordance is icon-only by design
 * (metadataVersion 1.10), so the icon is its entire identity.
 *
 * The ADR's gate insisted this be *enforced and tested*, not observed to happen. It is enforced by
 * shape: `interpret` is async and awaits the chunk, and the pure parser it wraps is not reachable
 * from outside the package — so no route to an `AppModel` can outrun the load, **including the
 * ETag-cached route**, which arrives at interpretation with no network wait at all and is therefore
 * the one most likely to render first.
 *
 * This file must not import anything that loads the set as a side effect: the state under test is a
 * process-wide latch, and a test that shares a file with a loader can only ever observe `true`.
 */
import { describe, expect, it } from 'vitest';
import { iconSetLoaded } from '@soliscode/components';

import { interpret, parseAppModel } from './interpreter.js';

const DOC = JSON.stringify({
  metadataVersion: '1.0',
  app: { id: 'ordering', version: '1' },
});

describe('interpret() carries the icon-set guarantee', () => {
  it('has not loaded the set before anyone interprets', () => {
    // The premise every other assertion here rests on. If this is ever true at rest — an eager import
    // somewhere, a preload at module scope — the rest of this file proves nothing, because a latch
    // that starts set can never be observed to be set BY something.
    expect(iconSetLoaded()).toBe(false);
  });

  it('the pure parser does NOT load it — so the load is attributable to interpret()', () => {
    parseAppModel(DOC);
    expect(iconSetLoaded()).toBe(false);
  });

  it('resolves only after the set has loaded', async () => {
    const pending = interpret(DOC);
    // Still false synchronously after the call: the load is genuinely awaited rather than kicked off
    // and forgotten. A fire-and-forget preload would satisfy the assertion below and none of this one.
    expect(iconSetLoaded()).toBe(false);
    const model = await pending;
    expect(iconSetLoaded()).toBe(true);
    expect(model.app.id).toBe('ordering');
  });
});

describe('the package offers no route around it', () => {
  it('does not export the pure parser', async () => {
    // This is what makes the invariant structural rather than a convention. `parseAppModel` is
    // exported from its own module for this package's tests; if it ever escapes through the package
    // entry point, an application can obtain an `AppModel` — and render every icon in it — without
    // having awaited the chunk, and nothing else here would notice.
    const api: Record<string, unknown> = await import('./index.js');
    expect(Object.keys(api)).not.toContain('parseAppModel');
    expect(Object.keys(api)).toContain('interpret');
  });
});
