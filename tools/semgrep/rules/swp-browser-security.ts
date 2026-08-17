/* eslint-disable */
// Test fixture for swp-browser-security.yaml, run by `pnpm sast:test` (semgrep --test).
//
// `ruleid:` = this line MUST match. `ok:` = this line must NOT match. Both directions matter: a
// rule that matches nothing on the real tree looks identical to a rule that is silently broken,
// and the `ok:` cases are what stop a rule from being widened into noise later.
//
// Not TypeScript that compiles, and not meant to be — semgrep matches syntax, and this file is
// outside every tsconfig project. It is also outside what `pnpm lint` covers (eslint runs
// per-package; tools/ is not a package), which is why the eslint-disable above is belt-and-braces.

declare const handler: (e: MessageEvent) => void;
declare const win: Window;
declare const port: MessagePort;
declare const channel: BroadcastChannel;
declare const msg: unknown;
declare const el: HTMLElement;
declare const untrusted: string;

// --- swp-window-message-listener -------------------------------------------------------------
// ruleid: swp-window-message-listener
window.addEventListener('message', handler);
// ruleid: swp-window-message-listener
globalThis.addEventListener('message', handler);
// ruleid: swp-window-message-listener
window.onmessage = handler;

// The sanctioned paths: a port and a channel are bound to their peer, so there is no origin to
// check and nothing for the rule to say.
// ok: swp-window-message-listener
port.addEventListener('message', handler);
// ok: swp-window-message-listener
channel.onmessage = handler;
// ok: swp-window-message-listener
port.onmessage = handler;
// A different window event is not this rule's business.
// ok: swp-window-message-listener
window.addEventListener('resize', handler);

// --- swp-wildcard-post-message ---------------------------------------------------------------
// ruleid: swp-wildcard-post-message
win.postMessage(msg, '*');
// ok: swp-wildcard-post-message
win.postMessage(msg, 'https://app.example.com');
// ok: swp-wildcard-post-message
win.postMessage(msg, window.location.origin);
// A MessagePort's postMessage takes transferables, not a target origin — the `*` form cannot occur.
// ok: swp-wildcard-post-message
port.postMessage(msg);

// --- swp-credentials-in-web-storage ----------------------------------------------------------
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('authToken', untrusted);
// ruleid: swp-credentials-in-web-storage
sessionStorage.setItem('refresh_token', untrusted);
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('sc.api-key', untrusted);
// ruleid: swp-credentials-in-web-storage
globalThis.localStorage.setItem('BearerCredential', untrusted);

// What the client legitimately persists today: a theme axis and a leader epoch.
// ok: swp-credentials-in-web-storage
localStorage.setItem('sc.theme.mode', 'dark');
// ok: swp-credentials-in-web-storage
localStorage.setItem('sc.leader.epoch', '7');

// --- swp-html-sink-via-set-attribute ---------------------------------------------------------
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('srcdoc', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('href', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('formaction', untrusted);
// Case-insensitive: the DOM does not care, so neither does the rule.
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('SrcDoc', untrusted);

// Attributes that carry no markup and no navigation.
// ok: swp-html-sink-via-set-attribute
el.setAttribute('aria-rowindex', '4');
// ok: swp-html-sink-via-set-attribute
el.setAttribute('class', 'sc-grid');
// ok: swp-html-sink-via-set-attribute
el.setAttribute('data-panel-id', untrusted);
