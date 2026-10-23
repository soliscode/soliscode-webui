/**
 * The createRoot spy's other end (ADR-0045 §S6). `panelPackTest()` (from `@soliscode/panel-sdk/vite`)
 * redirects every `react-dom/client` import in the transformed graph to a module that calls
 * `globalThis.__SC_PANEL_KIT__.rootCreated(kind)` before creating the root. The hook lives on
 * `globalThis` because the spy module and this one may be different module instances: vitest inlines the
 * kit in a workspace and externalizes it from `node_modules`.
 *
 * `panelPackTest()` also sets `SC_PANEL_KIT_GUARD=1`; without it the spy is not installed and the kit
 * fails rather than reporting a check it could not make.
 */
const HOOK = '__SC_PANEL_KIT__';
const GUARD_ENV = 'SC_PANEL_KIT_GUARD';

let owned = 0;
let onRoot: ((kind: string) => void) | undefined;
/**
 * Roots made while no check was watching: a pack's MODULE scope runs when the test imports it, before
 * `checkPack` starts. Held here and reported by the next check (#276 review).
 */
const unwatched: string[] = [];

(globalThis as Record<string, unknown>)[HOOK] = {
  rootCreated: (kind: string) => {
    if (owned > 0) {
      return;
    }
    if (onRoot === undefined) {
      unwatched.push(kind);
    } else {
      onRoot(kind);
    }
  },
};

/** The roots created outside any check since the last call, and forget them. */
export function takeUnwatchedRoots(): string[] {
  return unwatched.splice(0);
}

/** Run `fn`; a root it creates is the kit's own, not the pack's. */
export function kitOwned<T>(fn: () => T): T {
  owned++;
  try {
    return fn();
  } finally {
    owned--;
  }
}

/** Report every root the pack creates to `cb` until the returned function is called. */
export function watchRoots(cb: (kind: string) => void): () => void {
  onRoot = cb;
  return () => {
    onRoot = undefined;
  };
}

/** Whether the spy is installed (the test runs under `panelPackTest()`). */
export function guardInstalled(): boolean {
  const env = (globalThis as { process?: { env?: Record<string, string | undefined> } }).process
    ?.env;
  return env?.[GUARD_ENV] === '1';
}
