import type { Plugin, UserConfig } from 'vite';

/** The shared modules of contract 1 (ADR-0045 D4/D10). */
export declare const SHARED_MODULES: readonly string[];
export declare const SHARED_MODULES_GLOBAL: '__SC_SHARED_MODULES__';
export interface PanelPackOptions {
  /** The pack's directory (holds pack.json). Default: the working directory. */
  root?: string;
  /** The module that default-exports `definePack(...)`. Default: src/index.ts. */
  entry?: string;
  outDir?: string;
}
/** The Vite plugin alone: shims the shared modules, refuses a second copy, writes pack-index.json. */
export declare function panelPackPlugin(options?: Pick<PanelPackOptions, 'root'>): Plugin;
/** The whole Vite config for a panel pack loaded from /packs. */
export declare function panelPack(options?: PanelPackOptions): UserConfig;
/** The module source a shared import becomes (exported for its test). */
export declare function sharedShim(id: string, names: readonly string[]): string;

/** The env var `panelPackTest()` sets so the kit knows its createRoot spy is installed (#276). */
export declare const KIT_GUARD_ENV: 'SC_PANEL_KIT_GUARD';
/** The global the spy reports to while the kit mounts a pack. */
export declare const KIT_HOOK_GLOBAL: '__SC_PANEL_KIT__';
/** The kit's createRoot spy alone, for a pack that composes its own vitest config. */
export declare function panelPackTestPlugin(): Plugin;
export interface PanelPackTestOptions {
  /** The vitest DOM environment. Default: 'jsdom' (install it as a dev dependency). */
  environment?: string;
}
/**
 * A pack's vitest config for `@soliscode/panel-sdk/testing`: the createRoot spy, its guard flag, a DOM,
 * and a 30 s test timeout (the kit is paced by animation frames). The kit fails when it runs without it. Merge your own settings over it with `mergeConfig`.
 */
export declare function panelPackTest(options?: PanelPackTestOptions): UserConfig;
