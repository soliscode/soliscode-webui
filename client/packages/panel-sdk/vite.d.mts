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
