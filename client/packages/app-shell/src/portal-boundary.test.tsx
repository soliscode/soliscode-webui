/**
 * Containment (ADR-0045 D4 §Containment, #273): one portal that throws while rendering shows its own
 * problem state; every other portal keeps rendering. Before this the shell had no error boundary at all,
 * and React 19 unmounts the root on an uncaught render error, so one bad panel blanked them all.
 */
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { PortalOutlet } from './portal-boundary.js';

function Boom(): never {
  throw new Error('pack render failed');
}

let cleanup: (() => void) | undefined;
afterEach(() => {
  cleanup?.();
  cleanup = undefined;
  vi.restoreAllMocks();
});

function render(mounts: Map<string, { host: HTMLElement; node: React.ReactNode; token: number }>): {
  rerender: (next: typeof mounts) => void;
} {
  const rootEl = document.createElement('div');
  document.body.append(rootEl);
  const root = createRoot(rootEl);
  act(() => {
    root.render(<PortalOutlet mounts={mounts} />);
  });
  cleanup = () => {
    act(() => {
      root.unmount();
    });
    rootEl.remove();
  };
  return {
    rerender: (next) => {
      act(() => {
        root.render(<PortalOutlet mounts={next} />);
      });
    },
  };
}

const host = (): HTMLElement => {
  const el = document.createElement('div');
  document.body.append(el);
  return el;
};

describe('PortalOutlet', () => {
  it('contains a throwing portal: it shows the problem, its sibling keeps rendering', () => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    const bad = host();
    const good = host();
    render(
      new Map([
        ['p1/pack', { host: bad, node: <Boom />, token: 1 }],
        ['p2/form', { host: good, node: <span>still here</span>, token: 2 }],
      ])
    );
    expect(bad.querySelector('[role="alert"]')?.textContent).toContain('pack render failed');
    expect(good.textContent).toBe('still here');
  });

  it('a remount (a new registration token) gets a fresh boundary, not a latched error', () => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    const el = host();
    const { rerender } = render(new Map([['p1/pack', { host: el, node: <Boom />, token: 1 }]]));
    expect(el.querySelector('[role="alert"]')).not.toBeNull();
    rerender(new Map([['p1/pack', { host: el, node: <span>recovered</span>, token: 2 }]]));
    expect(el.textContent).toBe('recovered');
  });
});
