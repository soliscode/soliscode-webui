/** Connection status fanned from the worker to every window. */
export interface ConnStatus {
  state: 'connecting' | 'connected' | 'disconnected';
  sessionId?: string;
  /**
   * On a `connected` after a reconnect: true when the server honoured resume (RESUMED — streams
   * replayed continuously), false on a fresh WELCOME (resume not honoured — streams re-subscribed).
   * Undefined on the first connect / connecting / disconnected.
   */
  resumed?: boolean;
  /**
   * Optional server capabilities from the WELCOME frame (SWP 1.12+) — feature flags a window uses to
   * gate optional behaviour (e.g. `'locate'` enables off-window type-ahead via a LOCATE query). Absent
   * on `connecting` / `disconnected` and from a pre-1.12 server; a window treats an unknown flag as off.
   */
  capabilities?: string[];
  /**
   * Why the connection is not up, from the attempt that failed (#319; connection.md §Failure
   * modes). Carried on `disconnected` and on each retry's `connecting` until a WELCOME or RESUMED,
   * or a logout, clears it. For display only: a status cannot say whether its failure is new (it is
   * carried on every retry and replayed to a window that attaches), so nothing should act on it.
   */
  failure?: ConnFailure;
}

/** A connection attempt that failed, and why (#319). */
export interface ConnFailure {
  /**
   * `refused`: the server refused this client's protocol major (doc 08 §Versioning).
   * `unreachable`: the socket failed without ever opening (no server, a proxy, or the CSP).
   */
  kind: 'refused' | 'unreachable';
  /** Names what was refused (both versions) or the URL that never opened, for the person reading it. */
  message: string;
}

/**
 * Authentication state fanned from the worker to every window (doc 09). Tokens themselves never
 * cross this boundary — only the coarse state a window needs to drive login/logout UX.
 */
export type AuthState = 'unauthenticated' | 'authenticating' | 'authenticated' | 'expired';

/** Auth fan-out message; carries the `kind` discriminator so windows tell it from status/subs. */
export interface AuthMessage {
  kind: 'auth';
  state: AuthState;
  /** Present on a failed exchange/refresh, for surfacing in the login UI. */
  error?: string;
}

export const DEFAULT_HEARTBEAT_MS = 5000;

/** One sort column for a subscription (client form; dir maps to the SWP SortDir enum). */
export interface SortSpec {
  column: string;
  dir: 'asc' | 'desc';
}

/** What a panel asks to subscribe to (the connection allocates the sub_id). */
export interface SubscribeSpec {
  tableRef: string;
  sort?: SortSpec[];
  first?: number;
  last?: number;
  cadenceMs?: number;
  /**
   * Server-evaluated membership filter (tables.md T8) — the structured user filter serialized to the
   * wire JSON string (`{"all":[{col,op,values}]}`); empty/absent ⇒ no filter. The worker keeps this
   * current for re-subscribe.
   */
  filter?: string;
  /**
   * Tree (hierarchical) view: the self-referencing parent-key column. Present ⇒ the server flattens
   * the table over this relation (view-engine.md §Tree views); absent ⇒ a flat view. Set once at
   * SUBSCRIBE — a SUBSCRIBE_UPDATE changes only sort + the expand set, never the tree structure.
   */
  hierarchyParentKey?: string;
  /** Initially-expanded row keys for a tree view; the worker keeps this current for re-subscribe. */
  hierarchyExpand?: string[];
  /**
   * The SCOPE this subscription is for (SWP 1.18, ADR-0035): the params that say WHICH DATA EXISTS,
   * keyed by the table's declared param `id`.
   *
   * Different in kind from {@link filter}, which narrows data that already does — a source MUST
   * honour params and may ignore a filter. Sent only when the server advertised `table-params`:
   * proto3 discards an unknown field, so sending them to a server that predates 1.18 would be served
   * the table UNSCOPED rather than rejected.
   *
   * Set once at SUBSCRIBE. A re-scope is a fresh SUBSCRIBE, never a SUBSCRIBE_UPDATE.
   */
  params?: Readonly<Record<string, string | number>>;
}

/** A decoded scalar field value (the worker maps an SWP FieldValue → a plain JS value). */
export type FieldVal = string | number | boolean | Uint8Array;

/** A decoded row: its position index, stable key, and column values. */
export interface DecodedRow {
  index: number;
  key: string;
  fields: Record<string, FieldVal>;
}

/** A decoded conflated batch (the window thread never touches protobuf). */
export interface DecodedDelta {
  upserts: DecodedRow[];
  patches: DecodedRow[];
  deletes: { index: number; key: string }[];
  moves: { fromIndex: number; toIndex: number; key: string }[];
  totalRows: number;
}

export interface DecodedColumn {
  id: string;
  type: number;
}

/**
 * The wire column-type code for `timestamp` (protocol `ColumnType.TIMESTAMP` — epoch MICROS in
 * FieldValues). Re-exported here so schema consumers above the connection (e.g. the chart's
 * time-axis unit resolution, #111) need no protocol dependency.
 */
export const TIMESTAMP_COLUMN_TYPE = 6;

/**
 * The wire column-type code for `decimal` (protocol `ColumnType.DECIMAL` — a numeric STRING in
 * FieldValues). The heatmap merges a decimal category by exact value (heatmap.md T31, #126).
 */
export const DECIMAL_COLUMN_TYPE = 4;

/**
 * The wire column-type code for `int64` (protocol `ColumnType.INT64`, decoded through `Number()`, so
 * exact only within 2^53). The heatmap refuses to draw an int64 category it cannot tell apart (#126).
 */
export const INT64_COLUMN_TYPE = 2;

/** Source health for a subscription's table. */
export interface SubStatus {
  state: 'live' | 'stale' | 'error';
  detail?: string;
}

/**
 * Everything a view needs to say what one subscription is showing right now (ADR-0035 §4).
 *
 * Two wire frames, one object. `TABLE_STATUS` is the SOURCE's health, shared by every subscription on
 * that table; `SUB_STATE` is this subscription's own data state. They are produced by different
 * parties on the server, which is why they are separate frames — and they are rendered together,
 * which is why they are one object here. Two callbacks would be two things for a view to forget, and
 * this signal has already been forgotten once at each end.
 *
 * Always current, never an event: a view that mounts after the frames arrived is handed the values
 * that hold, which is exactly what a per-frame callback cannot do.
 *
 * Both fields are states that HOLD. A `refreshing` flag was built here and removed: on a cadence it
 * flips twice a tick, and chrome that appears and disappears reflows the grid under the pointer.
 */
export interface SubscriptionState {
  /** Source health for the table behind this subscription. */
  health: 'live' | 'stale' | 'error';
  /**
   * These rows are a PREFIX of the scope: the last materialisation was truncated.
   *
   * A property of what is on screen rather than a moment, and not staleness: the source is working
   * exactly as it was asked to.
   *
   * Convenience: `data.kind === 'known' && data.incomplete`. Kept because every existing reader
   * wants exactly that and should not have to narrow a union to ask it — and because `false` is the
   * right answer for a reader that only renders a badge. A reader that must DECIDE something from
   * the absence of rows has to look at {@link SubscriptionState.data} instead.
   */
  incomplete: boolean;
  /**
   * What the server has actually SAID about these rows (ADR-0035 slice 3b-i).
   *
   * A discriminated value and not a pair of booleans with a flag beside them, because
   * `onState` replays the current value to every new subscriber the moment it subscribes — before
   * any server frame — so a reader that "resolves on the first state it is given" would otherwise
   * resolve on a local default the server never sent. `unknown` is the state of a subscription
   * nothing has been said about, and only a received `SUB_STATE` frame leaves it.
   *
   * `pending` means the subscription LACKS THE AUTHORITY to treat zero rows as final: some scope it
   * reads is unread, released, on an unresolvable route, or on a table the server cannot classify.
   * It is independent of `incomplete` — a truncated prefix beside an input that has not spoken is
   * both — and it is the difference between "this record does not exist" and "nobody has looked
   * yet", which is the ambiguity this field exists to remove.
   */
  data: { kind: 'unknown' } | { kind: 'known'; incomplete: boolean; pending: boolean };
}

/**
 * Whether the server promised the cold-paint contract of ADR-0035 slice 3b-i.
 *
 * THREE answers, not two, and the third is the one that matters. Capabilities are absent while the
 * connection is still coming up, not only when the server is old — a trap this client has already
 * documented once, beside `table-params`. A reader that treats "absent" as "unsupported" takes the
 * legacy path against a capable server and renders "no such record" during exactly the cold paint
 * this contract exists to fix.
 *
 * The capability names the whole contract, not a field: the widened `SUB_STATE`, the forced greeting
 * after `SUBSCRIBED`, and the unconditional first data-state re-assert on resume.
 */
export function coldPaintSupport(status: ConnStatus): 'yes' | 'no' | 'unknown' {
  if (status.state !== 'connected') {
    return 'unknown';
  }
  return status.capabilities?.includes('sub-state-pending') ? 'yes' : 'no';
}

/**
 * What became of one manual refresh (ADR-0035 slice 4d). Every value is terminal — a control that
 * asked always gets an answer, which is what lets it stop on an EVENT rather than a timer.
 */
export type RefreshResult =
  | 'applied'
  | 'rateLimited'
  | 'notRefreshable'
  /** The table IS re-readable; this subscription's first read has not landed yet. */
  | 'notReady'
  | 'unknownSubscription'
  | 'sourceFailed'
  | 'cancelled';

/** What a subscription shows before anything has been said about it. */
export const INITIAL_SUBSCRIPTION_STATE: SubscriptionState = {
  health: 'live',
  incomplete: false,
  // UNKNOWN, and not a default-valued `known`. `health` may default — it is a fact about a table
  // and 'live' is what a client renders until told otherwise — but the data state is a fact about
  // THESE rows, and claiming the server said something about them before it has is the whole bug
  // slice 3b-i exists to remove.
  data: { kind: 'unknown' },
};

/** One captured user action (doc 10 §User-action audit). `tsMicros` is epoch microseconds. */
export interface ActionLogEntry {
  tsMicros: number;
  windowId: string;
  panelId: string;
  action: string;
  /** Action context as a JSON object string; sensitive values are redacted at capture (doc 09). */
  detail: string;
}

/** One client telemetry sample (doc 10 §Client). `tsMicros` is epoch microseconds. */
export interface ClientMetricEntry {
  name: string;
  value: number;
  tsMicros: number;
  tags?: Record<string, string>;
}

/** Messages a window port sends to the worker. */
export type PortRequest =
  // Note: OIDC endpoints are NOT sent here — the worker takes them from its own build-time options
  // so window/XSS code can't redirect the token exchange (see ConnectionWorkerOptions).
  // `windowId` is this window's stable per-load identity (ADR-0016, issue #58): the worker binds it to the
  // connecting port so panel-linking members are keyed by (windowId, panelId) — two windows opening the same
  // panel id are distinct members, not a last-writer-wins collision. Optional for old-client/new-worker skew.
  | { type: 'start'; url: string; devToken?: string; windowId?: string; clientApp?: string }
  | { type: 'authExchange'; code: string; verifier: string }
  | { type: 'logout' }
  // `reattach` marks a takeover session-replay subscribe (ADR-0005 fallback; connection.md
  // §Takeover re-attach): the client re-supplies a subscription the OLD leader held. The new host
  // binds routing without a wire frame when the sub resumed CONTINUOUS inside the re-attach
  // window; otherwise (GAP / unknown / late) it re-subscribes with the resnapshot flow.
  // `lastSeq` rides only with `reattach`: the highest stream seq this window APPLIED — merged
  // into the successor's watermarks BEFORE its HELLO so resume never re-delivers applied frames.
  | { type: 'subscribe'; subId: number; spec: SubscribeSpec; reattach?: boolean; lastSeq?: bigint }
  // A full-state SUBSCRIBE_UPDATE (doc 08 T19). Any dimension may be omitted; the worker fills the
  // missing ones from the remembered spec so the wire frame always carries the complete sort + filter +
  // expand.
  | {
      type: 'subscribeUpdate';
      subId: number;
      sort?: SortSpec[];
      expandedKeys?: string[];
      filter?: string;
    }
  | { type: 'viewport'; subId: number; first: number; last: number }
  // A LOCATE prefix query (#53, SWP 1.12): find the first row whose primary-sort-column value
  // case-sensitively starts with `prefix`, in the server's full sorted order, for off-window type-ahead.
  // The worker routes the correlated LOCATED reply back by `correlation`. Answerable only when the server
  // advertised the `'locate'` capability and the column is the string primary sort column (else found=false).
  | {
      type: 'locate';
      subId: number;
      correlation: number;
      column: string;
      prefix: string;
      fromIndex: number;
      forward: boolean;
    }
  // Re-read this subscription's scope from its source, now (ADR-0035 slice 4d). Carries nothing but
  // the subscription: the scope comes from the server's own accepted-subscription map, never from
  // here, so a caller cannot refresh a scope it never opened.
  | { type: 'refresh'; subId: number; correlation: number }
  // An ACTION_PARAMS_GET request (ADR-0029 §7, SWP 1.16): what should this action's parameters default
  // to, and what may they be set to? Rides control sub 0 — it names a table and a selection rather than
  // addressing a live subscription. Answerable only when the server advertised `'action-params'`; the
  // worker routes the correlated ACTION_PARAMS reply back by `correlation`.
  | {
      type: 'actionParams';
      correlation: number;
      action: string;
      tableRef: string;
      selectionKeys: string[];
      metadataVersion: string;
      metadataEtag: string;
      /** How long the WINDOW will wait, ms (SWP 1.17). Rides to the server so it does not run a
       *  servicer for a caller that has already given up. */
      deadlineMs: number;
    }
  // A RANGE key-set query (#53 slice 2, SWP 1.14): the row keys of the selection span between two anchor
  // keys, in the server's full sorted order, for a Shift range whose anchor scrolled out of the loaded
  // window. The worker routes the correlated RANGED reply back by `correlation`. Answerable only when the
  // server advertised the `'range'` capability (else resolved=false).
  | {
      type: 'range';
      subId: number;
      correlation: number;
      anchorKey: string;
      targetKey: string;
    }
  | { type: 'unsubscribe'; subId: number }
  // Client telemetry/audit (doc 10): windows post semantic actions + metric samples; the worker
  // accumulates them in bounded ring buffers and flushes each to one ACTION_LOG / CLIENT_METRICS frame
  // at ≤ 1 Hz (lowest-priority lane). Detail carries NO sensitive values (redacted at capture, doc 09).
  | { type: 'actionLog'; events: ActionLogEntry[] }
  | { type: 'clientMetrics'; samples: ClientMetricEntry[] }
  // Diagnostic: drop the current socket to exercise reconnect + resume (a connection self-test; the
  // server keeps the resumable session, so data resumes rather than re-snapshots).
  | { type: 'forceReconnect' }
  | { type: 'metadataGet'; correlation: number; appId: string; etag: string }
  // Submit a command; the worker routes ACK + the single terminal back by `correlation`. The semantic
  // timeout lives in the tracker — `commandRelease` drops the worker route when that deadline fires so a
  // late server reply is ignored (and the worker map never lingers). Commands never auto-retry.
  | {
      type: 'command';
      correlation: number;
      commandId: string;
      params: Record<string, CommandValue>;
      /** The command's metadata deadline; the worker's route-cleanup backstop is set beyond it. */
      timeoutMs?: number;
      /** Bulk fan-out correlation (#67): the id shared by the N per-row submissions of one user action,
       *  carried on the COMMAND frame for the server audit trail. Blank/absent ⇒ ungrouped. */
      groupId?: string;
    }
  | { type: 'commandRelease'; correlation: number }
  | {
      type: 'wsRequest';
      correlation: number;
      op: WsOp;
      resource: string;
      id: string;
      name: string;
      document: string;
    }
  // Panel linking (ADR-0016/ADR-0031, client-only — no SWP frame): join/leave a context channel and
  // broadcast FDC3-style Context Data. The worker hosts the channel registry + per-type retention and
  // fans out over the existing cross-window port set (panel-linking.md). No correlation: linkJoin
  // replays retained context as `linkContext` pushes; broadcasts fan out as `linkContext` pushes.
  | { type: 'linkJoin'; panelId: string; channel: ChannelId }
  // `channel` omitted means leave EVERY channel (the panel is going away); naming one leaves just
  // that membership, which is what a panel following several sources needs (ADR-0031).
  | { type: 'linkLeave'; panelId: string; channel?: ChannelId }
  // `channel` is the emitter's, supplied by the window rather than inferred from its memberships:
  // from ADR-0031 a panel broadcasts on its OWN channel, which it is not a member of.
  | { type: 'linkBroadcast'; panelId: string; channel: ChannelId; context: Context; cause: string }
  // A panel EVENT (ADR-0032): the non-retained, non-de-duped class. Carries no `cause` — an event is
  // never a replay and has no other cause to carry. Client-only, like its siblings: no SWP frame, so
  // no protocol version moves.
  | { type: 'linkEvent'; panelId: string; channel: ChannelId; context: Context }
  // The window is going away (`pagehide`): drop all of this port's link members so a closed/reloaded window
  // does not leave stale (windowId, panelId) entries fanning to a dead port (issue #58). Best-effort — a
  // crash skips it; a future heartbeat would reap those. Sent before unload while the port can still post.
  | { type: 'portClosing' }
  // End-of-replay marker (ADR-0005 takeover): the client sends this after its `hostChanged`
  // session replay (start → subscribes → linkJoins), so the successor's re-attach barrier counts
  // a window complete only once its WHOLE replay arrived — the `start` alone is not enough over
  // an async channel (Codex !280). The host itself ignores it.
  | { type: 'reattachDone' }
  // Point-to-point cross-window message (layout-manager.md §Cross-window move v1): routed by the
  // host's reverse windowId→port index to the target window's port, payload OPAQUE to the host
  // (client-only, no SWP frame — like the link bus). An unknown target is a silent drop (the
  // sender's own timeout is the failure signal). Carries the panel-adoption handshake now; window
  // registry sync rides it later (#34).
  | { type: 'windowSend'; targetWindowId: string; payload: unknown }
  // The broadcast sibling (layout-manager.md §Multi-window v2): delivered to every OTHER window
  // as a windowMessage. Same opacity rules; carries the window-registry fragments (#34).
  | { type: 'windowBroadcast'; payload: unknown };

/** A panel-linking channel id: the unlinked sentinel `'none'` or a framework palette colour. */
export type ChannelId = string;

/**
 * FDC3 Context Data: a typed object with a `type` discriminator (`fdc3.instrument` | `fdc3.timeRange`
 * | `org.soliscode.*`) and type-specific fields. Structured-clone-safe (it crosses the worker boundary
 * via `postMessage`).
 */
export interface Context {
  type: string;
  id?: Record<string, string>;
  name?: string;
  [field: string]: unknown;
}

/**
 * Worker→window push: a context delivered on a link channel. A **broadcast** carries `origin` (the
 * emitting panel) + `originWindow` (its window) — the recipient window excludes only its OWN panel that
 * emitted it, so a same-id panel in another window still receives it (issue #58); it carries no `target`.
 * A **replay-on-join** carries `target` (the joining panel, the only recipient) with empty origin fields.
 * `originWindow` is optional for new-client/old-worker skew: absent → fall back to origin-by-panelId only.
 */
/**
 * The connection host changed underneath this window (ADR-0005 leader-fallback takeover; the
 * SharedWorker path never sends it). The client replays its retained session — `start`, every
 * live subscription as `subscribe{reattach}` with its EFFECTIVE spec, link joins — and fails its
 * in-flight correlated requests fast (the dead leader cannot run its own failure paths).
 */
export interface HostChangedMessage {
  kind: 'hostChanged';
}

/** A `windowSend` delivered to its target window (layout-manager.md §Cross-window move v1). */
export interface WindowMessage {
  kind: 'windowMessage';
  fromWindowId: string;
  payload: unknown;
}

/**
 * The host's confirmation of the identity it actually BOUND for this window after `start` — under
 * first-claim-wins a requested id already live on another port degrades to a synthetic fallback,
 * and the client must expose (and self-identify by) the EFFECTIVE id, not the requested one
 * (Codex !283). Sent once per `start` (including a takeover replay's).
 */
export interface WindowBoundMessage {
  kind: 'windowBound';
  windowId: string;
}

export interface LinkContextMessage {
  kind: 'linkContext';
  channel: ChannelId;
  contextType: string;
  context: Context;
  cause: string;
  origin: string;
  originWindow?: string;
  target?: string;
}

/**
 * A typed command parameter / result value (forms.md). Unlike the lossy {@link FieldVal} used for grid
 * cells, this preserves the carrier so the wire encoding is exact — decimal stays a string (never IEEE
 * float) and int64/timestamp stay {@code bigint}. All variants are structured-clone-safe (they cross the
 * worker boundary via {@code postMessage}).
 */
export type CommandValue =
  | { t: 'string'; v: string }
  | { t: 'int64'; v: bigint }
  | { t: 'float64'; v: number }
  | { t: 'decimal'; v: string }
  | { t: 'bool'; v: boolean }
  | { t: 'timestamp'; v: bigint }
  | { t: 'enum'; v: string }
  | { t: 'bytes'; v: Uint8Array }
  // A list (1.11, #67) — the wire carrier for a `list` command param. Each element is itself a
  // CommandValue (an array is structured-clone-safe). Command-param validation enforces a homogeneous
  // list of scalars; the carrier itself does not.
  | { t: 'list'; v: CommandValue[] };

/** One per-field validation error from a COMMAND_REJECT. */
export interface CommandFieldErrorData {
  field: string;
  message: string;
}

/**
 * A command lifecycle event the worker posts back to the owning window, matched by the window's
 * {@code correlation}. A command yields an optional {@code commandAck} then exactly one terminal
 * ({@code commandResult} | {@code commandReject} | {@code commandTimeout} | {@code commandDisconnected}).
 * {@code commandDisconnected} is synthesized by the worker when the socket drops with the command still
 * in flight — the tracker treats it as an unknown outcome (no auto-retry, R12).
 */
export type CommandMessage =
  | { kind: 'commandAck'; correlation: number; serverTsMicros: bigint }
  | { kind: 'commandResult'; correlation: number; payload: Record<string, CommandValue> }
  | {
      kind: 'commandReject';
      correlation: number;
      code: string;
      message: string;
      fieldErrors: CommandFieldErrorData[];
    }
  | { kind: 'commandTimeout'; correlation: number; timeoutMs: bigint }
  | { kind: 'commandDisconnected'; correlation: number };

/** The owner-scoped resource operations (WS_*). */
export type WsOp = 'get' | 'put' | 'list' | 'delete';

/** One stored owner-scoped resource (decoded from a WS_RESULT entry; doc 08 §workspace). */
export interface WsEntryData {
  id: string;
  name: string;
  /** The resource JSON document; empty in a list entry (fetched per-resource via `op: 'get'`). */
  document: string;
  revision: number;
  modifiedMs: number;
}

/**
 * Worker→window: a metadata request will get no reply, because the connection attempt it waited for
 * was refused (#319). Sent only by the worker, which alone knows which attempt a request waited for.
 */
export interface MetadataFailedMessage {
  kind: 'metadataFailed';
  correlation: number;
  message: string;
}

/** Worker→window reply to a metadataGet (matched by correlation); the Application Definition JSON. */
export interface MetadataMessage {
  kind: 'metadata';
  correlation: number;
  appId: string;
  version: string;
  etag: string;
  notModified: boolean;
  definition: string;
}

/**
 * Worker→window reply to an `actionParams` request (matched by correlation, ADR-0029 §7).
 *
 * Three outcomes, deliberately distinct, because the surface treats them differently: `unsupported`
 * means the server never advertised the capability, and the control falls back to what the document
 * declares — inert, not broken. `error` is fail-closed: the request was serviced and refused, or it
 * timed out. Collapsing the two would make a deployment fact look like a failure and brick every
 * action that declares `optionsFromServer`.
 */
export interface ActionParamsMessage {
  kind: 'actionParams';
  correlation: number;
  outcome: 'ok' | 'error' | 'unsupported';
  /**
   * param id → its default, as a typed {@link CommandValue}. Empty unless `outcome` is `ok`.
   *
   * The COMMAND carrier, not the row-cell one: a default is about to be submitted as a command
   * param, so it must survive the trip with its type — an int64 as a string, a list as a list.
   */
  defaults: Record<string, CommandValue>;
  /** param id → the values it may take. An EMPTY list is a valid answer: "no choices in this context". */
  options: Record<string, string[]>;
  /** A stable code + message when `outcome` is `error`; empty otherwise. */
  code: string;
  message: string;
}

/**
 * Worker→window reply to a `locate` (matched by correlation, #53): the located row's absolute sorted-order
 * `index` + stable `key`, or `found = false` when the query was unanswerable (non-string / non-primary-sort
 * column, tree view, over-long prefix) or matched no row — the window then keeps its loaded-window scan.
 * `index`/`key` are zeroed when not found.
 */
export interface LocatedMessage {
  kind: 'located';
  correlation: number;
  found: boolean;
  index: number;
  key: string;
}

/**
 * Worker→window reply to a `range` (matched by correlation, #53 slice 2): the row `keys` of the selection
 * span between the two anchors, in sorted order. `resolved = false` when an anchor key is no longer in the
 * view (the window single-selects the target); `truncated = true` when the span exceeds the server bound —
 * `keys` is empty and `spanCount` (the full size) drives a notice, so a too-large range is never silently
 * partial-selected.
 */
export interface RangedMessage {
  kind: 'ranged';
  correlation: number;
  resolved: boolean;
  keys: string[];
  truncated: boolean;
  spanCount: number;
}

/** Worker→window reply to a wsRequest (matched by correlation); the affected/listed resources. */
export interface WsResultMessage {
  kind: 'wsResult';
  correlation: number;
  resource: string;
  entries: WsEntryData[];
}

/**
 * Worker→window terminal FAILURE of a wsRequest (matched by correlation, #96): a correlated server ERROR
 * frame, or an in-flight/queued request abandoned by a disconnect or session expiry. Rejects the pending
 * promise instead of leaving it to time out. `code` is the protocol ErrorCode as a plain number (this
 * module imports no protocol types); `message` is the server/worker diagnostic.
 */
export interface WsErrorMessage {
  kind: 'wsError';
  correlation: number;
  code: number;
  message: string;
}

/** Worker→window push: the app's active metadata version changed (live adoption; doc 08). */
export interface MetadataUpdateMessage {
  kind: 'metadataUpdate';
  appId: string;
  version: string;
  etag: string;
}

/**
 * Worker→window push: another window's committed WS_* resource write for a live-synced kind (settings.md
 * T10; issue #99). Fanned to every OTHER window (origin-excluded — the writer already applied it
 * optimistically) only on a CONFIRMED WS_RESULT, and only for kinds on the worker's syncable allow-list.
 * `document` is the server-returned document (a `put`) or `''` (a `delete`, an authoritative empty). No
 * SWP frame — same worker-fanned cross-window path as {@link LinkContextMessage}.
 */
export interface ResourceChangedMessage {
  kind: 'resourceChanged';
  resource: string;
  id: string;
  document: string;
}

export type NotificationSeverity = 'info' | 'success' | 'warning' | 'error' | 'critical';

/** A row action on a notification (notification-center.md); MVP types: 'open-view' | 'ack'. */
export interface NotificationActionData {
  type: string;
  label: string;
  target: string;
}

/**
 * Worker→window push: a server-originated NOTIFICATION (notification-service.md), fanned to every
 * window; the store dedupes by {@code id}. {@code ts} is epoch millis (decoded from the wire's micros).
 * {@code backfill} marks history healed via NOTIFICATIONS_GET or replayed from the worker's session
 * backlog (doc 08 §Notification recovery, #51): panel-only — no toast, no sound, ts-ordered merge.
 */
export interface NotificationMessage {
  kind: 'notification';
  id: string;
  severity: NotificationSeverity;
  title: string;
  body: string;
  eventClass: string;
  actions: NotificationActionData[];
  ts: number;
  backfill?: boolean;
}

/**
 * Subscription-scoped messages the worker posts back to the owning port. Connection status stays a
 * bare {@link ConnStatus}; these carry a `kind` discriminator so the window can tell them apart.
 */
export type SubMessage =
  // `seq` on `subscribed`/`delta` is the frame's stream sequence: the client retains the highest
  // it has APPLIED per sub and hands it back on a takeover re-attach (`subscribe.lastSeq`), so a
  // successor's HELLO acks exactly what the windows consumed — a stale cached watermark cannot
  // make the server re-deliver frames the UI already applied (ADR-0005; Codex !280).
  | { kind: 'subscribed'; subId: number; schema: DecodedColumn[]; totalRows: number; seq: bigint }
  // The worker is re-SUBSCRIBING this stream after a gap (RESUMED{GAP}) or a non-resumed reconnect — a
  // re-snapshot is incoming. The window arms its store for an atomic epoch swap (keep stale rows shown);
  // the swap commits on the following `subscribed` echo. Purely internal (not an SWP wire frame).
  | { kind: 'resnapshot'; subId: number }
  | { kind: 'delta'; subId: number; delta: DecodedDelta; seq: bigint }
  // `terminal` is false for a reject that arrives AFTER the stream was confirmed (a SUBSCRIBE_UPDATE
  // reject, e.g. INVALID_FILTER): the subscription stays live and the panel reverts the change, rather
  // than tearing the stream down. A reject before SUBSCRIBED (unknown table, bad initial filter) is
  // terminal.
  // `stale` marks the STALE reject (the table's output schema changed under us, #45) — always terminal;
  // the window remounts + re-subscribes to the new schema rather than surfacing the rejection text.
  | {
      kind: 'reject';
      subId: number;
      code: number;
      message: string;
      terminal: boolean;
      stale: boolean;
    }
  | { kind: 'tableStatus'; subId: number; status: SubStatus }
  | { kind: 'subState'; subId: number; incomplete: boolean; pending: boolean };

/** The worker's answer to one `refresh` port request. */
export interface RefreshedMessage {
  kind: 'refreshed';
  correlation: number;
  outcome: RefreshResult;
}
