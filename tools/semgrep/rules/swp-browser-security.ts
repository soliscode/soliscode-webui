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
declare const tokenCache: Storage;
// Aliases + const-extracted names, used by the `todoruleid:` cases below.
declare const aliasedWindow: Window;
declare const aliasedStore: Storage;
const EVENT_NAME = 'message';
const CREDENTIAL_KEY = 'authToken';
const ATTR_NAME = 'srcdoc';
const WILDCARD = '*';
declare const dialogService: { open: (id: string) => void };
declare const notification: { open: (cfg: { message: string }) => void };

// --- swp-window-message-listener -------------------------------------------------------------
// ruleid: swp-window-message-listener
window.addEventListener('message', handler);
// ruleid: swp-window-message-listener
globalThis.addEventListener('message', handler);
// ruleid: swp-window-message-listener
window.onmessage = handler;
// `self` is the global inside the SharedWorker — the most likely place to write this by accident.
// ruleid: swp-window-message-listener
self.addEventListener('message', handler);
// ruleid: swp-window-message-listener
self.onmessage = handler;
// ruleid: swp-window-message-listener
globalThis.onmessage = handler;
// No receiver: the global listener, which in worker scope is `self`'s.
// ruleid: swp-window-message-listener
addEventListener('message', handler);
// Cross-document handles are the same hazard by another name.
// ruleid: swp-window-message-listener
parent.addEventListener('message', handler);
// ruleid: swp-window-message-listener
opener.addEventListener('message', handler);
// The event name reaching the pattern through a const — semgrep propagates this one.
// ruleid: swp-window-message-listener
window.addEventListener(EVENT_NAME, handler);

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

// KNOWN GAPS (todoruleid = "should match, does not yet"). Both need the receiver to be tracked
// through a local alias, which semgrep OSS does not do for object identity. Accepted: these rules
// are tripwires against writing the construct by accident, and nobody aliases `window` by accident.
// If semgrep ever gains this, the fixture tells us.
// todoruleid: swp-window-message-listener
aliasedWindow.addEventListener('message', handler);
// todoruleid: swp-window-message-listener
window['addEventListener']('message', handler);

// --- swp-wildcard-post-message ---------------------------------------------------------------
// ruleid: swp-wildcard-post-message
win.postMessage(msg, '*');
// No receiver — the same call on the global.
// ruleid: swp-wildcard-post-message
postMessage(msg, '*');
// The options-object overload spells the same wildcard a different way.
// ruleid: swp-wildcard-post-message
win.postMessage(msg, { targetOrigin: '*' });
// ruleid: swp-wildcard-post-message
win.postMessage(msg, { targetOrigin: '*', transfer: [] });
// The origin reaching the pattern through a const — semgrep propagates this one.
// ruleid: swp-wildcard-post-message
win.postMessage(msg, WILDCARD);

// ok: swp-wildcard-post-message
win.postMessage(msg, 'https://app.example.com');
// ok: swp-wildcard-post-message
win.postMessage(msg, window.location.origin);
// ok: swp-wildcard-post-message
win.postMessage(msg, { targetOrigin: 'https://app.example.com' });
// A MessagePort's postMessage takes transferables, not a target origin — the `*` form cannot occur.
// ok: swp-wildcard-post-message
port.postMessage(msg);

// --- swp-unvalidated-navigation-sink ---------------------------------------------------------
// ruleid: swp-unvalidated-navigation-sink
window.location.href = untrusted;
// ruleid: swp-unvalidated-navigation-sink
location.href = untrusted;
// ruleid: swp-unvalidated-navigation-sink
win.location.assign(untrusted);
// ruleid: swp-unvalidated-navigation-sink
win.location.replace(untrusted);
// ruleid: swp-unvalidated-navigation-sink
window.open(untrusted, '_blank');
// ruleid: swp-unvalidated-navigation-sink
self.open(untrusted);

// A literal destination is author-written. The $URL regex is a SOURCE-TEXT test (does it start
// with a quote), so these cases are what keep it from inverting.
// ok: swp-unvalidated-navigation-sink
window.location.href = '/dashboard';
// ok: swp-unvalidated-navigation-sink
window.open('/panel', '_blank');
// ok: swp-unvalidated-navigation-sink
window.open('', 'named-target');
// Receivers that merely have an `open` method. The generic `$X.open(...)` form matched all of
// these — antd's notification centre included — which is how a rule earns being switched off.
// ok: swp-unvalidated-navigation-sink
dialogService.open(untrusted);
// ok: swp-unvalidated-navigation-sink
notification.open({ message: untrusted });

// --- swp-credentials-in-web-storage ----------------------------------------------------------
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('authToken', untrusted);
// ruleid: swp-credentials-in-web-storage
sessionStorage.setItem('refresh_token', untrusted);
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('sc.api-key', untrusted);
// ruleid: swp-credentials-in-web-storage
globalThis.localStorage.setItem('BearerCredential', untrusted);
// ruleid: swp-credentials-in-web-storage
window.localStorage.setItem('authToken', untrusted);
// ruleid: swp-credentials-in-web-storage
window.sessionStorage.setItem('id_token', untrusted);
// Index assignment is the same store write wearing a different hat.
// ruleid: swp-credentials-in-web-storage
localStorage['authToken'] = untrusted;
// ruleid: swp-credentials-in-web-storage
sessionStorage['oauth-secret'] = untrusted;
// Dot-property assignment — the $K regex leaves the quotes optional so one expression covers both.
// ruleid: swp-credentials-in-web-storage
localStorage.authToken = untrusted;
// ruleid: swp-credentials-in-web-storage
window.sessionStorage.jwtBearer = untrusted;

// What the client legitimately persists today: a theme axis and a leader epoch.
// ok: swp-credentials-in-web-storage
localStorage.setItem('sc.theme.mode', 'dark');
// ok: swp-credentials-in-web-storage
localStorage.setItem('sc.leader.epoch', '7');
// ok: swp-credentials-in-web-storage
localStorage['sc.theme.mode'] = 'dark';
// A store that is not web storage. Without the $STORE regex this rule would flag every cache,
// registry and Map-alike in the codebase that happens to hold something called a token.
// ok: swp-credentials-in-web-storage
tokenCache.setItem('authToken', untrusted);

// KNOWN GAPS — the key or the store arriving through a local alias. `metavariable-regex` matches
// the literal text bound to the metavariable and does not see a propagated constant, so a
// const-extracted key escapes. Accepted for the same reason as above.
// todoruleid: swp-credentials-in-web-storage
localStorage.setItem(CREDENTIAL_KEY, untrusted);
// todoruleid: swp-credentials-in-web-storage
aliasedStore.setItem('authToken', untrusted);
// todoruleid: swp-credentials-in-web-storage
Object.assign(localStorage, { authToken: untrusted });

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
// Every attribute the regex names gets a case, or a typo in the alternation is invisible.
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('src', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('srcset', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('innerHTML', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('outerHTML', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('action', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute('xlink:href', untrusted);
// setAttributeNS puts the namespace first, so the attribute name is the SECOND argument — an
// off-by-one in the pattern here would silently match nothing.
// ruleid: swp-html-sink-via-set-attribute
el.setAttributeNS(null, 'srcdoc', untrusted);
// ruleid: swp-html-sink-via-set-attribute
el.setAttributeNS('http://www.w3.org/1999/xlink', 'xlink:href', untrusted);

// Attributes that carry no markup and no navigation.
// ok: swp-html-sink-via-set-attribute
el.setAttribute('aria-rowindex', '4');
// ok: swp-html-sink-via-set-attribute
el.setAttribute('class', 'sc-grid');
// ok: swp-html-sink-via-set-attribute
el.setAttribute('data-panel-id', untrusted);
// The namespace argument must not be mistaken for the attribute name.
// ok: swp-html-sink-via-set-attribute
el.setAttributeNS('srcdoc', 'class', untrusted);

// KNOWN GAP — attribute name through a const, same metavariable-regex limitation as above.
// todoruleid: swp-html-sink-via-set-attribute
el.setAttribute(ATTR_NAME, untrusted);
