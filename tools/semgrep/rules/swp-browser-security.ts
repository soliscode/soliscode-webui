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
const STORAGE_KEY = 'authToken';
const ATTR_NAME = 'srcdoc';
const WILDCARD = '*';
const SAFE_PATH = '/dashboard';
declare const plainObject: { location: string };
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
// ruleid: swp-window-message-listener
top.addEventListener('message', handler);
// The property form of the same three handles — the two pattern lists must stay in step.
// ruleid: swp-window-message-listener
top.onmessage = handler;
// ruleid: swp-window-message-listener
parent.onmessage = handler;
// ruleid: swp-window-message-listener
opener.onmessage = handler;
// No receiver, sibling of the bare addEventListener branch.
// ruleid: swp-window-message-listener
onmessage = handler;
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
// A class FIELD named onmessage is a MessagePort shim — the sanctioned path, and exactly what
// host-port.ts declares. The receiverless assignment pattern matched it until a
// `pattern-not-inside: class` was added, so this case is load-bearing.
class PortShim {
  // ok: swp-window-message-listener
  onmessage: ((e: MessageEvent) => void) | null = null;
}

// ...and the other half of that fix, which matters MORE. The class exclusion above must stay nested
// inside its own branch. Hoisted to the rule's top-level `patterns:` it applied to every branch and
// silently blinded the whole rule inside any class body — and most of this client is class-based.
// These three are the difference between a scoped exclusion and a blind rule.
class DangerousInsideAClass {
  wire(): void {
    // ruleid: swp-window-message-listener
    window.addEventListener('message', handler);
  }
  wireProperty(): void {
    // ruleid: swp-window-message-listener
    window.onmessage = handler;
  }
  wireWorkerGlobal(): void {
    // ruleid: swp-window-message-listener
    self.addEventListener('message', handler);
  }
  // The receiverless form inside a class METHOD — an assignment to the worker global, not a field.
  // A `pattern-not-inside: class` exclusion suppressed exactly this, and the SharedWorker core is
  // class-based, so this is the case that distinguishes "exclude the declaration" from "exclude
  // anything in a class".
  wireBareGlobal(): void {
    // ruleid: swp-window-message-listener
    onmessage = handler;
  }
}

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
// ruleid: swp-wildcard-post-message
postMessage(msg, { targetOrigin: '*' });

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
// ruleid: swp-unvalidated-navigation-sink
opener.open(untrusted);
// No receiver: the global `open` is `window.open`.
// ruleid: swp-unvalidated-navigation-sink
open(untrusted, '_blank');
// ruleid: swp-unvalidated-navigation-sink
globalThis.open(untrusted);
// ruleid: swp-unvalidated-navigation-sink
top.open(untrusted);
// ruleid: swp-unvalidated-navigation-sink
parent.open(untrusted);
// The bare `.location =` receivers, each enumerated in the rule and so each pinned here.
// ruleid: swp-unvalidated-navigation-sink
window.location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
self.location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
top.location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
parent.location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
opener.location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
globalThis.location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
location = untrusted;
// ruleid: swp-unvalidated-navigation-sink
location.assign(untrusted);
// ruleid: swp-unvalidated-navigation-sink
location.replace(untrusted);

// Interpolation and concatenation are attacker-influenced even though the expression BEGINS with a
// quote. An earlier revision excluded literals with a source-text regex ("does not start with a
// quote") and let both of these through — these two cases exist to keep that mistake from returning.
// ruleid: swp-unvalidated-navigation-sink
window.location.href = `/x/${untrusted}`;
// ruleid: swp-unvalidated-navigation-sink
window.location.href = 'a' + untrusted;
// ruleid: swp-unvalidated-navigation-sink
window.location.href = untrusted as string;
// ruleid: swp-unvalidated-navigation-sink
window.location.replace(String(untrusted));

// Author-written literal destinations, in the shapes that same source-text regex got wrong: a
// template with no interpolation, a parenthesised literal, and a const-extracted one (which only
// resolves because semgrep propagates constants into pattern matching).
// ok: swp-unvalidated-navigation-sink
window.location.href = '/dashboard';
// ok: swp-unvalidated-navigation-sink
window.location.href = `/dashboard`;
// ok: swp-unvalidated-navigation-sink
window.location.href = ('/parenthesised');
// ok: swp-unvalidated-navigation-sink
window.location.href = SAFE_PATH;
// ok: swp-unvalidated-navigation-sink
window.open('/panel', '_blank');
// ok: swp-unvalidated-navigation-sink
window.open('', 'named-target');
// A plain object that happens to have a `location` property. The generic `$X.location = $URL` form
// matched this, which is why the bare-assignment receivers are enumerated.
// ok: swp-unvalidated-navigation-sink
plainObject.location = untrusted;
// A literal twin for EVERY sink branch. The bare `open(...)` branch shipped without one and
// flagged `open('/safe')` — a false positive on ordinary code.
// ok: swp-unvalidated-navigation-sink
open('/safe', '_blank');
// ok: swp-unvalidated-navigation-sink
location = '/safe';
// ok: swp-unvalidated-navigation-sink
location.assign('/safe');
// ok: swp-unvalidated-navigation-sink
location.replace('/safe');
// ok: swp-unvalidated-navigation-sink
win.location.assign('/safe');
// ok: swp-unvalidated-navigation-sink
win.location.replace('/safe');
// ok: swp-unvalidated-navigation-sink
location.href = '/safe';
// One per enumerated `.location =` receiver: the branch list and the literal-twin list have to stay
// the same length, and only a case per receiver proves it.
// ok: swp-unvalidated-navigation-sink
window.location = '/safe';
// ok: swp-unvalidated-navigation-sink
self.location = '/safe';
// ok: swp-unvalidated-navigation-sink
top.location = '/safe';
// ok: swp-unvalidated-navigation-sink
parent.location = '/safe';
// ok: swp-unvalidated-navigation-sink
opener.location = '/safe';
// ok: swp-unvalidated-navigation-sink
globalThis.location = '/safe';
// ok: swp-unvalidated-navigation-sink
globalThis.open('/safe');
// ok: swp-unvalidated-navigation-sink
top.open('/safe');
// ok: swp-unvalidated-navigation-sink
parent.open('/safe');
// ok: swp-unvalidated-navigation-sink
opener.open('/safe');
// ok: swp-unvalidated-navigation-sink
self.open('/safe');
// Receivers that merely have an `open` method. The generic `$X.open(...)` form matched all of
// these — antd's notification centre included — which is how a rule earns being switched off.
// ok: swp-unvalidated-navigation-sink
dialogService.open(untrusted);
// ok: swp-unvalidated-navigation-sink
notification.open({ message: untrusted });

// KNOWN GAP — the bare `.location =` form on a LOCAL window handle. Enumerating receivers there is
// what stopped `plainObject.location` over-matching; the cost is this shape. The `.location.href`
// chain on the same handle IS caught (it is only ever a Location), which is the form app-shell
// actually uses.
// todoruleid: swp-unvalidated-navigation-sink
win.location = untrusted;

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
// Every alternative in the key regex gets a case, or a typo in it is invisible.
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('password', untrusted);
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('passwd', untrusted);
// ruleid: swp-credentials-in-web-storage
localStorage.setItem('Authorization', untrusted);
// ruleid: swp-credentials-in-web-storage
self.localStorage.setItem('id_token', untrusted);

// What the client legitimately persists today: a theme axis and a leader epoch.
// ok: swp-credentials-in-web-storage
localStorage.setItem('sc.theme.mode', 'dark');
// ok: swp-credentials-in-web-storage
localStorage.setItem('sc.leader.epoch', '7');
// ok: swp-credentials-in-web-storage
localStorage['sc.theme.mode'] = 'dark';
// A bare `auth` alternative in the key regex flagged both of these. `authToken` is still caught,
// via `token` — which is why `auth` was droppable and `authorization` named explicitly instead.
// ok: swp-credentials-in-web-storage
localStorage.author = untrusted;
// ok: swp-credentials-in-web-storage
localStorage.authPreference = untrusted;
// A store that is not web storage. Without the $STORE regex this rule would flag every cache,
// registry and Map-alike in the codebase that happens to hold something called a token.
// ok: swp-credentials-in-web-storage
tokenCache.setItem('authToken', untrusted);

// KNOWN GAPS — the key or the store arriving through a local alias. `metavariable-regex` matches
// the literal text bound to the metavariable and does not see a propagated constant, so a
// const-extracted key escapes. Accepted for the same reason as above.
// An INNOCUOUSLY-named const is the real gap. A const whose own name contains a trigger word
// (CREDENTIAL_KEY) matches on source text and fires, so pinning that one proved nothing.
// todoruleid: swp-credentials-in-web-storage
localStorage.setItem(STORAGE_KEY, untrusted);
// todoruleid: swp-credentials-in-web-storage
aliasedStore.setItem('authToken', untrusted);
// todoruleid: swp-credentials-in-web-storage
Object.assign(localStorage, { authToken: untrusted });

// ACCEPTED FALSE POSITIVES (todook = "should be ok, currently flags"). The key match is substring
// and deliberately errs toward over-matching: one annotated suppression costs less than a bearer
// token surviving logout in localStorage. Pinned so the bias is visible and measured rather than
// discovered by whoever trips it.
// todook: swp-credentials-in-web-storage
localStorage.setItem('tokenizeCache', untrusted);
// todook: swp-credentials-in-web-storage
localStorage.setItem('passwordless', untrusted);
// todook: swp-credentials-in-web-storage
localStorage.setItem('secretary', untrusted);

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
// A backtick literal binds as `` `srcdoc `` — leading tick, NO trailing one — so the regex's
// closing quote has to be optional. Assuming symmetry silently dropped this shape.
// ruleid: swp-html-sink-via-set-attribute
el.setAttribute(`srcdoc`, untrusted);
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
