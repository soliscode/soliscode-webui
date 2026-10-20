// Hand-written types for client-version.mjs, so a TypeScript Vite config can import it (as tools/csp).

export const PLACEHOLDER: string;
export const DEV_VERSION: string;

/** Throws unless `version` is a release (0.1.N, N ≥ 1) or the dev value. Returns it. */
export function assertClientVersion(version: unknown): string;

export function resolveClientVersion(input: {
  env?: string;
  packageVersion: string;
  git: null | { tags: string[]; dirty: boolean };
}): string;

export function readGit(cwd: string): null | { tags: string[]; dirty: boolean };

export function clientVersion(root?: string, env?: string): string;

/** Run `cmd` with SC_CLIENT_VERSION set; non-zero unless the child exited 0 (signal, spawn failure). */
export function execWithVersion(version: string, cmd: string, args: string[]): number;
