/**
 * The rule deciding whether an asset URL may be used (ADR-0026, #141): a metadata ref (icons, sounds) or
 * a URL in data (the `markdown` view's images and relative links, ADR-0054).
 *
 * It lives in this dependency-free leaf, exported as `@soliscode/theme/asset-ref`, so `components`, the
 * panel SDK and `settings` can all import it (ADR-0054 D2). This is the CLIENT half of one rule. The server's `AssetRef.isSafe` (webui-metadata) is the publish
 * gate that fails a document loudly; this is the fail-safe for metadata that reached a browser anyway —
 * from an older server, a misconfigured one, or an app calling `resolveIcon` directly. Both are pinned
 * against each other by `metadata/vectors/assets/asset-refs.json`, so they cannot drift into two rules
 * (#138). Change the rule in the fixture first; both sides will tell you.
 *
 * **A ref is a same-origin relative path.** Not "https or relative": ADR-0025 ships `img-src 'self'`,
 * so a cross-origin asset that passed validation would be blessed at publish and then blocked at
 * render.
 *
 * **The check is syntactic, not `new URL(ref, base)`.** The parser that actually decides is the
 * browser's, and the server has no access to it; deferring to each language's own URL parser would buy
 * robustness on one side at the cost of the property that matters more — that the two sides are
 * provably the same rule.
 *
 * **Why a codepoint range and never `/\s/`.** JavaScript's `\s` matches U+00A0, U+2028 and U+FEFF;
 * Java's `\s` matches none of them. "Reject whitespace", implemented faithfully in both languages, is
 * two different rules. Those codepoints resolve *same-origin* in a browser, so they are ordinary path
 * characters and are accepted; the fixture pins them as drift canaries.
 *
 * The C0-and-space range is load-bearing for security rather than hygiene: browsers **strip** TAB, LF
 * and CR from a URL before parsing, so `"/\t/evil.com/x.svg"` resolves to `//evil.com/x.svg`. A check
 * reading only the first two characters would pass it.
 */

/** The highest rejected codepoint in the low range: the C0 controls and SPACE. */
const MAX_REJECTED_LOW = 0x20;

/** DEL, the one rejected codepoint above the low range. */
const DEL = 0x7f;

/**
 * Whether `ref` may be used as an asset URL.
 *
 * Nullish is accepted as an input and answered `false`, matching Java's `isSafe(null)`. The metadata
 * call sites are typed `string`, so this is about the two implementations being the same TOTAL
 * function rather than about a reachable path — a parity gap the JSON fixture cannot express.
 *
 * @param ref the raw value (a metadata ref, or a URL from data)
 * @returns true when the ref is a same-origin relative path
 */
export function isSafeAssetRef(ref: string | null | undefined): boolean {
  if (ref === null || ref === undefined || ref === '') {
    return false;
  }
  // `//host` is the trap this rule exists for: it looks relative and resolves cross-origin.
  if (ref.startsWith('//')) {
    return false;
  }
  let schemeOver = false;
  for (let i = 0; i < ref.length; i++) {
    const c = ref.charCodeAt(i);
    if (c <= MAX_REJECTED_LOW || c === DEL) {
      return false;
    }
    // A browser reads `\` as `/` in a special scheme, so `/\evil.com` is `//evil.com`. Rejected
    // wherever it appears rather than positionally: simpler to state, simpler to port.
    if (c === 0x5c /* backslash */) {
      return false;
    }
    if (c === 0x2f /* / */ || c === 0x3f /* ? */ || c === 0x23 /* # */) {
      // The scheme, if there is one, is over by here. A colon later is ordinary data: a timestamp in
      // a query (`x.svg?t=2026-08-20T12:00:00Z`) or a sprite id in a fragment. `?` and `#` terminate
      // the scan as surely as `/` does — a scheme cannot contain either.
      schemeOver = true;
    } else if (c === 0x3a /* : */ && !schemeOver) {
      // A colon before any of them IS a scheme delimiter — including in `foo:bar`, which has no slash
      // at all and is parsed as a scheme rather than the relative path it resembles.
      return false;
    }
  }
  return true;
}
