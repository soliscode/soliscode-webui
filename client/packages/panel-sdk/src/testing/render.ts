/**
 * The fake's React: one root the KIT owns, rendering the pack's node through a portal into the panel
 * element, as the shell's `MountPortal` does (D4). React is imported lazily, so a pack that never calls
 * `ctx.render` (a raw ECharts panel) needs no react-dom to run the kit.
 *
 * The root is the kit's own `createRoot`, which the spy would otherwise count as the pack's: it is made
 * inside `kitOwned`, which the hook ignores.
 */
import type { ReactNode } from 'react';

import { kitOwned } from './hook.js';

interface Root {
  render(node: ReactNode): void;
  unmount(): void;
}

export interface KitRenderer {
  /** What the pack last asked to render. */
  readonly requested: ReactNode;
  readonly errors: readonly unknown[];
  request(node: ReactNode): void;
  flush(): Promise<void>;
  close(): Promise<void>;
}

export function renderer(element: HTMLElement): KitRenderer {
  let requested: ReactNode = null;
  let pending = false;
  let root: Root | undefined;
  let act: ((fn: () => Promise<void>) => Promise<void>) | undefined;
  let portal: ((node: ReactNode, into: Element) => ReactNode) | undefined;
  const errors: unknown[] = [];
  const container = document.createElement('div');

  const ensure = async (): Promise<void> => {
    if (root !== undefined) {
      return;
    }
    const [client, dom, react] = await Promise.all([
      import('react-dom/client'),
      import('react-dom'),
      import('react'),
    ]);
    (globalThis as Record<string, unknown>)['IS_REACT_ACT_ENVIRONMENT'] = true;
    act = react.act;
    portal = dom.createPortal;
    root = kitOwned(() =>
      client.createRoot(container, {
        onUncaughtError: (error) => {
          errors.push(error);
        },
      })
    );
  };

  const run = async (fn: () => void): Promise<void> => {
    if (act === undefined) {
      fn();
      return;
    }
    try {
      await act(() => {
        fn();
        return Promise.resolve();
      });
    } catch (error) {
      errors.push(error);
    }
  };

  return {
    get requested() {
      return requested;
    },
    errors,
    request: (node) => {
      requested = node;
      pending = true;
    },
    flush: async () => {
      if (!pending) {
        return;
      }
      pending = false;
      if (requested === null && root === undefined) {
        return; // nothing was ever rendered: no React needed
      }
      await ensure();
      const node = requested;
      await run(() => {
        root?.render(node === null || portal === undefined ? null : portal(node, element));
      });
    },
    close: async () => {
      if (root !== undefined) {
        const r = root;
        root = undefined;
        await run(() => {
          r.unmount();
        });
      }
    },
  };
}
