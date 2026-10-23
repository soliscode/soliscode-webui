/**
 * `/packs/index.json`: what the UI server says is installed (ADR-0045 D10, #275).
 *
 * Fetched once per window. A FAILED index is any of: a non-200, a timeout or network error, a non-JSON
 * `Content-Type`, or a body that is not the index shape. The last case is the one that matters in
 * practice: a static host answering an unknown path with its `index.html` and a 200. A failure is not
 * an error the shell can do anything about, so it is logged once and every operator-pack panel shows
 * it; core and first-party panels never depend on the index.
 *
 * The shape is pinned by `metadata/vectors/packs/index.json`, which the Java controller test reads too.
 */

interface PackIndexEntry {
  /** The raw declaration the server validated documents against. */
  readonly declaration: unknown;
  /** `/packs/<id>/<file>`, or null when the server cannot serve one. */
  readonly bundle: string | null;
  /** Why there is no bundle, as the server reported it. */
  readonly problem: string | null;
}

export interface PackIndex {
  readonly firstParty: readonly { readonly id: string; readonly version: string }[];
  readonly operator: readonly PackIndexEntry[];
}

export type IndexResult =
  | { readonly ok: true; readonly index: PackIndex }
  | { readonly ok: false; readonly reason: string };

export const PACK_INDEX_URL = '/packs/index.json';

/**
 * Exactly the bundle URLs the UI server mints: `/packs/<pack id>/<file>.js|.mjs`, with the server's own
 * id and file-name rules. A prefix check is not enough: the browser normalises the URL before importing
 * it, so `/packs/../x.js` or `/packs/%2e%2e/x.js` would reach any script on the origin (CSP allows them
 * all, being 'self'). The file segment starts with a letter, digit or `_` and holds no `/` or `%`, so
 * it can never be `..` or an encoded one.
 */
export const BUNDLE_URL = /^\/packs\/[a-z][a-z0-9-]*\/[A-Za-z0-9_][A-Za-z0-9_.-]*\.m?js$/;
const TIMEOUT_MS = 5000;

const isObject = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);

/** The index, or undefined when `body` is not the index shape. */
export function parsePackIndex(body: unknown): PackIndex | undefined {
  if (!isObject(body) || !Array.isArray(body['firstParty']) || !Array.isArray(body['operator'])) {
    return undefined;
  }
  const firstParty: { id: string; version: string }[] = [];
  for (const e of body['firstParty'] as unknown[]) {
    if (!isObject(e) || typeof e['id'] !== 'string' || typeof e['version'] !== 'string') {
      return undefined;
    }
    firstParty.push({ id: e['id'], version: e['version'] });
  }
  const operator: PackIndexEntry[] = [];
  for (const e of body['operator'] as unknown[]) {
    if (!isObject(e) || !isObject(e['declaration'])) {
      return undefined;
    }
    const bundle = e['bundle'];
    const problem = e['problem'];
    // A bundle is a URL of the shape the server mints, never another origin or path: a URL the server
    // did not mint has no business in the shell's module graph.
    if (bundle !== null && (typeof bundle !== 'string' || !BUNDLE_URL.test(bundle))) {
      return undefined;
    }
    if (problem !== null && typeof problem !== 'string') {
      return undefined;
    }
    operator.push({ declaration: e['declaration'], bundle, problem });
  }
  return { firstParty, operator };
}

/** Fetch and classify the index. Never throws. */
export async function fetchPackIndex(
  fetchFn: typeof fetch,
  url: string = PACK_INDEX_URL,
  timeoutMs: number = TIMEOUT_MS
): Promise<IndexResult> {
  const abort = new AbortController();
  const timer = setTimeout(() => {
    abort.abort();
  }, timeoutMs);
  try {
    const response = await fetchFn(url, { signal: abort.signal, credentials: 'same-origin' });
    if (response.status !== 200) {
      return { ok: false, reason: `the server answered ${String(response.status)}` };
    }
    const type = response.headers.get('Content-Type') ?? '';
    if (!type.toLowerCase().startsWith('application/json')) {
      return { ok: false, reason: `the server answered ${type || 'no content type'}, not JSON` };
    }
    const index = parsePackIndex(await response.json());
    return index === undefined
      ? { ok: false, reason: 'the server answered something that is not a pack index' }
      : { ok: true, index };
  } catch (error) {
    return {
      ok: false,
      reason: abort.signal.aborted
        ? `no answer within ${String(timeoutMs / 1000)} s`
        : error instanceof Error
          ? error.message
          : String(error),
    };
  } finally {
    clearTimeout(timer);
  }
}
