/**
 * Window-side connection client (doc 14 tasks 3 + 7 + 9): attaches to the app's SharedWorker,
 * surfaces connection + auth status, drives the OIDC login/logout redirects, and opens
 * subscriptions. The container supplies the already-constructed `SharedWorker` so this package owns
 * no worker-URL/bundling concern.
 *
 * Token custody lives entirely in the worker (doc 09). This window code only: generates the PKCE
 * pair, parks the secret verifier in `sessionStorage` across the full-page IdP redirect, and on
 * return hands the one-time `{code, verifier}` to the worker — it never sees the tokens themselves.
 * Connection status arrives as a bare {@link ConnStatus}; auth state as {@link AuthMessage};
 * subscription traffic as {@link SubMessage} (both tagged with `kind`).
 */
import {
  buildAuthorizeUrl,
  buildLogoutUrl,
  createPkcePair,
  randomToken,
  type OidcConfig,
} from './auth.js';
import type {
  AuthMessage,
  AuthState,
  ChannelId,
  CommandMessage,
  CommandValue,
  ConnStatus,
  Context,
  DecodedColumn,
  DecodedDelta,
  HostChangedMessage,
  LinkContextMessage,
  ActionParamsMessage,
  LocatedMessage,
  MetadataFailedMessage,
  MetadataMessage,
  MetadataUpdateMessage,
  NotificationMessage,
  PortRequest,
  RangedMessage,
  ResourceChangedMessage,
  SortSpec,
  SubMessage,
  SubscribeSpec,
  RefreshResult,
  RefreshedMessage,
  SubscriptionState,
  WindowBoundMessage,
  WindowMessage,
  WsEntryData,
  WsOp,
  WsResultMessage,
  WsErrorMessage,
} from './status.js';
import { INITIAL_SUBSCRIPTION_STATE } from './status.js';
import { CHANNEL_NONE } from './link-bus.js';
import type { HostPort } from './host-port.js';

/** The Application Definition fetched via {@link ConnectionClient.getMetadata} (doc 07/08). */
export interface MetadataResult {
  appId: string;
  version: string;
  etag: string;
  /** True when the presented etag was current; {@link definition} is then empty. */
  notModified: boolean;
  /** The Application Definition JSON document (empty when notModified). */
  definition: string;
}

export interface SubscribedInfo {
  schema: DecodedColumn[];
  totalRows: number;
}

export interface SubscribeRejection {
  code: number;
  message: string;
  /**
   * False when the subscription is still live (a SUBSCRIBE_UPDATE reject, e.g. an invalid filter) — the
   * caller reverts the rejected change and keeps the stream. True for a reject before the stream was ever
   * confirmed (unknown table, bad initial filter); the channel is then released.
   */
  terminal: boolean;
  /**
   * True for the STALE reject: the server dropped this subscription and the client should re-subscribe.
   * The table's output schema changed under it (#45), an activation raced its commit, or — since #233 — a
   * re-authorization could not tell what it was bound to. Always {@link terminal}; the caller should
   * remount / re-subscribe rather than surface the rejection text. NOT a denial: that is UNAUTHORIZED.
   */
  stale: boolean;
}

/** What {@link ConnectionClient.actionParams} asks about (ADR-0029 §7). */
export interface ActionParamsRequest {
  /** The SCOPE-QUALIFIED action id — build it with `formatActionId` from `@soliscode/protocol`. */
  action: string;
  /** The table the selection belongs to; empty for a scope that has none. */
  tableRef: string;
  /** The selected KEYS — not rows. The server holds the rows, and the client's copy can be stale. */
  selectionKeys: string[];
  /** The metadata the CLIENT resolved this action against, so the server can detect a stale request. */
  metadataVersion: string;
  metadataEtag: string;
  /** The target command's `timeoutMs`, which bounds the request (§7). Floored by this layer. */
  timeoutMs?: number;
}

/**
 * The resolved answer to {@link ConnectionClient.actionParams}.
 *
 * **Three outcomes, not two.** `unsupported` means the server never advertised the capability, and the
 * ADR is explicit that this is "a deployment fact, not a failure": the control falls back to what the
 * document declares and carries on. `error` is fail-closed — a form does not open, a dropdown
 * disables. Collapsing them would let a deployment without the feature brick every action that
 * declares it, which is the one thing §7 says must not happen.
 */
export type ActionParamsResult =
  | { kind: 'unsupported' }
  | { kind: 'ok'; defaults: Record<string, CommandValue>; options: Record<string, string[]> }
  | { kind: 'error'; code: string; message: string };

/** The resolved answer to a {@link SubscriptionChannel.locate}: the row's sorted-order index + key. */
export interface LocatedResult {
  found: boolean;
  index: number;
  key: string;
}

/**
 * The resolved answer to a {@link SubscriptionChannel.range}: the row `keys` of the selection span between
 * two anchors, in sorted order. `resolved = false` when an anchor is no longer in the view; `truncated`
 * (with empty `keys` + the full `spanCount`) when the span exceeds the server bound.
 */
export interface RangedResult {
  resolved: boolean;
  keys: string[];
  truncated: boolean;
  spanCount: number;
}

/** A live subscription: callbacks for its frames plus viewport/teardown controls. */
export interface SubscriptionChannel {
  readonly subId: number;
  onSubscribed(cb: (info: SubscribedInfo) => void): () => void;
  onDelta(cb: (delta: DecodedDelta) => void): () => void;
  /**
   * A terminal or non-terminal rejection for this subscription.
   *
   * **A consumer that renders a terminal state MUST branch on `rejection.stale` first.** `stale`
   * means the server tore the stream down and the caller should re-subscribe — a republished output
   * schema (#45), or a `principal` param whose claim moved (#197) — and it is the only code for
   * which that is true. Treating it as a refusal leaves a dead stream behind permanent error text
   * until the user reloads by hand, which is what `record-view` did until #197 found it. Every view
   * kind that subscribes handles this: `table-view`, `chart-view`, `record-view` (twice).
   *
   * A one-shot read that does not own a live stream is the exception — `chart-history` treats any
   * rejection as "seed nothing and accrue live", because its chart has its own live channel which
   * gets its own `stale`.
   */
  onReject(cb: (rejection: SubscribeRejection) => void): () => void;
  /**
   * What this subscription is SHOWING — source health and whether its rows are a truncated prefix
   * (ADR-0035 §4) — as one
   * current-value object, emitted immediately on subscribe and again whenever it changes.
   *
   * Replaces a per-frame `onStatus` that existed, was decoded, and was consumed by nothing for the
   * whole life of the protocol: doc 08 promised staleness UX, no view ever read it, and the server
   * never sent it either. A callback that only fires on a transition is a callback a view must
   * already be listening on to learn anything — so a view that mounts after the frame arrived shows
   * a healthy panel for a failing source, which is indistinguishable from the feature working.
   */
  onState(cb: (state: SubscriptionState) => void): () => void;
  /**
   * Re-read this subscription's scope from its source, now (ADR-0035 slice 4d).
   *
   * Resolves with a TERMINAL outcome, always — that is the whole point of the round trip: a control
   * that asked can stop on an answer rather than on a timer, and `applied` means a read completed
   * and its diff was flushed to this subscription before the answer (NOT that anything on screen
   * changed — a refresh that finds nothing new emits no delta).
   *
   * Resolves `cancelled` without a round trip when the server cannot answer: no `'refresh'`
   * capability, or the connection is not up. Anything in flight when the connection drops, the
   * stream re-snapshots, or the subscription is torn down also resolves `cancelled` — a request does
   * not survive its connection.
   */
  refresh(): Promise<RefreshResult>;
  /**
   * The worker is re-snapshotting this stream after a gap / non-resumed reconnect (NOT a user resort).
   * Fires before the fresh `onSubscribed` echo — the consumer arms its store for an atomic epoch swap;
   * the swap commits on that following `onSubscribed`.
   */
  onResnapshot(cb: () => void): () => void;
  setViewport(first: number, last: number): void;
  /** Change the server sort (full-state SUBSCRIBE_UPDATE; the worker preserves the current expand). */
  updateSort(sort: SortSpec[]): void;
  /** Replace the tree expand set (full-state SUBSCRIBE_UPDATE; the worker preserves the current sort). */
  updateExpanded(expandedKeys: string[]): void;
  /**
   * Replace the membership filter — the structured user filter serialized to the wire JSON string
   * (empty ⇒ no filter); full-state SUBSCRIBE_UPDATE, the worker preserves the current sort/expand. An
   * invalid filter comes back via {@link onReject} with `terminal: false`.
   */
  updateFilter(filter: string): void;
  /**
   * Locate the first row whose primary-sort-column value case-sensitively starts with `prefix` in the
   * server's full sorted order (#53), for off-window type-ahead. `fromIndex` is the inclusive cycle
   * anchor; `forward` walks down the order (else up). Resolves `found = false` — never rejects — when the
   * server lacks the `'locate'` capability, the column is unanswerable, or nothing matched, so the caller
   * simply keeps its loaded-window scan.
   */
  locate(
    column: string,
    prefix: string,
    fromIndex: number,
    forward: boolean
  ): Promise<LocatedResult>;
  /**
   * Request the row keys of a contiguous selection range between two anchor keys, in the server's full
   * sorted order (#53 slice 2) — for a Shift range whose anchor scrolled out of the loaded window. Resolves
   * `resolved = false` — never rejects — when the server lacks the `'range'` capability or an anchor is no
   * longer in the view, and `truncated` when the span is too large; the caller then keeps a single-select.
   */
  range(anchorKey: string, targetKey: string): Promise<RangedResult>;
  unsubscribe(): void;
}

/** One saved owner-scoped resource (a WS_* entry), as seen by window code (doc 09 §Tenancy). */
export interface ResourceEntry {
  id: string;
  name: string;
  /** The resource JSON document; may be empty in a {@link ResourceClient.list} entry (per kind). */
  document: string;
  revision: number;
  modifiedMs: number;
}

/** A workspace is a {@link ResourceEntry} of the {@code workspace} kind. */
export type WorkspaceEntry = ResourceEntry;

/**
 * Owner-scoped resource persistence over the WS_* family (doc 08), routed through the worker like
 * {@link getMetadata}. One instance is bound to a single resource kind (e.g. {@code "workspace"} or
 * {@code "theme"}); all operations are server-scoped to the authenticated subject (and, per kind, the
 * app) — a user only ever sees their own (doc 09 §Tenancy).
 */
export interface ResourceClient {
  /** Saves (creates/replaces); resolves the stored entry, or undefined if the server rejected it (e.g. a resource cap / over-size). */
  save(id: string, name: string, document: string): Promise<ResourceEntry | undefined>;
  /** Loads one resource by id; resolves undefined when none exists. */
  load(id: string): Promise<ResourceEntry | undefined>;
  /** Lists the caller's resources of this kind (whether the document is included is server/kind-defined). */
  list(): Promise<ResourceEntry[]>;
  /** Deletes a resource by id (idempotent). */
  remove(id: string): Promise<void>;
}

/** Owner-scoped workspace persistence — a {@link ResourceClient} bound to the {@code workspace} kind. */
export type WorkspaceClient = ResourceClient;

/**
 * The window-side proxy to the worker-hosted panel-linking bus (ADR-0016; panel-linking.md). A panel
 * {@link join}s a channel per source it follows (additive since ADR-0031); {@link broadcast} fans an
 * FDC3 Context out to the members of its OWN channel across all windows — its followers;
 * {@link onContext} receives its sources' contexts (each retained type is
 * replayed on join) — **never the panel's own broadcast** (origin exclusion). Client-only: no SWP frame.
 */
export interface LinkBus {
  /**
   * ADD a channel to this panel's memberships, replaying that channel's retained context to it.
   *
   * Additive since ADR-0031, where a panel may follow several sources at once — so it no longer
   * leaves the panel's prior channel, and a caller that means "switch" must leave first.
   * {@link CHANNEL_NONE} (`'none'`) still unlinks entirely: it is the palette's sentinel, not a
   * channel, and goes away with the palette.
   */
  join(panelId: string, channel: ChannelId): void;
  /** Leave one channel, or — with no channel — every channel this panel is on. */
  leave(panelId: string, channel?: ChannelId): void;
  /**
   * Broadcast a context on `channel`. The caller names it rather than the bus inferring it from
   * membership: from ADR-0031 a panel broadcasts on its OWN channel, which it is not a member of.
   * `cause` defaults to a fresh id.
   */
  broadcast(panelId: string, channel: ChannelId, context: Context, cause?: string): void;
  /**
   * Deliver a panel EVENT on `channel` — the non-retained, non-de-duped class (ADR-0032).
   *
   * Not a variant of `broadcast` with a flag, because the two differ in what they MEAN rather than
   * in a parameter: a context is the channel's current state, an event is something that happened.
   * So an event is not retained, not replayed to a joiner, not de-duped, and does not bring a
   * channel into existence. No `cause` — an event is never a replay.
   */
  event(panelId: string, channel: ChannelId, context: Context): void;
  /**
   * Receive contexts for every channel this panel is on (excluding its own broadcasts). The callback
   * is given the SOURCE channel, which is how a panel following several sources tells them apart.
   * Returns an unsubscribe.
   */
  onContext(
    panelId: string,
    cb: (context: Context, cause: string, channel: ChannelId) => void
  ): () => void;
}

export interface ConnectionClient {
  onStatus(cb: (s: ConnStatus) => void): () => void;
  status(): ConnStatus;
  onAuth(cb: (a: AuthMessage) => void): () => void;
  authState(): AuthState;
  /** Starts the OIDC Authorization Code + PKCE login (full-page redirect). No-op without `oidc`. */
  login(): Promise<void>;
  /** Discards worker-held tokens (BYE) and redirects to RP-initiated IdP logout. */
  logout(): void;
  /** Fetches an Application Definition (empty appId ⇒ this client's app); etag enables caching. */
  getMetadata(appId?: string, etag?: string): Promise<MetadataResult>;
  /** Notified when the server pushes METADATA_UPDATE (a new active version). Returns an unsubscribe. */
  onMetadataUpdate(cb: (update: MetadataUpdateMessage) => void): () => void;
  /** Notified on each server-pushed NOTIFICATION (fanned to all windows). Returns an unsubscribe. */
  onNotification(cb: (notification: NotificationMessage) => void): () => void;
  /**
   * Notified when ANOTHER window commits a WS_* resource write for {@code resource} (a live-synced kind;
   * settings.md T10, #99). Fires only for the given kind, only on a confirmed cross-window change (the
   * worker origin-excludes the writing window), and only for kinds on the worker's syncable allow-list.
   * {@code document} is the committed document (a save) or {@code ''} (a delete). Returns an unsubscribe.
   */
  onResourceChange(resource: string, cb: (id: string, document: string) => void): () => void;
  /** Owner-scoped workspace save/restore (WS_*) — shorthand for {@link resources}('workspace'). */
  readonly workspaces: WorkspaceClient;
  /**
   * Owner-scoped persistence for any WS_* resource kind (e.g. {@code 'theme'} for user themes). Returns
   * a {@link ResourceClient} bound to that kind; the server scopes every operation to the authenticated
   * subject (and, per kind, the app). Used by {@code @soliscode/settings} to back the theme store.
   */
  resources(kind: string): ResourceClient;
  /** Client-only panel-linking context bus (per-panel channels, FDC3 Context Data; ADR-0016/0031). */
  readonly linkBus: LinkBus;
  /** This window's identity (link keying + windowSend routing; see ConnectionOptions.windowId). */
  windowId(): string;
  /**
   * Send an opaque payload to another window, point-to-point (layout-manager.md §Cross-window
   * move v1). Routed by the host's reverse windowId index; an unknown target is a silent drop —
   * the caller's own timeout is the failure signal. Client-only, no SWP frame.
   */
  sendToWindow(targetWindowId: string, payload: unknown): void;
  /** Broadcast an opaque payload to every OTHER window (the window registry rides this, #34). */
  broadcastToWindows(payload: unknown): void;
  /** Receive payloads other windows sent to THIS window. Returns an unsubscribe. */
  onWindowMessage(cb: (fromWindowId: string, payload: unknown) => void): () => void;
  /**
   * Run just BEFORE this window's `portClosing` goes out on a real unload — the last chance to
   * send anything through the host (a later send is dropped: detach is terminal). Best-effort
   * (a crash skips it, like portClosing itself). Returns an unsubscribe.
   */
  onBeforeClose(cb: () => void): () => void;
  subscribe(spec: SubscribeSpec): SubscriptionChannel;
  /**
   * Ask the server what an action's parameters should default to, and what they may be set to
   * (ADR-0029 §7, SWP 1.16). One-shot, fired when a form or a dropdown OPENS.
   *
   * On the CLIENT, not a `SubscriptionChannel`, because it does not address a subscription: it names
   * a table and a selection, and rides control sub 0 as metadata does.
   *
   * **Resolves, never rejects** — a timeout is an answer. See {@link ActionParamsResult} for why
   * there are three of them and not two.
   */
  actionParams(request: ActionParamsRequest): Promise<ActionParamsResult>;
  /**
   * Raw command transport (the CommandTracker builds the lifecycle state machine on top). Submit a
   * command under a caller-allocated {@code correlation}; the matching ACK + single terminal arrive via
   * {@link onCommandEvent}. {@link releaseCommand} drops the worker route when the caller's deadline
   * fires (a late server reply is then ignored). The connection never retries a command.
   */
  submitCommand(
    correlation: number,
    commandId: string,
    params: Record<string, CommandValue>,
    timeoutMs?: number,
    /** Bulk fan-out correlation (#67): shared by the N per-row submissions of one user action. */
    groupId?: string
  ): void;
  onCommandEvent(cb: (event: CommandMessage) => void): () => void;
  releaseCommand(correlation: number): void;
  /**
   * Records a semantic user action for the audit trail (doc 10 §User-action audit). The worker batches
   * actions across windows and flushes one ACTION_LOG frame at ≤ 1 Hz (lowest-priority lane; buffered
   * across reconnects, drop-oldest at a cap). {@code detail} is serialized to a JSON object string and
   * MUST carry no sensitive values — redact at the call site (doc 09). Pass {@code windowId}/{@code
   * panelId} to scope the action; both default to empty for app-level actions. Command submissions are
   * NOT recorded here — the server audits those from the COMMAND frame (slice 3b).
   */
  recordAction(
    action: string,
    opts?: { windowId?: string; panelId?: string; detail?: Record<string, unknown> }
  ): void;
  /**
   * Records one client telemetry sample (doc 10 §Client). The worker batches samples and flushes one
   * CLIENT_METRICS frame at ≤ 1 Hz; the server keeps only catalog names (unknown names + high-cardinality
   * tags are dropped server-side). Use sparingly — this is a coarse health signal, not per-event tracing.
   */
  recordMetric(name: string, value: number, tags?: Record<string, string>): void;
}

/** The browser surface the OIDC redirect dance touches; injectable so the client unit-tests cleanly. */
interface BrowserLocation {
  readonly href: string;
  assign(url: string): void;
}
interface BrowserHistory {
  replaceState(data: unknown, unused: string, url?: string | null): void;
}

export interface ConnectionOptions {
  url: string;
  /** OIDC client config. When omitted, the worker runs in dev mode (dev token, no login UI). */
  oidc?: OidcConfig;
  /** Dev-mode access token sent in HELLO when `oidc` is absent (default `dev`). */
  devToken?: string;
  /**
   * Diagnostic label for THIS client build, sent as HELLO `client.app` (default `unknown`).
   *
   * NON-AUTHORITATIVE: the server scopes audit rows and per-app storage by its own active app id, never
   * by this. It was previously hard-coded to `dev-harness`, which silently mis-attributed every audit
   * row; it is a support/diagnostic aid only, so setting it wrong cannot affect server-side scoping.
   */
  clientApp?: string;
  /**
   * This window's identity for link keying + point-to-point window routing. Normally omitted (a
   * fresh UUID per load); an ADOPTED window (layout-manager.md §Cross-window move v1) passes the
   * id its opener generated in `#swpWindow` so the opener can address it. First-claim-wins
   * host-side: a duplicate live id silently degrades to a synthetic binding.
   */
  windowId?: string;
  storage?: Storage;
  location?: BrowserLocation;
  history?: BrowserHistory;
}

interface ChannelInternals {
  dispatch: (message: SubMessage) => void;
}

/** sessionStorage key holding the single-use PKCE verifier + CSRF state across the IdP redirect. */
const PKCE_STORAGE_KEY = 'swp.oidc.pkce';
/** A metadata fetch that gets no reply (e.g. the session ended) rejects after this, never hangs. */
const METADATA_TIMEOUT_MS = 15_000;
/** Backstop a pending LOCATE; on expiry it resolves found=false (the worker replies well within this). */
const LOCATE_TIMEOUT_MS = 12_000;

/**
 * The deadline for an ACTION_PARAMS_GET when the caller names none.
 *
 * §7 says the request is "bounded by the target command's `timeoutMs`", which the CALLER knows and
 * this layer does not — so the caller passes it and this is only the floor for one that cannot. It is
 * shorter than LOCATE's because the surface is BLOCKED on it: a form does not open and a dropdown
 * shows a spinner, where a locate merely delays a scroll.
 */
const ACTION_PARAMS_TIMEOUT_MS = 8_000;

/**
 * The ceiling on that deadline, whatever the command asks for.
 *
 * §7 says the request is bounded by the target command's `timeoutMs` — **capped**, and the cap is
 * not decoration. The worker drops its route after `ACTION_PARAMS_REPLY_TIMEOUT_MS`; a window
 * deadline beyond that inverts the invariant those two constants are written around, and the surface
 * then waits out the difference on a reply the worker has already discarded. Nothing bounds
 * `timeoutMs` in metadata, so this is where the bound has to be.
 */
const ACTION_PARAMS_MAX_TIMEOUT_MS = 12_000;
/** Backstop a pending RANGE; on expiry it resolves resolved=false (the worker replies well within this). */
const RANGE_TIMEOUT_MS = 12_000;
/** The WS_* repository kind for workspaces (settings + user themes reuse the family later). */
const WS_RESOURCE = 'workspace';

export function createConnectionClient(
  // Structurally `{ port }`: a real `SharedWorker`, or the leader-fallback connection (ADR-0005 —
  // `createFallbackConnection` returns the same shape, so window code cannot tell the difference).
  worker: { port: HostPort },
  urlOrOptions: string | ConnectionOptions
): ConnectionClient {
  const opts: ConnectionOptions =
    typeof urlOrOptions === 'string' ? { url: urlOrOptions } : urlOrOptions;
  const oidc = opts.oidc;

  const port = worker.port;
  let current: ConnStatus = { state: 'connecting' };
  let currentAuth: AuthState = 'unauthenticated';
  const statusListeners = new Set<(s: ConnStatus) => void>();
  const authListeners = new Set<(a: AuthMessage) => void>();
  const channels = new Map<number, ChannelInternals>();
  // A metadata fetch keeps its reject so a leader change can fail it FAST (ADR-0005 takeover) —
  // the dead host can't answer, and waiting out the 15s timeout would stall the app shell.
  const pendingMetadata = new Map<
    number,
    { resolve: (result: MetadataResult) => void; reject: (error: Error) => void }
  >();
  // A LOCATE settles on a `located` reply (matched by correlation) or the timeout; either resolves the
  // promise (never rejects) so a type-ahead miss silently falls back to the loaded-window scan (#53).
  const pendingLocate = new Map<number, (result: LocatedMessage) => void>();
  /** In-flight refreshes (slice 4d). Every one is settled — by an answer, or by losing the connection. */
  const pendingRefresh = new Map<number, (outcome: RefreshResult) => void>();
  const pendingActionParams = new Map<number, (result: ActionParamsMessage) => void>();
  // A RANGE settles on a `ranged` reply (matched by correlation) or the timeout; either resolves the
  // promise (never rejects) so an off-window range that can't be answered falls back to a single-select.
  const pendingRange = new Map<number, (result: RangedMessage) => void>();
  // A WS_* request settles on a wsResult (success) OR a wsError (a correlated server ERROR / disconnect,
  // #96) — hence both a resolve and a reject; the shared timeout is the third settle path.
  const pendingWs = new Map<
    number,
    { resolve: (result: WsResultMessage) => void; reject: (error: Error) => void }
  >();
  const metadataUpdateListeners = new Set<(update: MetadataUpdateMessage) => void>();
  const notificationListeners = new Set<(notification: NotificationMessage) => void>();
  // Window-side notification replay ring (notification-center.md §Backfill heal, #51): the worker
  // heals on WELCOME, but a window's notification runtime subscribes in a React effect after mount —
  // and a StrictMode remount DISPOSES that first runtime (store and all) and mounts a fresh one. So
  // the ring retains the last N messages permanently (bounded) and replays them, backfill-flagged
  // (history to the new subscriber: panel-only, id-deduped by its store), to EVERY newly-attached
  // listener — the same replay contract the worker gives a late-attaching port. Fixes
  // heal-before-mount, live-before-mount, and remount-after-flush alike.
  const NOTIFICATION_REPLAY_CAP = 500;
  const notificationReplay: NotificationMessage[] = [];
  // Live cross-window resource sync (#99): per-kind listeners for another window's committed WS_* write.
  const resourceChangeListeners = new Map<string, Set<(id: string, document: string) => void>>();
  const commandListeners = new Set<(event: CommandMessage) => void>();
  // Panel linking: per-panel context listener + the channel each local panel currently sits on, so an
  // incoming `linkContext` is routed to the right local panels with origin exclusion (a panel never
  // gets its own broadcast). The worker holds the authoritative registry; this is just window routing.
  const linkListeners = new Map<
    string,
    (context: Context, cause: string, channel: ChannelId) => void
  >();
  /**
   * `panelId → the channels it is on`. A SET since ADR-0031: it drives both the incoming dispatch
   * filter and the leader-fallback re-attach replay, so a single-valued map here would let links
   * work perfectly until a host takeover, at which point every panel silently re-joined one
   * arbitrary channel and dropped the rest.
   */
  const linkChannelsOf = new Map<string, Set<ChannelId>>();
  let linkCauseCounter = 0;
  const windowMessageListeners = new Set<(fromWindowId: string, payload: unknown) => void>();
  const beforeCloseCbs = new Set<() => void>();

  // Session-replay retention (ADR-0005 takeover; connection.md §Takeover re-attach): the client —
  // not the host, whose merged copy dies with a dead leader — retains each live subscription's
  // EFFECTIVE spec (initial spec merged with every sort/expand/filter update + latest viewport)
  // and its in-flight command correlations. On `hostChanged` it replays start → per-sub
  // subscribe{reattach} → linkJoins, and synthesizes the failure paths the dead host can't run.
  // Unused (but harmless) on the SharedWorker path, which never sends `hostChanged`.
  const retainedSubs = new Map<number, SubscribeSpec>();
  // The highest stream seq this window APPLIED per sub (from `subscribed`/`delta` dispatch) —
  // handed back on re-attach so the successor's resume never re-delivers applied frames.
  const appliedSeqOfSub = new Map<number, bigint>();
  const liveCommands = new Set<number>();

  // This window's stable identity for panel linking (issue #58) and point-to-point window routing
  // (layout-manager.md §Cross-window move v1): sent to the worker at `start` so link members key by
  // (windowId, panelId) and windowSend can address this window; used here to exclude only our OWN
  // panel's echo, so a same-id panel in ANOTHER window still receives a broadcast. Fresh per load
  // (the worker reaps it on unload) unless an adopted window supplies its opener-generated id;
  // `crypto` is guarded for non-browser test runtimes.
  const windowId =
    opts.windowId ??
    (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID()
      : `w-${String(Math.floor(Math.random() * 1_000_000_000))}`);
  // The identity the host ACTUALLY bound (first-claim-wins can degrade a requested id to a
  // synthetic fallback; Codex !283). Starts as the requested id; updated by `windowBound`. Both
  // windowId() and the link origin-exclusion self-identify by THIS, never the raw request.
  let effectiveWindowId = windowId;

  // v1: allocate sub ids + metadata correlations client-side from a random base + counter,
  // unique-enough across the few windows sharing one worker.
  const idBase = Math.floor(Math.random() * 1_000_000) * 1000;
  let idCounter = 0;

  const send = (request: PortRequest): void => {
    port.postMessage(request);
  };

  port.onmessage = (event: { data: unknown }): void => {
    const data = event.data as
      | ConnStatus
      | SubMessage
      | AuthMessage
      | MetadataMessage
      | MetadataFailedMessage
      | ActionParamsMessage
      | LocatedMessage
      | RefreshedMessage
      | RangedMessage
      | MetadataUpdateMessage
      | WsResultMessage
      | WsErrorMessage
      | ResourceChangedMessage
      | CommandMessage
      | NotificationMessage
      | LinkContextMessage
      | HostChangedMessage
      | WindowBoundMessage
      | WindowMessage;
    if ('kind' in data) {
      if (data.kind === 'windowBound') {
        effectiveWindowId = data.windowId;
        return;
      }
      if (data.kind === 'windowMessage') {
        for (const cb of windowMessageListeners) {
          cb(data.fromWindowId, data.payload);
        }
        return;
      }
      if (data.kind === 'hostChanged') {
        // The connection host changed underneath us (a leader-fallback takeover; the SharedWorker
        // path never sends this). Fail the in-flight correlated work FAST — the dead host cannot
        // run its own failure paths — then replay the retained session to the new host.
        for (const [, entry] of pendingMetadata) {
          entry.reject(new Error('connection host changed'));
        }
        pendingMetadata.clear();
        for (const [correlation, settle] of [...pendingLocate]) {
          settle({ kind: 'located', correlation, found: false, index: 0, key: '' });
        }
        pendingLocate.clear();
        for (const [correlation, settle] of [...pendingActionParams]) {
          // FAIL, not degrade. A locate that cannot be answered falls back to a loaded-window scan,
          // which is a worse answer to the same question; an action-params request that cannot be
          // answered has no fallback — §7 is fail-closed, and pretending the server said "no
          // defaults" would open a form on values nobody supplied.
          settle({
            kind: 'actionParams',
            correlation,
            outcome: 'error',
            defaults: {},
            options: {},
            code: 'ACTION_PARAMS_HOST_CHANGED',
            message: 'the connection host changed while the request was in flight',
          });
        }
        pendingActionParams.clear();
        for (const [correlation, settle] of [...pendingRange]) {
          settle({
            kind: 'ranged',
            correlation,
            resolved: false,
            keys: [],
            truncated: false,
            spanCount: 0,
          });
        }
        pendingRange.clear();
        for (const [, entry] of pendingWs) {
          entry.reject(new Error('connection host changed'));
        }
        pendingWs.clear();
        // Commands are never retried (D1): every in-flight one surfaces unknown-outcome.
        for (const correlation of [...liveCommands]) {
          for (const cb of commandListeners) {
            cb({ kind: 'commandDisconnected', correlation });
          }
        }
        liveCommands.clear();
        // Replay: identity, then every live subscription with its effective spec + applied
        // watermark, then links — closed by the end-of-replay marker the successor's barrier
        // counts (the `start` alone is not proof the whole replay arrived; Codex !280).
        sendStart();
        for (const [subId, spec] of retainedSubs) {
          send({
            type: 'subscribe',
            subId,
            spec: { ...spec },
            reattach: true,
            lastSeq: appliedSeqOfSub.get(subId),
          });
        }
        for (const [panelId, channels] of linkChannelsOf) {
          for (const channel of channels) {
            send({ type: 'linkJoin', panelId, channel });
          }
        }
        send({ type: 'reattachDone' });
        return;
      }
      if (data.kind === 'linkContext') {
        // A targeted message (replay-on-join) goes only to its `target` panel; an untargeted broadcast
        // goes to every local panel on that channel except the origin (origin exclusion). The origin is
        // (originWindow, origin panel): we exclude a local panel only when it IS that panel in THIS window,
        // so a same-id panel in another window still receives the broadcast (issue #58). An old worker that
        // stamps no `originWindow` falls back to origin-by-panelId (the prior, single-window behaviour).
        for (const [panelId, cb] of linkListeners) {
          if (data.target !== undefined) {
            if (panelId === data.target) {
              cb(data.context, data.cause, data.channel);
            }
          } else {
            const isOwnBroadcast =
              panelId === data.origin &&
              (data.originWindow === undefined || data.originWindow === effectiveWindowId);
            if (linkChannelsOf.get(panelId)?.has(data.channel) === true && !isOwnBroadcast) {
              cb(data.context, data.cause, data.channel);
            }
          }
        }
        return;
      }
      if (data.kind === 'auth') {
        currentAuth = data.state;
        if (data.state === 'unauthenticated' || data.state === 'expired') {
          // Auth boundary: the replay ring is the SESSION's history (same rule as the worker
          // backlog, #51). The module-scope client outlives a logout → remount, and a runtime
          // mounted after re-login must never be backfilled the previous user's notifications.
          notificationReplay.length = 0;
        }
        for (const cb of authListeners) {
          cb(data);
        }
        return;
      }
      if (data.kind === 'metadata') {
        pendingMetadata.get(data.correlation)?.resolve(data);
        pendingMetadata.delete(data.correlation);
        return;
      }
      if (data.kind === 'metadataFailed') {
        // The connection attempt this request waited for was refused (#319): the worker, which
        // alone knows which attempt that was, says so instead of leaving it to time out.
        pendingMetadata.get(data.correlation)?.reject(new Error(data.message));
        pendingMetadata.delete(data.correlation);
        return;
      }
      if (data.kind === 'located') {
        pendingLocate.get(data.correlation)?.(data);
        pendingLocate.delete(data.correlation);
        return;
      }
      if (data.kind === 'refreshed') {
        pendingRefresh.get(data.correlation)?.(data.outcome);
        pendingRefresh.delete(data.correlation);
        return;
      }
      if (data.kind === 'actionParams') {
        pendingActionParams.get(data.correlation)?.(data);
        pendingActionParams.delete(data.correlation);
        return;
      }
      if (data.kind === 'ranged') {
        pendingRange.get(data.correlation)?.(data);
        pendingRange.delete(data.correlation);
        return;
      }
      if (data.kind === 'wsResult') {
        const entry = pendingWs.get(data.correlation);
        pendingWs.delete(data.correlation); // one terminal per request — first wins, delete before settling
        entry?.resolve(data);
        return;
      }
      if (data.kind === 'wsError') {
        // A correlated server ERROR, or a disconnect/expiry drain (#96): fail the request FAST instead of
        // waiting out its timeout — the resource protocol's failure channel is a correlated ERROR frame.
        const entry = pendingWs.get(data.correlation);
        pendingWs.delete(data.correlation);
        entry?.reject(
          new Error(data.message || `resource request failed (code ${String(data.code)})`)
        );
        return;
      }
      if (data.kind === 'metadataUpdate') {
        for (const cb of metadataUpdateListeners) {
          cb(data);
        }
        return;
      }
      if (data.kind === 'notification') {
        notificationReplay.push(data);
        if (notificationReplay.length > NOTIFICATION_REPLAY_CAP) {
          notificationReplay.shift(); // drop-oldest; the store ring would evict it anyway
        }
        for (const cb of notificationListeners) {
          cb(data);
        }
        return;
      }
      if (data.kind === 'resourceChanged') {
        for (const cb of resourceChangeListeners.get(data.resource) ?? []) {
          cb(data.id, data.document);
        }
        return;
      }
      if (
        data.kind === 'commandAck' ||
        data.kind === 'commandResult' ||
        data.kind === 'commandReject' ||
        data.kind === 'commandTimeout' ||
        data.kind === 'commandDisconnected'
      ) {
        if (data.kind !== 'commandAck') {
          liveCommands.delete(data.correlation); // one terminal per command frees the retention
        }
        for (const cb of commandListeners) {
          cb(data);
        }
        return;
      }
      channels.get(data.subId)?.dispatch(data);
      return;
    }
    current = data;
    if (data.state !== 'connected') {
      // A request does not survive its connection: the server's answer — if it was ever sent — went
      // nowhere, and on reconnect there is nothing to correlate it with. Settling here is what keeps
      // a control from waiting forever on an answer that cannot arrive.
      for (const [correlation, settle] of [...pendingRefresh]) {
        pendingRefresh.delete(correlation);
        settle('cancelled');
      }
    }
    for (const cb of statusListeners) {
      cb(current);
    }
  };
  port.start();
  // The worker takes OIDC endpoints from its own build-time options, never from this message — so
  // `start` carries only the connect URL (origin-checked worker-side), an optional dev token, and this
  // window's link identity (bound per-port worker-side for panel-linking member keying, issue #58).
  // Factored so a leader-fallback `hostChanged` replay re-sends the identical identity.
  function sendStart(): void {
    send({
      type: 'start',
      url: opts.url,
      devToken: opts.devToken,
      windowId,
      clientApp: opts.clientApp,
    });
  }
  sendStart();
  if (oidc) {
    consumeRedirect();
  }

  // On a real unload (not a bfcache suspend, which may resume on this same port), tell the worker to reap
  // this window's link members so they don't linger fanning to a dead port (issue #58). Best-effort: a
  // crash skips it. Guarded so non-browser test runtimes without a global event target are unaffected.
  if (typeof globalThis.addEventListener === 'function') {
    globalThis.addEventListener('pagehide', (event) => {
      if (!event.persisted) {
        // App-level goodbyes FIRST (e.g. the window registry's windowClosed broadcast, #34):
        // portClosing makes the detach terminal host-side, so anything sent after it is dropped.
        for (const cb of beforeCloseCbs) {
          try {
            cb();
          } catch {
            // best-effort during teardown — never block the close path
          }
        }
        send({ type: 'portClosing' });
      }
    });
  }

  // After the IdP redirect the URL carries `?code=&state=`. Validate state against the parked PKCE
  // entry, hand the one-time code + verifier to the worker, and scrub the query so a reload can't
  // replay it. The verifier is single-use: removed whether or not the exchange proceeds.
  function consumeRedirect(): void {
    if (!oidc) {
      return;
    }
    const loc = browserLocation();
    const requestUrl = new URL(loc.href);
    const code = requestUrl.searchParams.get('code');
    const returnedState = requestUrl.searchParams.get('state');
    if (!code || !returnedState) {
      return;
    }
    const parked = browserStorage().getItem(PKCE_STORAGE_KEY);
    browserStorage().removeItem(PKCE_STORAGE_KEY);
    requestUrl.searchParams.delete('code');
    requestUrl.searchParams.delete('state');
    browserHistory().replaceState(
      null,
      '',
      requestUrl.pathname + requestUrl.search + requestUrl.hash
    );
    if (!parked) {
      return;
    }
    const { verifier, state } = JSON.parse(parked) as { verifier: string; state: string };
    if (returnedState !== state) {
      return; // CSRF / a different login attempt — drop it.
    }
    send({ type: 'authExchange', code, verifier });
  }

  const login = async (): Promise<void> => {
    if (!oidc) {
      return;
    }
    const pair = await createPkcePair();
    const state = randomToken(16);
    browserStorage().setItem(PKCE_STORAGE_KEY, JSON.stringify({ verifier: pair.verifier, state }));
    browserLocation().assign(buildAuthorizeUrl(oidc, { state, codeChallenge: pair.challenge }));
  };

  const logout = (): void => {
    send({ type: 'logout' });
    if (!oidc) {
      return;
    }
    // RP-initiated logout. The window has no id_token (the worker holds it), so we omit
    // id_token_hint; client_id + post_logout_redirect_uri still scope the logout for the IdP.
    const logoutUrl = buildLogoutUrl(oidc, {});
    if (logoutUrl) {
      browserLocation().assign(logoutUrl);
    } else if (oidc.postLogoutRedirectUri) {
      browserLocation().assign(oidc.postLogoutRedirectUri);
    }
  };

  const getMetadata = (appId = '', etag = ''): Promise<MetadataResult> =>
    new Promise<MetadataResult>((resolve, reject) => {
      const correlation = idBase + ++idCounter;
      const timer = setTimeout(() => {
        pendingMetadata.delete(correlation);
        // Say why when the connection is the reason (#319): "timed out" alone blamed the metadata for
        // a socket that never opened.
        const reason =
          current.failure !== undefined
            ? `: ${current.failure.message}`
            : current.state === 'connected'
              ? ''
              : ` (connection: ${current.state})`;
        reject(new Error(`metadata request timed out${reason}`));
      }, METADATA_TIMEOUT_MS);
      pendingMetadata.set(correlation, {
        resolve: (result) => {
          clearTimeout(timer);
          resolve(result);
        },
        reject: (error) => {
          clearTimeout(timer);
          reject(error);
        },
      });
      send({ type: 'metadataGet', correlation, appId, etag });
    });

  const wsRequest = (
    resource: string,
    op: WsOp,
    id: string,
    name: string,
    document: string
  ): Promise<WsResultMessage> =>
    new Promise<WsResultMessage>((resolve, reject) => {
      const correlation = idBase + ++idCounter;
      const timer = setTimeout(() => {
        pendingWs.delete(correlation);
        reject(new Error(`${resource} request timed out`));
      }, METADATA_TIMEOUT_MS);
      pendingWs.set(correlation, {
        resolve: (result) => {
          clearTimeout(timer);
          resolve(result);
        },
        reject: (error) => {
          clearTimeout(timer);
          reject(error);
        },
      });
      send({ type: 'wsRequest', correlation, op, resource, id, name, document });
    });

  const toResourceEntry = (entry: WsEntryData): ResourceEntry => ({
    id: entry.id,
    name: entry.name,
    document: entry.document,
    revision: entry.revision,
    modifiedMs: entry.modifiedMs,
  });

  // A ResourceClient bound to one WS_* resource kind; `resources(kind)` and the typed `workspaces`
  // convenience are both built from this, so a new kind (e.g. 'theme') needs no new transport.
  const resourceClient = (resource: string): ResourceClient => ({
    async save(id, name, document) {
      const result = await wsRequest(resource, 'put', id, name, document);
      const stored = result.entries[0];
      return stored ? toResourceEntry(stored) : undefined;
    },
    async load(id) {
      const result = await wsRequest(resource, 'get', id, '', '');
      const found = result.entries[0];
      return found ? toResourceEntry(found) : undefined;
    },
    async list() {
      const result = await wsRequest(resource, 'list', '', '', '');
      return result.entries.map(toResourceEntry);
    },
    async remove(id) {
      await wsRequest(resource, 'delete', id, '', '');
    },
  });

  const workspaces: WorkspaceClient = resourceClient(WS_RESOURCE);

  function browserStorage(): Storage {
    return opts.storage ?? globalThis.sessionStorage;
  }
  function browserLocation(): BrowserLocation {
    return opts.location ?? globalThis.location;
  }
  function browserHistory(): BrowserHistory {
    return opts.history ?? globalThis.history;
  }

  const subscribe = (spec: SubscribeSpec): SubscriptionChannel => {
    // The `table-params` capability is NOT checked here. `subscribe` can be called while the
    // connection is still coming up, when `capabilities` is legitimately absent — and stripping the
    // scope then produced an UNSCOPED subscribe on a perfectly capable server, which is the exact
    // outcome the gate exists to prevent, arriving from the gate itself. The check belongs where the
    // frame is actually sent and the negotiated capability is known: see the worker's SUBSCRIBE path.
    const subId = idBase + ++idCounter;
    const subscribedCbs = new Set<(info: SubscribedInfo) => void>();
    const deltaCbs = new Set<(delta: DecodedDelta) => void>();
    const rejectCbs = new Set<(rejection: SubscribeRejection) => void>();
    const stateCbs = new Set<(state: SubscriptionState) => void>();
    let state: SubscriptionState = INITIAL_SUBSCRIPTION_STATE;
    const setState = (next: Partial<SubscriptionState>): void => {
      const merged = { ...state, ...next };
      if (
        merged.health === state.health &&
        merged.incomplete === state.incomplete &&
        merged.data.kind === state.data.kind &&
        (merged.data.kind !== 'known' ||
          state.data.kind !== 'known' ||
          merged.data.pending === state.data.pending)
      ) {
        return;
      }
      state = merged;
      for (const cb of stateCbs) {
        cb(state);
      }
    };
    const resnapshotCbs = new Set<() => void>();

    const channel: SubscriptionChannel = {
      subId,
      onSubscribed(cb) {
        subscribedCbs.add(cb);
        return () => subscribedCbs.delete(cb);
      },
      onDelta(cb) {
        deltaCbs.add(cb);
        return () => deltaCbs.delete(cb);
      },
      onReject(cb) {
        rejectCbs.add(cb);
        return () => rejectCbs.delete(cb);
      },
      onState(cb) {
        stateCbs.add(cb);
        cb(state); // current value, not an event: a late subscriber still learns what holds
        return () => stateCbs.delete(cb);
      },
      onResnapshot(cb) {
        resnapshotCbs.add(cb);
        return () => resnapshotCbs.delete(cb);
      },
      setViewport(first, last) {
        const retained = retainedSubs.get(subId);
        if (retained !== undefined) {
          retained.first = first;
          retained.last = last;
        }
        send({ type: 'viewport', subId, first, last });
      },
      updateSort(sort) {
        const retained = retainedSubs.get(subId);
        if (retained !== undefined) {
          retained.sort = sort;
        }
        send({ type: 'subscribeUpdate', subId, sort });
      },
      updateExpanded(expandedKeys) {
        const retained = retainedSubs.get(subId);
        if (retained !== undefined) {
          retained.hierarchyExpand = expandedKeys;
        }
        send({ type: 'subscribeUpdate', subId, expandedKeys });
      },
      updateFilter(filter) {
        const retained = retainedSubs.get(subId);
        if (retained !== undefined) {
          retained.filter = filter;
        }
        send({ type: 'subscribeUpdate', subId, filter });
      },
      refresh() {
        return new Promise<RefreshResult>((resolve) => {
          if (!current.capabilities?.includes('refresh') || current.state !== 'connected') {
            resolve('cancelled');
            return;
          }
          const correlation = idBase + ++idCounter;
          pendingRefresh.set(correlation, resolve);
          send({ type: 'refresh', subId, correlation });
        });
      },
      locate(column, prefix, fromIndex, forward) {
        return new Promise<LocatedResult>((resolve) => {
          // Gate on the server's advertised capability — a pre-1.12 server (or one without 'locate')
          // would not answer, so resolve found=false without a round-trip and keep the loaded-window scan.
          if (!current.capabilities?.includes('locate')) {
            resolve({ found: false, index: 0, key: '' });
            return;
          }
          const correlation = idBase + ++idCounter;
          const timer = setTimeout(() => {
            pendingLocate.delete(correlation);
            resolve({ found: false, index: 0, key: '' }); // best-effort: degrade to the loaded-window scan
          }, LOCATE_TIMEOUT_MS);
          pendingLocate.set(correlation, (result) => {
            clearTimeout(timer);
            resolve({ found: result.found, index: result.index, key: result.key });
          });
          send({ type: 'locate', subId, correlation, column, prefix, fromIndex, forward });
        });
      },
      range(anchorKey, targetKey) {
        return new Promise<RangedResult>((resolve) => {
          // Gate on the advertised capability — a server without 'range' would not answer, so resolve
          // resolved=false without a round-trip and keep a single-select of the target.
          if (!current.capabilities?.includes('range')) {
            resolve({ resolved: false, keys: [], truncated: false, spanCount: 0 });
            return;
          }
          const correlation = idBase + ++idCounter;
          const timer = setTimeout(() => {
            pendingRange.delete(correlation);
            resolve({ resolved: false, keys: [], truncated: false, spanCount: 0 }); // degrade to single-select
          }, RANGE_TIMEOUT_MS);
          pendingRange.set(correlation, (result) => {
            clearTimeout(timer);
            resolve({
              resolved: result.resolved,
              keys: result.keys,
              truncated: result.truncated,
              spanCount: result.spanCount,
            });
          });
          send({ type: 'range', subId, correlation, anchorKey, targetKey });
        });
      },
      unsubscribe() {
        send({ type: 'unsubscribe', subId });
        channels.delete(subId);
        retainedSubs.delete(subId);
        appliedSeqOfSub.delete(subId);
      },
    };

    const dispatch = (message: SubMessage): void => {
      switch (message.kind) {
        case 'subscribed':
          appliedSeqOfSub.set(subId, message.seq); // this window's applied watermark (takeover)
          for (const cb of subscribedCbs) {
            cb({ schema: message.schema, totalRows: message.totalRows });
          }
          break;
        case 'resnapshot':
          for (const cb of resnapshotCbs) {
            cb();
          }
          break;
        case 'delta':
          appliedSeqOfSub.set(subId, message.seq); // this window's applied watermark (takeover)
          for (const cb of deltaCbs) {
            cb(message.delta);
          }
          break;
        case 'reject':
          for (const cb of rejectCbs) {
            cb({
              code: message.code,
              message: message.message,
              terminal: message.terminal,
              stale: message.stale,
            });
          }
          // Release the channel only when the reject tore the stream down; a non-terminal reject (a
          // rejected SUBSCRIBE_UPDATE, e.g. a bad filter) leaves the live subscription in place.
          if (message.terminal) {
            channels.delete(subId);
            retainedSubs.delete(subId); // a torn-down stream must not be replayed on takeover
            appliedSeqOfSub.delete(subId);
          }
          break;
        case 'tableStatus':
          setState({ health: message.status.state });
          break;
        case 'subState':
          // A received frame is what makes the data state KNOWN — the one transition out of
          // 'unknown', and the reason a reader may act on it (ADR-0035 slice 3b-i).
          setState({
            incomplete: message.incomplete,
            data: { kind: 'known', incomplete: message.incomplete, pending: message.pending },
          });
          break;
        default:
          break;
      }
    };

    channels.set(subId, { dispatch });
    retainedSubs.set(subId, { ...spec }); // effective spec; updates merge in for takeover replay
    send({ type: 'subscribe', subId, spec });
    return channel;
  };

  return {
    onStatus(cb) {
      statusListeners.add(cb);
      cb(current);
      return () => statusListeners.delete(cb);
    },
    status: () => current,
    onAuth(cb) {
      authListeners.add(cb);
      cb({ kind: 'auth', state: currentAuth });
      return () => authListeners.delete(cb);
    },
    authState: () => currentAuth,
    login,
    logout,
    getMetadata,
    onMetadataUpdate(cb) {
      metadataUpdateListeners.add(cb);
      return () => metadataUpdateListeners.delete(cb);
    },
    onNotification(cb) {
      notificationListeners.add(cb);
      // Replay the ring to the new subscriber, backfill-flagged: history to IT, however it arrived —
      // its store id-dedupes, its presenter/sounds skip the flag (no toast storm on a remount).
      for (const message of [...notificationReplay]) {
        cb({ ...message, backfill: true });
      }
      return () => notificationListeners.delete(cb);
    },
    onResourceChange(resource, cb) {
      let set = resourceChangeListeners.get(resource);
      if (set === undefined) {
        set = new Set();
        resourceChangeListeners.set(resource, set);
      }
      set.add(cb);
      return () => {
        const current = resourceChangeListeners.get(resource);
        if (current !== undefined) {
          current.delete(cb);
          if (current.size === 0) {
            resourceChangeListeners.delete(resource);
          }
        }
      };
    },
    workspaces,
    resources: resourceClient,
    linkBus: {
      join(panelId, channel) {
        // Mirror the worker, which treats join-to-none as leaving everything: an unlinked panel is
        // on no channel, so an untargeted broadcast never matches it in the dispatch above.
        if (channel === CHANNEL_NONE) {
          linkChannelsOf.delete(panelId);
        } else {
          const channels = linkChannelsOf.get(panelId) ?? new Set<ChannelId>();
          channels.add(channel);
          linkChannelsOf.set(panelId, channels);
        }
        send({ type: 'linkJoin', panelId, channel });
      },
      leave(panelId, channel) {
        if (channel === undefined) {
          linkChannelsOf.delete(panelId);
        } else {
          const channels = linkChannelsOf.get(panelId);
          channels?.delete(channel);
          if (channels?.size === 0) {
            linkChannelsOf.delete(panelId);
          }
        }
        send({ type: 'linkLeave', panelId, ...(channel !== undefined && { channel }) });
      },
      broadcast(panelId, channel, context, cause) {
        send({
          type: 'linkBroadcast',
          panelId,
          channel,
          context,
          cause: cause ?? `${panelId}:${String(++linkCauseCounter)}`,
        });
      },
      event(panelId, channel, context) {
        send({ type: 'linkEvent', panelId, channel, context });
      },
      onContext(panelId, cb) {
        // One listener per panel (one host owns a panel). Unsubscribe only removes our own cb, so a
        // re-registration by the same panel id isn't torn down by a stale unsubscribe.
        linkListeners.set(panelId, cb);
        return () => {
          if (linkListeners.get(panelId) === cb) {
            linkListeners.delete(panelId);
          }
        };
      },
    },
    windowId: () => effectiveWindowId,
    sendToWindow(targetWindowId, payload) {
      send({ type: 'windowSend', targetWindowId, payload });
    },
    broadcastToWindows(payload) {
      send({ type: 'windowBroadcast', payload });
    },
    onWindowMessage(cb) {
      windowMessageListeners.add(cb);
      return () => windowMessageListeners.delete(cb);
    },
    onBeforeClose(cb) {
      beforeCloseCbs.add(cb);
      return () => beforeCloseCbs.delete(cb);
    },
    subscribe,
    actionParams(request) {
      return new Promise<ActionParamsResult>((resolve) => {
        // STATE first, then the capability — and the order is the whole rule.
        //
        // `ConnStatus.capabilities` is ABSENT while connecting or disconnected, not empty, so a
        // capability-only gate answers `unsupported` to every request made offline. That is the exact
        // confusion §7 forbids: `unsupported` means "this deployment does not have the feature", and
        // a surface that hears it falls back to the values the DOCUMENT declares — which the ADR
        // says must be server-entitlement-filtered. A network blip would silently downgrade the
        // control instead of failing it closed.
        //
        // It also made the worker's own ACTION_PARAMS_DISCONNECTED path unreachable through this
        // API: the gate short-circuited before anything was sent.
        if (current.state !== 'connected') {
          resolve({
            kind: 'error',
            code: 'ACTION_PARAMS_DISCONNECTED',
            message: 'not connected',
          });
          return;
        }
        // The one place §7 says fail-closed does NOT apply: a server that never advertised this is a
        // deployment fact, so the caller falls back to what the document declares.
        if (!current.capabilities?.includes('action-params')) {
          resolve({ kind: 'unsupported' });
          return;
        }
        const correlation = idBase + ++idCounter;
        // The ONE deadline: what this caller waits for, and what the server is told it waits for. Two
        // numbers derived separately would drift, and the drift is invisible — the server would keep
        // running a plugin for a form that closed, or give up while the caller was still waiting.
        // TRUNCATED, because this number is also written to a wire `uint32` and protobuf-es throws on
        // a non-integer. `timeoutMs` is a public parameter on this client, not only a metadata-derived
        // one: a fractional value would throw during frame encoding, so the request would never leave
        // and the window would wait out its whole timer for a reply that was never sent. A NaN is
        // worse — the timer fires at 0 AND the encode throws — so it is floored to the minimum here.
        const requested = Math.trunc(request.timeoutMs ?? 0);
        const deadlineMs = Math.min(
          Math.max(Number.isFinite(requested) ? requested : 0, ACTION_PARAMS_TIMEOUT_MS),
          ACTION_PARAMS_MAX_TIMEOUT_MS
        );
        const timer = setTimeout(() => {
          pendingActionParams.delete(correlation);
          resolve({
            kind: 'error',
            code: 'ACTION_PARAMS_TIMEOUT',
            message: 'the server did not answer in time',
          });
        }, deadlineMs);
        pendingActionParams.set(correlation, (reply) => {
          clearTimeout(timer);
          if (reply.outcome === 'unsupported') {
            resolve({ kind: 'unsupported' });
          } else if (reply.outcome === 'error') {
            resolve({ kind: 'error', code: reply.code, message: reply.message });
          } else {
            resolve({ kind: 'ok', defaults: reply.defaults, options: reply.options });
          }
        });
        send({
          type: 'actionParams',
          correlation,
          action: request.action,
          tableRef: request.tableRef,
          selectionKeys: request.selectionKeys,
          metadataVersion: request.metadataVersion,
          metadataEtag: request.metadataEtag,
          deadlineMs,
        });
      });
    },
    submitCommand(correlation, commandId, params, timeoutMs, groupId) {
      liveCommands.add(correlation); // retained until its terminal (takeover unknown-outcome)
      send({ type: 'command', correlation, commandId, params, timeoutMs, groupId });
    },
    onCommandEvent(cb) {
      commandListeners.add(cb);
      return () => commandListeners.delete(cb);
    },
    releaseCommand(correlation) {
      liveCommands.delete(correlation); // the tracker gave up — no takeover synthesis either
      send({ type: 'commandRelease', correlation });
    },
    recordAction(action, opts) {
      send({
        type: 'actionLog',
        events: [
          {
            tsMicros: Date.now() * 1000,
            windowId: opts?.windowId ?? '',
            panelId: opts?.panelId ?? '',
            action,
            detail: opts?.detail ? JSON.stringify(opts.detail) : '',
          },
        ],
      });
    },
    recordMetric(name, value, tags) {
      send({
        type: 'clientMetrics',
        samples: [{ name, value, tsMicros: Date.now() * 1000, ...(tags ? { tags } : {}) }],
      });
    },
  };
}
