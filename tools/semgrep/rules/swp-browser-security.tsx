/* eslint-disable */
// JSX half of the swp-browser-security.yaml fixture — see swp-browser-security.ts for the rest and
// for the `ruleid:`/`ok:` convention. Two structural notes, both learned the hard way:
//
//   - Split by extension because semgrep parses `.ts` without JSX, and a parse error there fails
//     the whole rule file's test run rather than just the cases that could not parse.
//   - Each element is bound to a const rather than nested as JSX children, because semgrep's test
//     harness only reads `//` line comments. A `{/* ruleid: ... */}` in child position is invisible
//     to it, so the expected matches silently become UNEXPECTED ones and the rule "fails" while
//     behaving perfectly.

declare const url: string;

// --- swp-unvalidated-url-sink ----------------------------------------------------------------
// ruleid: swp-unvalidated-url-sink
const dynamicImg = <img src={url} alt="" />;
// ruleid: swp-unvalidated-url-sink
const dynamicLink = <a href={url}>link</a>;
// ruleid: swp-unvalidated-url-sink
const dynamicFrame = <iframe src={url} />;
// ruleid: swp-unvalidated-url-sink
const dynamicScript = <script src={url} />;

// A literal is author-written, not attacker-supplied, and eslint's react/jsx-no-script-url already
// covers a literal `javascript:`. semgrep normalises `src="x"` into the same shape as `src={x}`,
// so these are the cases that keep the rule from flagging every static asset in the app.
// ok: swp-unvalidated-url-sink
const staticImg = <img src="/assets/logo.svg" alt="" />;
// ok: swp-unvalidated-url-sink
const staticLink = <a href="/docs">docs</a>;
// ok: swp-unvalidated-url-sink
const staticFrame = <iframe src="/embed" />;
// ok: swp-unvalidated-url-sink
const staticScript = <script src="/boot.js" />;

export { dynamicImg, dynamicLink, dynamicFrame, dynamicScript, staticImg, staticLink, staticFrame, staticScript };
