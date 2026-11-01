/**
 * SharedWorker connection core (doc 14 tasks 3 + 7 + 9). Owns a single WebSocket shared across all
 * windows: completes the SWP handshake (HELLO ⇒ WELCOME), runs PING heartbeats, fans connection
 * status to every window port, and routes subscription traffic — SUBSCRIBE/VIEWPORT/UNSUBSCRIBE
 * out, SUBSCRIBED/DELTA/SUBSCRIBE_REJECT/TABLE_STATUS decoded and posted back to the owning port.
 * Protobuf decode runs only here, never on a window main thread (L3).
 *
 * It is also the OIDC token custodian (doc 09): the access/refresh tokens live ONLY here, never in
 * window code or `localStorage`. A window hands over a one-time `{code, verifier}` after the IdP
 * redirect; the worker performs the code-for-token exchange, sends the access token in HELLO,
 * refreshes ahead of expiry (TOKEN_REFRESH), and clears tokens + sends BYE on logout. Windows learn
 * only the coarse {@link AuthState}. Hosted by a per-app SharedWorker entry calling
 * `runConnectionWorker(self)`.
 */
import { create } from '@bufbuild/protobuf';
import {
  ActionEventSchema,
  ActionLogSchema,
  ByeSchema,
  ClientMetricSampleSchema,
  ClientMetricsSchema,
  CommandSchema,
  decodeProto,
  encodeProto,
  ErrorCode,
  FieldValueSchema,
  HelloSchema,
  ListValueSchema,
  ActionParamsGetSchema,
  LocateSchema,
  Locate_PrefixSchema,
  MetadataGetSchema,
  MsgType,
  NotificationsGetSchema,
  PingSchema,
  PROTOCOL_VERSION,
  PROTOCOL_VERSION_MAJOR,
  PROTOCOL_VERSION_MINOR,
  RangeSchema,
  ResumeVerdict,
  Severity,
  SortDir,
  SubscribeSchema,
  SubscribeUpdateSchema,
  TableHealth,
  TokenRefreshSchema,
  UnsubscribeSchema,
  ViewportUpdateSchema,
  WsDeleteSchema,
  WsGetSchema,
  WsListSchema,
  WsPutSchema,
  type CommandAck,
  type CommandReject,
  type CommandResult,
  type CommandTimeout,
  type Delta,
  type Error as SwpError,
  type FieldValue,
  type ActionParams,
  type Located,
  type Metadata,
  type MetadataUpdate,
  type Notification,
  type Notifications,
  type Ranged,
  type Resumed,
  type Row,
  type SubscribeReject,
  SubscribeRejectCode,
  type Subscribed,
  RefreshOutcome,
  RefreshSchema,
  type Refreshed,
  type SubState,
  type TableStatus,
  type Welcome,
  type WsResult,
} from '@soliscode/protocol';

import { exchangeCode, refreshTokens, type OidcConfig, type TokenSet } from './auth.js';
import { CLIENT_VERSION } from './client-version.js';
import { type HostConnectEvent, type HostPort, type HostScope } from './host-port.js';
import { LinkBusCore } from './link-bus.js';
import {
  DEFAULT_HEARTBEAT_MS,
  type ActionLogEntry,
  type AuthMessage,
  type AuthState,
  type ClientMetricEntry,
  type CommandValue,
  type ConnFailure,
  type ConnStatus,
  type MetadataFailedMessage,
  type DecodedColumn,
  type DecodedDelta,
  type DecodedRow,
  type FieldVal,
  type NotificationMessage,
  type NotificationSeverity,
  type PortRequest,
  type ResourceChangedMessage,
  type SubMessage,
  type SubscribeSpec,
  type RefreshResult,
  type SubStatus,
  type WsOp,
} from './status.js';

/** Refresh this many ms before the access token actually expires, to ride out clock skew + RTT. */
const REFRESH_SKEW_MS = 30_000;
/** Reconnect backoff: 250ms, 500, 1000, … capped at 5s (doc 08 §resume; kill-and-resume < 1s, L9). */
const RECONNECT_BASE_MS = 250;
const RECONNECT_MAX_MS = 5_000;
/** Drop a metadata routing entry if no METADATA arrives in this long (bounds the worker-side map). */
const METADATA_REPLY_TIMEOUT_MS = 20_000;
/** Drop a LOCATE routing entry if no LOCATED arrives in this long (bounds the worker-side map). */
const LOCATE_REPLY_TIMEOUT_MS = 10_000;

/**
 * How long the worker keeps an ACTION_PARAMS route (ADR-0029 §7). Longer than the window's own
 * deadline on purpose: this only stops the map growing, and dropping a route BEFORE the window has
 * given up would turn a late-but-usable reply into silence the window has no way to distinguish from
 * a lost one.
 */
const ACTION_PARAMS_REPLY_TIMEOUT_MS = 15_000;
/** Drop a RANGE routing entry if no RANGED arrives in this long (bounds the worker-side map). */
const RANGE_REPLY_TIMEOUT_MS = 10_000;
/** Drop a WS routing entry if no WS_RESULT arrives in this long (bounds the worker-side map). */
const WS_REPLY_TIMEOUT_MS = 20_000;
/**
 * WS_* resource kinds whose CONFIRMED mutations are fanned live to the other windows (settings.md T10,
 * #99). The allow-list is authoritative: only these kinds ever emit a {@link ResourceChangedMessage}, so a
 * generic {@code onResourceChange} listener can never receive an un-vetted kind. `settings` only for now —
 * `workspace` has its own move/restore path and large documents, so it is deliberately excluded.
 */
const SYNCABLE_RESOURCES = new Set<string>(['settings']);
/**
 * Drop a QUEUED-but-unsent WS request (buffered during a disconnect) after this long, rejecting it (#96).
 * Kept at/under the window's own request timeout (client.ts METADATA_TIMEOUT_MS) so a slow reconnect can't
 * flush a WS_PUT/WS_DELETE the caller already gave up on — a mutation after perceived failure (Codex).
 */
const WS_QUEUE_TIMEOUT_MS = 15_000;
/**
 * Margin added beyond a command's own deadline before the worker drops its route as a memory-safety
 * backstop (used only if neither a terminal nor a {@code commandRelease} arrives). The user-visible
 * timeout is the tracker's; this must always exceed it, so it is derived from the command's timeoutMs.
 */
const COMMAND_ROUTE_GRACE_MS = 30_000;

/**
 * The reject code the worker uses for a command it refused to encode, so never sent (#321). Client-side
 * only: the server never sees the command, so its code vocabulary is not involved.
 */
const COMMAND_UNENCODABLE = 'CLIENT_UNENCODABLE';

/** Encode a typed {@link CommandValue} to its SWP {@link FieldValue} oneof (exact: decimal/int64 safe). */
function encodeCommandValue(value: CommandValue): FieldValue {
  switch (value.t) {
    case 'string':
      return create(FieldValueSchema, { value: { case: 'stringValue', value: value.v } });
    case 'int64':
      return create(FieldValueSchema, { value: { case: 'int64Value', value: value.v } });
    case 'float64':
      return create(FieldValueSchema, { value: { case: 'float64Value', value: value.v } });
    case 'decimal':
      return create(FieldValueSchema, { value: { case: 'decimalValue', value: value.v } });
    case 'bool':
      return create(FieldValueSchema, { value: { case: 'boolValue', value: value.v } });
    case 'timestamp':
      return create(FieldValueSchema, { value: { case: 'timestampMicros', value: value.v } });
    case 'enum':
      return create(FieldValueSchema, { value: { case: 'enumValue', value: value.v } });
    case 'bytes':
      return create(FieldValueSchema, { value: { case: 'bytesValue', value: value.v } });
    case 'list':
      // Recurse per element (#67). Command-param validation guarantees a homogeneous scalar list upstream.
      return create(FieldValueSchema, {
        value: {
          case: 'listValue',
          value: create(ListValueSchema, { values: value.v.map(encodeCommandValue) }),
        },
      });
    default:
      // Exhaustive: a new CommandValue arm must add a case here rather than silently emit an unset
      // FieldValue (Codex #67). `value` is `never` if the switch is complete.
      throw new Error(`unencodable command value: ${JSON.stringify(value)}`);
  }
}

/** Decode an SWP {@link FieldValue} to a typed {@link CommandValue}, preserving int64/decimal precision. */
function decodeCommandValue(fv: FieldValue): CommandValue | undefined {
  switch (fv.value.case) {
    case 'stringValue':
      return { t: 'string', v: fv.value.value };
    case 'int64Value':
      return { t: 'int64', v: fv.value.value };
    case 'float64Value':
      return { t: 'float64', v: fv.value.value };
    case 'decimalValue':
      return { t: 'decimal', v: fv.value.value };
    case 'boolValue':
      return { t: 'bool', v: fv.value.value };
    case 'timestampMicros':
      return { t: 'timestamp', v: fv.value.value };
    case 'enumValue':
      return { t: 'enum', v: fv.value.value };
    case 'bytesValue':
      return { t: 'bytes', v: fv.value.value };
    case 'listValue':
      // Recurse per element (#67); an element that itself doesn't decode is dropped (the carrier is
      // permissive, but a well-formed list command result carries only scalars).
      return {
        t: 'list',
        v: fv.value.value.values
          .map(decodeCommandValue)
          .filter((el): el is CommandValue => el !== undefined),
      };
    default:
      return undefined;
  }
}

/** Decode a command param/payload proto map into typed {@link CommandValue}s (unset entries skipped). */
function decodeCommandValues(proto: Record<string, FieldValue>): Record<string, CommandValue> {
  const out: Record<string, CommandValue> = {};
  for (const [key, fv] of Object.entries(proto)) {
    const value = decodeCommandValue(fv);
    if (value !== undefined) {
      out[key] = value;
    }
  }
  return out;
}

/** Decode a wire Notification into the worker→window message shape (micros → epoch millis). */
function toNotificationMessage(
  notification: Notification | undefined,
  backfill: boolean
): NotificationMessage {
  return {
    kind: 'notification',
    id: notification?.id ?? '',
    severity: severityName(notification?.severity ?? Severity.UNSPECIFIED),
    title: notification?.title ?? '',
    body: notification?.body ?? '',
    eventClass: notification?.eventClass ?? '',
    actions: (notification?.actions ?? []).map((a) => ({
      type: a.type,
      label: a.label,
      target: a.target,
    })),
    ts: Number((notification?.tsMicros ?? 0n) / 1000n),
    ...(backfill ? { backfill: true } : {}),
  };
}

/** Map the wire Severity to the client union; UNSPECIFIED/unrecognized → 'info' (notification.proto). */
function severityName(severity: Severity): NotificationSeverity {
  switch (severity) {
    case Severity.SUCCESS:
      return 'success';
    case Severity.WARNING:
      return 'warning';
    case Severity.ERROR:
      return 'error';
    case Severity.CRITICAL:
      return 'critical';
    default:
      return 'info';
  }
}

/**
 * The host's transferable session state (connection.md §Host state seam): what a leader-fallback
 * successor needs to seed a resumed session — published by the incumbent via
 * {@link ConnectionWorkerOptions.onStateChange} (riding the fenced `STATE_SNAPSHOT` bus message)
 * and cached by every follower as the takeover seed. The token set deliberately **omits
 * `idToken`** (minimum custody: it is only ever a logout `id_token_hint`, which the logout flow
 * already omits). The SharedWorker path neither publishes nor seeds.
 */
export interface HostSnapshot {
  sessionId?: string;
  resumeToken?: string;
  /** The custody set minus `idToken` (doc 09 fallback exception; ADR-0005 amendment). */
  tokens?: { accessToken: string; refreshToken?: string; expiresAt: number };
  /** Per-stream resume watermarks (`subId → highest seq seen`; key stringified for cloning). */
  lastSeqBySub: Record<string, bigint>;
  capabilities: string[];
  heartbeatMs: number;
  authState: AuthState;
}

/** Republish the (possibly-changed) seq watermarks this often while a session is live. */
const SNAPSHOT_INTERVAL_MS = 5_000;

/**
 * Build-time options baked into the app's SharedWorker entry (NOT supplied by window code, which is
 * attacker-controlled under XSS).
 */
export interface ConnectionWorkerOptions {
  /**
   * OIDC config used for the code-for-token exchange + refresh. It MUST come from here (the worker
   * bundle), never from a window message — otherwise page/XSS code could point `tokenEndpoint` at
   * an attacker and capture the auth code + verifier (and refresh tokens). Absent ⇒ dev mode.
   */
  oidc?: OidcConfig;
  /**
   * Origins (e.g. `wss://api.example`) the access token may be sent to in OIDC mode. The window
   * supplies the connect URL for convenience, but the worker only honours it when its origin is on
   * this trusted list — otherwise page/XSS code could redirect the token to an attacker. Empty ⇒
   * OIDC refuses to connect (fail closed). Ignored in dev mode (the dev token is not sensitive).
   */
  allowedWsOrigins?: string[];
  /**
   * Leader-fallback takeover seed (connection.md §Host state seam): the successor leader passes
   * the last cached {@link HostSnapshot} so its `HELLO` resumes the incumbent's session (cached
   * resume token + watermarks → per-sub RESUMED verdict). Absent on the SharedWorker path and on
   * a first-ever leader. With no snapshot the takeover fails closed per the spec: OIDC requires a
   * fresh login; dev mode starts a fresh session; subs re-snapshot via the normal subscribe path.
   */
  initialState?: HostSnapshot;
  /**
   * Leader-fallback publication hook: invoked with the current {@link HostSnapshot} on every
   * significant change (WELCOME/RESUMED, token exchange/refresh, auth transitions) plus a
   * periodic watermark tick, so followers always hold a recent takeover seed. Absent on the
   * SharedWorker path (nothing is published anywhere).
   */
  onStateChange?: (snapshot: HostSnapshot) => void;
}

/** The server's fixed close reason for a refused protocol major (SwpEndpoint `Refusal`, #319). */
const REFUSAL_CLOSE_REASON = 'unsupported protocol version';

/** A refused protocol major: names this client's version and, from the server, its own (#319). */
function refusedFailure(serverMessage: string | undefined): ConnFailure {
  const said =
    serverMessage !== undefined && serverMessage !== '' ? serverMessage : REFUSAL_CLOSE_REASON;
  return {
    kind: 'refused',
    message: `the server refused this client's protocol version ${PROTOCOL_VERSION} (${said})`,
  };
}

/** A socket that failed before it opened; the browser does not say why, so this names the suspects. */
function unreachableFailure(url: string, thrown?: string): ConnFailure {
  const why = thrown === undefined ? '' : ` (${thrown})`;
  return {
    kind: 'unreachable',
    message:
      `the socket to ${url} never opened${why}: no server there, a proxy refused the upgrade, ` +
      `or the page's Content-Security-Policy connect-src does not allow it`,
  };
}

export function runConnectionWorker(scope: HostScope, options: ConnectionWorkerOptions = {}): void {
  // Trusted, build-time config. Endpoints + allowlist are never taken from window messages.
  const oidc = options.oidc;
  const allowedWsOrigins = options.allowedWsOrigins ?? [];
  const ports = new Set<HostPort>();
  const subPorts = new Map<number, HostPort>();
  // Worker-assigned wire correlation → the requesting window + its own correlation. A worker-side
  // id avoids cross-window collisions (two windows could generate the same client correlation).
  const metadataPorts = new Map<number, { port: HostPort; correlation: number }>();
  let metadataSeq = 0;
  // LOCATE routing, same worker-assigned-correlation scheme (#53): wire correlation → requesting window +
  // its own correlation. One LOCATED reply per LOCATE frees the entry; a TTL backstop bounds the map.
  const locatePorts = new Map<number, { port: HostPort; correlation: number }>();
  /** In-flight REFRESHes by wire correlation (slice 4d). */
  const refreshPorts = new Map<number, { port: HostPort; correlation: number }>();
  let refreshSeq = 0;
  // ACTION_PARAMS_GET routes (ADR-0029 §7). Same two-level correlation as LOCATE: the window's own
  // correlation is remapped to a worker-assigned wire correlation, so two windows cannot collide.
  const actionParamsPorts = new Map<number, { port: HostPort; correlation: number }>();
  let actionParamsSeq = 0;
  let locateSeq = 0;
  // RANGE routing (#53 slice 2), same worker-assigned-correlation scheme as LOCATE: wire correlation →
  // requesting window + its own correlation. One RANGED reply per RANGE frees the entry; a TTL bounds it.
  const rangePorts = new Map<number, { port: HostPort; correlation: number }>();
  let rangeSeq = 0;
  // WS_* request routing, same scheme as metadata: worker-assigned wire correlation → requesting
  // window + its own correlation. `op`/`resource`/`id` are remembered so a CONFIRMED WS_RESULT for a
  // syncable-kind mutation can be fanned to the other windows (live cross-window sync, #99).
  const wsPorts = new Map<
    number,
    { port: HostPort; correlation: number; op: WsOp; resource: string; id: string }
  >();
  let wsSeq = 0;
  // Command routing: worker wire-correlation (string — no bigint precision loss) → requesting window +
  // its correlation. A command yields ACK then ONE terminal; the entry is freed on the terminal (never
  // the ACK). The tracker owns the user-facing timeout and sends 'commandRelease' when it fires; a TTL
  // backstop bounds the map if neither a terminal nor a release ever arrives.
  const commandPorts = new Map<string, { port: HostPort; correlation: number }>();
  let commandSeq = 0n;
  // A queued (buffered-during-disconnect) request. For a WS_* request, `timer` bounds its lifetime and
  // `expiresAt` is the ABSOLUTE deadline flushPending re-checks — so a reconnect that settles after the
  // deadline but before the timer task runs still can't stale-send it (#96).
  const pending: Array<{
    port: HostPort;
    request: PortRequest;
    timer?: ReturnType<typeof setTimeout>;
    expiresAt?: number;
  }> = [];
  let socket: WebSocket | undefined;
  let status: ConnStatus = { state: 'disconnected' };
  // Why the connection is not up, from the attempt that failed (#319). Carried on every status until
  // a WELCOME/RESUMED or forgetSession clears it; a later failed attempt replaces it.
  let failure: ConnFailure | undefined;
  // A refusal the server sent during the CURRENT attempt, read by that attempt's teardown.
  let attemptRefusal: ConnFailure | undefined;
  // The socket this worker closed itself (logout, forceReconnect). Its teardown is no failure: a
  // still-CONNECTING socket closed by us fires error/close like one that could not connect, and in
  // a browser those arrive later, possibly after a new `start` has re-armed `wantConnected`.
  let closedByUs: WebSocket | undefined;
  let seq = 0n;
  let ready = false;
  let heartbeat: ReturnType<typeof setInterval> | undefined;

  // Auth custody state (doc 09). Tokens never leave this scope.
  let url: string | undefined;
  let devToken: string | undefined;
  // Diagnostic-only label for this client build (HELLO `client.app`). The server does NOT scope any
  // state by it — it derives the app id from its own active definition — so a wrong value here is a
  // reporting nuisance, not a trust issue. Previously hard-coded to 'dev-harness' for every app.
  let clientApp = 'unknown';
  let tokens: TokenSet | undefined;
  let auth: AuthMessage = { kind: 'auth', state: 'unauthenticated' };
  let refreshTimer: ReturnType<typeof setTimeout> | undefined;

  // Reconnect/resume state (doc 08 §resume). The resume token + per-stream highest seq let a
  // reconnect replay what was missed; the remembered subscribe specs re-subscribe gapped streams.
  let sessionId: string | undefined;
  let resumeToken: string | undefined;
  let everWelcomed = false;
  let wantConnected = false;
  let reconnectAttempt = 0;
  let reconnectTimer: ReturnType<typeof setTimeout> | undefined;
  let heartbeatMs = DEFAULT_HEARTBEAT_MS; // negotiated in WELCOME; reused on resume
  let capabilities: string[] = []; // server feature flags from WELCOME (1.12+); reused on resume
  // Session notification backlog (doc 08 §Notification recovery, #51): the session's convergent
  // notification history — live NOTIFICATIONs append as they fan out, heal results merge in — bounded,
  // id-deduped, ts-ascending. Replayed backfill-flagged to a late-attaching port so a window opened
  // mid-session converges with the others; cleared when a reconnect yields a FRESH session.
  const NOTIFICATION_BACKLOG_CAP = 500;
  const notificationBacklog: NotificationMessage[] = [];
  const backlogIds = new Set<string>();
  let healSeq = 0; // worker-assigned correlation for its own NOTIFICATIONS_GET (one outstanding)
  let pendingHealCorr = 0n;

  const pushBacklog = (message: NotificationMessage): boolean => {
    if (backlogIds.has(message.id)) {
      return false; // heal results overlap live delivery by design; first-in wins
    }
    // Insert by ts (ascending). Live arrivals are almost always newest → append; a backfilled older
    // item walks back to its slot so replay order stays chronological.
    let index = notificationBacklog.length;
    while (index > 0 && (notificationBacklog[index - 1]?.ts ?? 0) > message.ts) {
      index -= 1;
    }
    notificationBacklog.splice(index, 0, message);
    backlogIds.add(message.id);
    while (notificationBacklog.length > NOTIFICATION_BACKLOG_CAP) {
      const evicted = notificationBacklog.shift(); // oldest first
      if (evicted) {
        backlogIds.delete(evicted.id);
      }
    }
    return true;
  };

  const clearBacklog = (): void => {
    notificationBacklog.length = 0;
    backlogIds.clear();
  };

  // Issue the heal query (doc 08 §Notification recovery): once per session establishment (fresh AND
  // resumed — fan-out skips detached sessions, so a resume window loses notifications by design) and
  // again on each NOTIFICATION_GAP. Capability-gated: never sent at a pre-1.15 server (fail closed).
  const requestHeal = (): void => {
    if (!capabilities.includes('notification-recovery')) {
      return;
    }
    healSeq += 1;
    pendingHealCorr = BigInt(healSeq);
    sendFrameCorr(
      MsgType.NOTIFICATIONS_GET,
      0,
      pendingHealCorr,
      create(NotificationsGetSchema, { limit: NOTIFICATION_BACKLOG_CAP })
    );
  };
  const lastSeqBySub = new Map<number, bigint>(); // subId → highest seq seen (0 = control)
  const subscriptions = new Map<number, SubscribeSpec>(); // remembered for re-subscribe
  const confirmedSubs = new Set<number>(); // subIds that have received SUBSCRIBED (drives reject terminality)
  // Leader-fallback takeover (connection.md §Takeover re-attach): the subIds the last RESUMED
  // verdict marked CONTINUOUS, honoured for `subscribe{reattach}` bind-only DURING the resumed
  // flush and cleared right after — a LATE re-attach re-snapshots instead (its replay window
  // already passed; fail-safe, never silent loss). Always empty on the SharedWorker path.
  const reattachContinuous = new Set<number>();
  // SubscribeRejectCode values (subscription.proto) that tear a stream down even after it was confirmed,
  // because the stream no longer exists server-side: UNAUTHORIZED, UNKNOWN_TABLE, LIMIT_EXCEEDED, and STALE
  // (the table's output schema changed under us — a virtual table republished with a different schema — so
  // the old stream is gone; the panel re-subscribes to pick up the new schema, #45). INVALID_FILTER /
  // INVALID_HIERARCHY reject only the attempted update — the live stream survives.
  const STRUCTURAL_REJECT_CODES = new Set<number>([
    SubscribeRejectCode.UNAUTHORIZED,
    SubscribeRejectCode.UNKNOWN_TABLE,
    SubscribeRejectCode.LIMIT_EXCEEDED,
    SubscribeRejectCode.STALE,
  ]);
  // Bumped on logout / expiry so an in-flight exchange or refresh that resolves afterwards is
  // discarded instead of repopulating tokens for a session the user already ended.
  let authEpoch = 0;

  const broadcast = (next: ConnStatus): void => {
    status = next;
    for (const port of ports) {
      port.postMessage(status);
    }
  };

  // A status carrying the current failure, if any (#319). Absent rather than undefined, so a status
  // without one keeps its old shape.
  const withFailure = (next: ConnStatus): ConnStatus =>
    failure === undefined ? next : { ...next, failure };

  // Fail the metadata requests still queued for the handshake: the attempt they waited for was
  // refused (#319). Only these: a request made later waits for the next attempt, so a stale refusal
  // never fails it (connection.md §Failure modes). Removed from the queue, so no reply follows.
  const failQueuedMetadata = (message: string): void => {
    for (let i = pending.length - 1; i >= 0; i -= 1) {
      const entry = pending[i];
      if (entry?.request.type === 'metadataGet') {
        if (entry.timer !== undefined) {
          clearTimeout(entry.timer);
        }
        pending.splice(i, 1);
        entry.port.postMessage({
          kind: 'metadataFailed',
          correlation: entry.request.correlation,
          message,
        } satisfies MetadataFailedMessage);
      }
    }
  };

  const broadcastAuth = (state: AuthState, error?: string): void => {
    auth = { kind: 'auth', state, error };
    for (const port of ports) {
      port.postMessage(auth);
    }
    publishState(); // auth/token transitions are part of the takeover seed
  };

  // Publish the current host state for a leader-fallback successor (connection.md §Host state
  // seam). No-op on the SharedWorker path (no hook). idToken is deliberately excluded (minimum
  // custody — see HostSnapshot).
  const publishState = (): void => {
    if (options.onStateChange === undefined) {
      return;
    }
    const lastSeq: Record<string, bigint> = {};
    for (const [subId, value] of lastSeqBySub) {
      lastSeq[String(subId)] = value;
    }
    options.onStateChange({
      sessionId,
      resumeToken,
      tokens: tokens
        ? {
            accessToken: tokens.accessToken,
            refreshToken: tokens.refreshToken,
            expiresAt: tokens.expiresAt,
          }
        : undefined,
      lastSeqBySub: lastSeq,
      capabilities,
      heartbeatMs,
      authState: auth.state,
    });
  };

  const sendFrame = (type: MsgType, subId: number, payload: ReturnType<typeof create>): void => {
    sendFrameCorr(type, subId, 0n, payload);
  };

  const sendFrameCorr = (
    type: MsgType,
    subId: number,
    correlation: bigint,
    payload: ReturnType<typeof create>
  ): void => {
    if (!socket || socket.readyState !== WebSocket.OPEN) {
      return;
    }
    seq += 1n;
    socket.send(encodeProto({ seq, type, subId, correlation, payload }));
  };

  // ── Telemetry/audit egress (doc 10) ────────────────────────────────────────────────────────────
  // Windows post semantic actions + metric samples; the worker accumulates them in bounded ring
  // buffers and flushes each to ONE ACTION_LOG / CLIENT_METRICS frame at ≤ 1 Hz. This is the
  // lowest-priority lane: when the socket is down the rings keep buffering (drop-oldest at the cap)
  // and drain on the next connect, so a flap costs at most TELEMETRY_CAP recent entries — never an
  // unbounded queue or backpressure on the data lanes.
  const TELEMETRY_CAP = 1000;
  const TELEMETRY_FLUSH_MS = 1000;
  const actionRing: ActionLogEntry[] = [];
  const metricRing: ClientMetricEntry[] = [];

  const pushBounded = <T>(ring: T[], items: readonly T[]): void => {
    for (const item of items) {
      if (ring.length >= TELEMETRY_CAP) {
        ring.shift();
      }
      ring.push(item);
    }
  };

  // Panel-linking context bus: client-only, independent of the WebSocket — it fans out over the same
  // `ports` set and adds no SWP frame (handled before the connection gate in handleRequest). It reports
  // how many sources a panel follows as a `client.link.sources` distribution (NOT a gauge — membership
  // is client-side, so there is no authoritative current count) through the metric ring. Dimensionless
  // since ADR-0031: a channel is named after a panel instance, so a channel tag would be unbounded.
  const linkBus = new LinkBusCore<HostPort>((count) => {
    pushBounded(metricRing, [
      { name: 'client.link.sources', value: count, tsMicros: Date.now() * 1000 },
    ]);
  });

  // Each connected window's stable identity, bound to its port at `start` (issue #58) — link members are
  // keyed by (windowId, panelId), so two windows on the same panel id don't collide. Bound per-PORT here,
  // not trusted per link message, so a window can't spoof another's id. An old client that sends no
  // `windowId` (or a link op before `start`) gets a synthetic per-port fallback so keying still holds.
  const portWindow = new Map<HostPort, string>();
  // Reverse index for point-to-point window routing (layout-manager.md §Cross-window move v1):
  // windowId → the port that FIRST claimed it. First-claim-wins is load-bearing (Codex design
  // gate): a later `start` claiming a live id keeps its synthetic per-port fallback instead, so
  // it can neither intercept the claimant's windowSend traffic nor collide its link membership.
  const windowPorts = new Map<string, HostPort>();
  let fallbackWindowSeq = 0;
  const windowIdOf = (port: HostPort): string => {
    let windowId = portWindow.get(port);
    if (windowId === undefined) {
      fallbackWindowSeq += 1;
      windowId = `w-fallback-${String(fallbackWindowSeq)}`;
      portWindow.set(port, windowId);
      windowPorts.set(windowId, port);
    }
    return windowId;
  };

  const flushTelemetry = (): void => {
    if (!ready || !socket || socket.readyState !== WebSocket.OPEN) {
      return; // hold in the rings until the handshake completes; drain on (re)connect
    }
    if (actionRing.length > 0) {
      const events = actionRing.splice(0).map((e) =>
        create(ActionEventSchema, {
          tsMicros: BigInt(Math.trunc(e.tsMicros)),
          windowId: e.windowId,
          panelId: e.panelId,
          action: e.action,
          detail: e.detail,
        })
      );
      sendFrame(MsgType.ACTION_LOG, 0, create(ActionLogSchema, { events }));
    }
    if (metricRing.length > 0) {
      const samples = metricRing.splice(0).map((s) =>
        create(ClientMetricSampleSchema, {
          name: s.name,
          value: s.value,
          tsMicros: BigInt(Math.trunc(s.tsMicros)),
          tags: s.tags ?? {},
        })
      );
      sendFrame(MsgType.CLIENT_METRICS, 0, create(ClientMetricsSchema, { samples }));
    }
  };

  // Runs for the worker's whole life (a SharedWorker is a single long-lived instance); no teardown.
  setInterval(flushTelemetry, TELEMETRY_FLUSH_MS);

  // Leader-fallback only: keep followers' takeover seed fresh (the seq watermarks move with every
  // frame; the significant fields publish on-change). No hook ⇒ no timer (the SharedWorker path).
  if (options.onStateChange !== undefined) {
    setInterval(publishState, SNAPSHOT_INTERVAL_MS);
  }

  const sendPing = (): void => {
    sendFrame(MsgType.PING, 0, create(PingSchema, { ts: BigInt(Date.now()) }));
  };

  const clearRefresh = (): void => {
    if (refreshTimer) {
      clearTimeout(refreshTimer);
      refreshTimer = undefined;
    }
  };

  // Tokens are gone — clear them so a later `start` can't treat a stale/expired set as live, stop
  // refreshing, and invalidate any in-flight exchange/refresh.
  const expire = (state: AuthState, error?: string): void => {
    authEpoch += 1;
    tokens = undefined;
    clearRefresh();
    forgetSession(); // an expired session can't be resumed — stop reconnecting, require re-auth
    broadcastAuth(state, error);
  };

  // Refresh the access token in the worker before it expires and tell the server (TOKEN_REFRESH).
  // A failed refresh leaves the session to expire server-side (BYE), so we just mark auth 'expired'.
  const doRefresh = async (): Promise<void> => {
    if (!oidc || !tokens?.refreshToken) {
      return;
    }
    const epoch = authEpoch;
    const previousRefresh = tokens.refreshToken;
    const previousId = tokens.idToken;
    try {
      const next = await refreshTokens(oidc, { refreshToken: previousRefresh });
      // Logout/expiry happened while the refresh was in flight — drop the result.
      if (epoch !== authEpoch) {
        return;
      }
      // Non-rotating IdPs omit refresh_token/id_token on refresh; keep the prior values (OAuth §6).
      tokens = {
        ...next,
        refreshToken: next.refreshToken ?? previousRefresh,
        idToken: next.idToken ?? previousId,
      };
      sendFrame(
        MsgType.TOKEN_REFRESH,
        0,
        create(TokenRefreshSchema, { token: tokens.accessToken })
      );
      scheduleRefresh();
      publishState(); // the refreshed custody set is part of the takeover seed
    } catch (e) {
      if (epoch === authEpoch) {
        expire('expired', errorMessage(e));
      }
    }
  };

  const scheduleRefresh = (): void => {
    clearRefresh();
    if (!oidc || !tokens?.refreshToken) {
      return;
    }
    const delay = Math.max(0, tokens.expiresAt - Date.now() - REFRESH_SKEW_MS);
    refreshTimer = setTimeout(() => {
      void doRefresh();
    }, delay);
  };

  const routeInbound = (subId: number, message: SubMessage): void => {
    const port = subPorts.get(subId);
    if (port) {
      port.postMessage(message);
    }
  };

  const startHeartbeat = (): void => {
    heartbeat ??= setInterval(() => {
      sendPing();
    }, heartbeatMs);
  };

  const stopHeartbeat = (): void => {
    if (heartbeat) {
      clearInterval(heartbeat);
      heartbeat = undefined;
    }
  };

  // Flush subscription requests buffered before the handshake (or while reconnecting), in order.
  const flushPending = (): void => {
    const queued = pending.splice(0);
    const now = Date.now();
    for (const item of queued) {
      if (item.timer !== undefined) {
        clearTimeout(item.timer); // we own this entry now — its queue timer no longer applies
      }
      // Re-check the absolute deadline BEFORE sending: a reconnect can settle after the caller's queue
      // timeout elapsed but before the timer task ran (delayed timer / same-tick WELCOME), and flushing
      // then would stale-send a WS_PUT/WS_DELETE the caller already gave up on (#96).
      if (
        item.expiresAt !== undefined &&
        now >= item.expiresAt &&
        item.request.type === 'wsRequest'
      ) {
        item.port.postMessage({
          kind: 'wsError',
          correlation: item.request.correlation,
          code: ErrorCode.UNSPECIFIED,
          message: 'request abandoned before send',
        });
        continue;
      }
      processRequest(item.port, item.request);
    }
  };

  // Tell every live subscription's window its data is stale (on disconnect) or live again (on
  // resume) — doc 08: keep stale data rendered and marked, swap in fresh on reconnect.
  const markAllSubs = (state: 'live' | 'stale'): void => {
    for (const subId of subPorts.keys()) {
      routeInbound(subId, { kind: 'tableStatus', subId, status: { state } });
    }
  };

  // Re-issue a SUBSCRIBE from the remembered spec (a gapped stream's re-snapshot, or a fresh session).
  // Signal the owning window FIRST so its store arms an atomic epoch swap (keep stale rows rendered) —
  // this fires only here (gap / non-resumed reconnect), never on first connect or a user resort, so it
  // can't false-reset; the swap commits when the re-SUBSCRIBED echo arrives.
  const resubscribe = (subId: number): void => {
    const spec = subscriptions.get(subId);
    if (spec) {
      routeInbound(subId, { kind: 'resnapshot', subId });
      sendFrame(MsgType.SUBSCRIBE, subId, subscribePayload(spec));
    }
  };

  const resubscribeAll = (): void => {
    for (const subId of subscriptions.keys()) {
      resubscribe(subId);
    }
  };

  const clearReconnect = (): void => {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = undefined;
    }
  };

  // Reconnect with exponential backoff while we still want to be connected (doc 08 §resume).
  const scheduleReconnect = (): void => {
    if (!wantConnected || url === undefined || reconnectTimer) {
      return;
    }
    const delay = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * 2 ** reconnectAttempt);
    reconnectAttempt += 1;
    reconnectTimer = setTimeout(() => {
      reconnectTimer = undefined;
      if (!wantConnected || socket || url === undefined) {
        return;
      }
      // In OIDC mode only reconnect with a live token to an allowlisted endpoint.
      if (oidc && (!tokens || !wsOriginAllowed(url))) {
        return;
      }
      openSocket(url);
    }, delay);
  };

  // After logout/expiry there is nothing to resume — forget ALL session state so the next connect
  // is fresh and no stale subscription/route/ack leaks into it.
  const forgetSession = (): void => {
    wantConnected = false;
    failure = undefined; // a logged-out worker has no failed attempt to explain
    ready = false;
    clearReconnect();
    resumeToken = undefined;
    sessionId = undefined;
    everWelcomed = false;
    reconnectAttempt = 0;
    lastSeqBySub.clear();
    subscriptions.clear();
    confirmedSubs.clear();
    subPorts.clear();
    // The notification backlog is the SESSION's history: a later window or the next login in this
    // worker's lifetime must never see the logged-out user's notifications replayed (#51).
    clearBacklog();
    pendingHealCorr = 0n;
    metadataPorts.clear(); // abandon in-flight metadata requests (windows time out)
    failAllCommands(); // in-flight commands get an unknown-outcome terminal (never resent)
    failAllWsRequests(); // reject in-flight WS_* requests (#96) rather than leave them to time out
    failAllActionParams(); // same shape, same reason (ADR-0029 §7)
    // Also reject WS_* requests still QUEUED (never sent — buffered before the socket was ready): on an
    // expiry/logout they'll never be sent, so fail them fast too instead of leaving the promise to time out.
    for (const item of pending) {
      if (item.timer !== undefined) {
        clearTimeout(item.timer); // superseded by this drain — don't let the queue deadline fire later
      }
      if (item.request.type === 'wsRequest') {
        item.port.postMessage({
          kind: 'wsError',
          correlation: item.request.correlation,
          code: ErrorCode.UNSPECIFIED,
          message: 'session ended',
        });
      }
    }
    pending.length = 0;
  };

  // Tell every in-flight command its outcome is unknown (the socket dropped) and drop its route — commands
  // are never resent across a reconnect (no auto-retry, R12); the user resubmits deliberately.
  const failAllCommands = (): void => {
    for (const { port, correlation } of commandPorts.values()) {
      port.postMessage({ kind: 'commandDisconnected', correlation });
    }
    commandPorts.clear();
  };

  // Reject every in-flight (already-sent) WS_* request — a WS_* op is one-shot and does NOT resume across a
  // reconnect (the resume path replays subscription streams, not sub-0 control replies), so a dropped
  // WS_GET/PUT/LIST/DELETE has an unknown outcome like a command. Rejecting lets the caller fail fast rather
  // than leak until its 15s timeout (#96). Was a silent wsPorts.clear() before.
  /**
   * Fail every in-flight ACTION_PARAMS request when the socket goes (ADR-0029 §7).
   *
   * The same shape as the WS_* drain beside it and for the same reason: the request is one-shot, on
   * control sub 0, and is NOT replayed on resume — the session replays frames per subscription, and
   * sub 0 is never one. Left alone, the route sits until its TTL and the window's promise until its
   * own deadline, then reports a TIMEOUT: the wrong code and the wrong latency for something that is
   * simply not going to be answered.
   */
  const failAllActionParams = (): void => {
    for (const { port, correlation } of actionParamsPorts.values()) {
      port.postMessage({
        kind: 'actionParams',
        correlation,
        outcome: 'error',
        defaults: {},
        options: {},
        code: 'ACTION_PARAMS_DISCONNECTED',
        message: 'connection lost',
      });
    }
    actionParamsPorts.clear();
  };

  const failAllWsRequests = (): void => {
    for (const { port, correlation } of wsPorts.values()) {
      port.postMessage({
        kind: 'wsError',
        correlation,
        code: ErrorCode.UNSPECIFIED,
        message: 'connection lost',
      });
    }
    wsPorts.clear();
  };

  const onMessage = (event: MessageEvent): void => {
    const frame = decodeProto(new Uint8Array(event.data as ArrayBuffer));
    // Track the highest seq per stream — the resume ack a reconnect's HELLO.resume carries.
    if (frame.seq > (lastSeqBySub.get(frame.subId) ?? 0n)) {
      lastSeqBySub.set(frame.subId, frame.seq);
    }
    switch (frame.type) {
      case MsgType.WELCOME: {
        const welcome = frame.payload as Welcome | undefined;
        sessionId = welcome?.sessionId ?? sessionId;
        resumeToken = welcome?.resumeToken ?? resumeToken;
        // `||`, not `??`: proto3 implicit presence decodes an omitted heartbeatMs as 0, and a
        // 0 ms heartbeat is a busy ping loop, never a negotiation.
        heartbeatMs = welcome?.heartbeatMs || DEFAULT_HEARTBEAT_MS;
        capabilities = welcome?.capabilities ?? []; // 1.12+ feature flags; a pre-1.12 server sends none
        // A WELCOME after a reconnect means resume was NOT honoured (fresh session) — distinct from a
        // RESUMED. The first-ever WELCOME isn't a resume either.
        failure = undefined;
        broadcast({ state: 'connected', sessionId, resumed: false, capabilities });
        startHeartbeat();
        reconnectAttempt = 0;
        ready = true;
        if (everWelcomed) {
          // A reconnect produced a FRESH session (resume not honoured): the old subscriptions are
          // gone server-side and seqs restart, so re-subscribe everything from scratch. Keep this
          // WELCOME's control seq (clearing wiped the one tracked at the top of onMessage).
          lastSeqBySub.clear();
          lastSeqBySub.set(frame.subId, frame.seq);
          confirmedSubs.clear(); // not confirmed in the new session until each re-SUBSCRIBED arrives
          resubscribeAll();
          clearBacklog(); // the backlog is session-scoped; the heal below repopulates it
        }
        everWelcomed = true;
        // A fresh session invalidates any takeover fast-path: nothing is CONTINUOUS in it.
        reattachContinuous.clear();
        flushPending();
        markAllSubs('live');
        requestHeal(); // panel backfill for the fresh session (#51)
        publishState();
        break;
      }
      case MsgType.RESUMED: {
        // Reconnect rejoined the session: continuous streams' frames replay right after; gapped
        // ones must re-subscribe (re-snapshot). The session is live again.
        const resumed = frame.payload as Resumed | undefined;
        // Resume replays the same session — the WELCOME's capabilities still hold (RESUMED carries none).
        failure = undefined;
        broadcast({ state: 'connected', sessionId, resumed: true, capabilities });
        startHeartbeat();
        reconnectAttempt = 0;
        ready = true;
        const listed = new Set<number>();
        for (const sub of resumed?.subs ?? []) {
          listed.add(sub.subId);
          if (sub.subId !== 0 && sub.verdict === ResumeVerdict.GAP) {
            // The server dropped this stream's window; we re-SUBSCRIBE (re-snapshot). It is NOT confirmed
            // in the resumed session until the new SUBSCRIBED arrives — so a reject in the meantime is a
            // teardown, not an update-reject. Clear the stale confirmation (set before the disconnect).
            confirmedSubs.delete(sub.subId);
            resubscribe(sub.subId);
          }
        }
        // Reconcile: a remembered stream the server did NOT list in RESUMED was dropped server-side while we
        // were away and its terminal frame never reached us — e.g. a STALE schema-change drop (#45) or a
        // role-downgrade drop (#100) whose SUBSCRIBE_REJECT was lost to the disconnect race. Re-subscribe it
        // so it re-snapshots (or gets a fresh terminal reject), rather than silently showing stale data as
        // live forever. resume() lists EVERY server-side sub, so an unlisted remembered sub is truly gone.
        for (const subId of subscriptions.keys()) {
          if (!listed.has(subId)) {
            confirmedSubs.delete(subId);
            resubscribe(subId);
          }
        }
        // Takeover fast-path (connection.md §Takeover re-attach): a `subscribe{reattach}` flushed
        // NOW, for a sub this verdict lists as CONTINUOUS, binds routing without a wire frame —
        // the server-side stream continues and its replay follows this RESUMED. The window closes
        // with the flush: a later re-attach re-snapshots instead (its replay already passed).
        reattachContinuous.clear();
        for (const sub of resumed?.subs ?? []) {
          if (sub.subId !== 0 && sub.verdict !== ResumeVerdict.GAP) {
            reattachContinuous.add(sub.subId);
          }
        }
        flushPending();
        reattachContinuous.clear();
        markAllSubs('live');
        // Resumed sessions heal too (#51): fan-out skips detached sessions, so the resume window is a
        // loss window by design — the id-deduped merge makes this idempotent when nothing was missed.
        requestHeal();
        publishState();
        break;
      }
      case MsgType.SUBSCRIBED: {
        const sub = frame.payload as Subscribed;
        const schema: DecodedColumn[] = sub.schema.map((c) => ({ id: c.id, type: c.type }));
        confirmedSubs.add(frame.subId); // a later reject is now an update-reject, not a teardown
        routeInbound(frame.subId, {
          kind: 'subscribed',
          subId: frame.subId,
          schema,
          totalRows: Number(sub.totalRows),
          seq: frame.seq, // the window retains it as its applied watermark (takeover re-attach)
        });
        break;
      }
      case MsgType.DELTA:
        routeInbound(frame.subId, {
          kind: 'delta',
          subId: frame.subId,
          delta: decodeDelta(frame.payload as Delta),
          seq: frame.seq, // the window retains it as its applied watermark (takeover re-attach)
        });
        break;
      case MsgType.SUBSCRIBE_REJECT: {
        const reject = frame.payload as SubscribeReject;
        // A reject AFTER the stream was confirmed is normally a SUBSCRIBE_UPDATE reject (e.g. a bad
        // filter): the live subscription stays — the panel reverts the change. Only a reject before
        // SUBSCRIBED tears the stream down (unknown table, bad initial filter), so a reconnect doesn't
        // re-subscribe it. Exception: a STRUCTURAL reject (unauthorized / unknown-table / limit) is a
        // teardown even post-confirmation (e.g. entitlement narrowed under us) — the stream is gone
        // regardless of when it arrives.
        const terminal =
          !confirmedSubs.has(frame.subId) || STRUCTURAL_REJECT_CODES.has(reject.code);
        routeInbound(frame.subId, {
          kind: 'reject',
          subId: frame.subId,
          code: reject.code,
          message: reject.message,
          terminal,
          // STALE = the table's output schema changed under us (a virtual table republished, #45): the
          // window remounts + re-subscribes to pick up the new schema, rather than showing rejection text.
          stale: reject.code === SubscribeRejectCode.STALE,
        });
        if (terminal) {
          subPorts.delete(frame.subId);
          subscriptions.delete(frame.subId);
          lastSeqBySub.delete(frame.subId);
          confirmedSubs.delete(frame.subId);
        }
        break;
      }
      case MsgType.TABLE_STATUS: {
        const tableStatus = frame.payload as TableStatus;
        routeInbound(frame.subId, {
          kind: 'tableStatus',
          subId: frame.subId,
          status: toSubStatus(tableStatus),
        });
        break;
      }
      case MsgType.SUB_STATE: {
        // This subscription's own data state (ADR-0035 §4) — distinct from the source health above,
        // which belongs to the whole table. Routed to the owning port like any other sub-addressed
        // frame; the window tier merges the two into one current-value object.
        const subState = frame.payload as SubState;
        routeInbound(frame.subId, {
          kind: 'subState',
          subId: frame.subId,
          incomplete: subState.incomplete,
          // Absent on a pre-1.21 server, where protobuf's default reads as `false` — which is the
          // right answer there, because such a server withholds the frame entirely whenever
          // something is unknown. The client gates on the `sub-state-pending` capability before it
          // trusts this to be authoritative.
          pending: subState.pending,
        });
        break;
      }
      case MsgType.METADATA: {
        const md = frame.payload as Metadata | undefined;
        const entry = metadataPorts.get(Number(frame.correlation));
        metadataPorts.delete(Number(frame.correlation)); // one reply per request
        entry?.port.postMessage({
          kind: 'metadata',
          correlation: entry.correlation, // the requesting window's own correlation
          appId: md?.appId ?? '',
          version: md?.version ?? '',
          etag: md?.etag ?? '',
          notModified: md?.notModified ?? false,
          definition: md?.definition ?? '',
        });
        break;
      }
      case MsgType.ACTION_PARAMS: {
        const reply = frame.payload as ActionParams | undefined;
        const entry = actionParamsPorts.get(Number(frame.correlation));
        actionParamsPorts.delete(Number(frame.correlation)); // one reply per request
        const error = reply?.error;
        // The wire carries FieldValue/ListValue; the window gets plain JSON. Only the string arms of
        // an option list survive — the same rule the interpreter applies to a declared enum set, so a
        // server cannot widen what an option may be by answering with a float.
        const options: Record<string, string[]> = {};
        for (const [param, list] of Object.entries(reply?.options ?? {})) {
          options[param] = list.values
            .map((v) =>
              v.value.case === 'stringValue' || v.value.case === 'enumValue'
                ? v.value.value
                : undefined
            )
            .filter((v): v is string => v !== undefined);
        }
        entry?.port.postMessage({
          kind: 'actionParams',
          correlation: entry.correlation, // the requesting window's own correlation
          outcome: error ? 'error' : 'ok',
          // `decodeCommandValues`, NOT the row-cell decoder. A default is a COMMAND PARAM value and
          // goes straight into a command form: the row-cell decoder narrows int64 to a JS number
          // (losing precision past 2^53 on the very ids commands carry) and flattens a `listValue`
          // to `''`, which would prefill a list param with an empty string. Same carrier, different
          // contract — and this is the contract the value is about to be used under.
          defaults: decodeCommandValues(reply?.defaults ?? {}),
          options,
          code: error?.code ?? '',
          message: error?.message ?? '',
        });
        break;
      }
      case MsgType.REFRESHED: {
        // The answer to one REFRESH (ADR-0035 slice 4d). Always arrives unless the asker is gone,
        // which is what lets a control end its pending state on an EVENT rather than a guess.
        const refreshed = frame.payload as Refreshed | undefined;
        const waiting = refreshPorts.get(Number(frame.correlation));
        refreshPorts.delete(Number(frame.correlation)); // one reply per REFRESH
        waiting?.port.postMessage({
          kind: 'refreshed',
          correlation: waiting.correlation,
          outcome: refreshOutcome(refreshed?.outcome),
        });
        break;
      }
      case MsgType.LOCATED: {
        const located = frame.payload as Located | undefined;
        const entry = locatePorts.get(Number(frame.correlation));
        locatePorts.delete(Number(frame.correlation)); // one reply per LOCATE
        entry?.port.postMessage({
          kind: 'located',
          correlation: entry.correlation, // the requesting window's own correlation
          found: located?.found ?? false,
          index: located?.index ?? 0,
          key: located?.key ?? '',
        });
        break;
      }
      case MsgType.RANGED: {
        const ranged = frame.payload as Ranged | undefined;
        const entry = rangePorts.get(Number(frame.correlation));
        rangePorts.delete(Number(frame.correlation)); // one reply per RANGE
        entry?.port.postMessage({
          kind: 'ranged',
          correlation: entry.correlation, // the requesting window's own correlation
          resolved: ranged?.resolved ?? false,
          keys: ranged?.keys ?? [],
          truncated: ranged?.truncated ?? false,
          spanCount: ranged?.spanCount ?? 0,
        });
        break;
      }
      case MsgType.METADATA_UPDATE: {
        // Server push (no correlation): fan out to every window so each re-fetches + adopts live.
        const update = frame.payload as MetadataUpdate | undefined;
        const message = {
          kind: 'metadataUpdate' as const,
          appId: update?.appId ?? '',
          version: update?.version ?? '',
          etag: update?.etag ?? '',
        };
        for (const port of ports) {
          port.postMessage(message);
        }
        break;
      }
      case MsgType.NOTIFICATION: {
        // Server push (no correlation): fan out to every window; the store dedupes by id. Also feeds
        // the session backlog so a late-attaching window converges (#51).
        const message = toNotificationMessage(frame.payload as Notification | undefined, false);
        pushBacklog(message);
        for (const port of ports) {
          port.postMessage(message);
        }
        break;
      }
      case MsgType.NOTIFICATION_GAP: {
        // This session's server-side mailbox lost >= 1 live notification (doc 08 §Notification
        // recovery): heal via the recent-history query. The payload's drop count is diagnostic only.
        requestHeal();
        break;
      }
      case MsgType.NOTIFICATIONS: {
        // The heal reply (correlated to OUR pending GET — one outstanding at a time; anything else is
        // a stale round-trip superseded by a newer heal and is dropped: the newer reply is complete).
        if (pendingHealCorr === 0n || frame.correlation !== pendingHealCorr) {
          break;
        }
        pendingHealCorr = 0n;
        const history = frame.payload as Notifications | undefined;
        for (const notification of history?.notifications ?? []) {
          const message = toNotificationMessage(notification, true);
          // Fan only what the backlog did not already hold — an item the windows saw live needs no
          // backfill copy (their stores would just re-dedupe it).
          if (pushBacklog(message)) {
            for (const port of ports) {
              port.postMessage(message);
            }
          }
        }
        break;
      }
      case MsgType.WS_RESULT: {
        const result = frame.payload as WsResult | undefined;
        const entry = wsPorts.get(Number(frame.correlation));
        wsPorts.delete(Number(frame.correlation)); // one reply per request
        entry?.port.postMessage({
          kind: 'wsResult',
          correlation: entry.correlation,
          resource: result?.resource ?? '',
          entries: (result?.entries ?? []).map((e) => ({
            id: e.id,
            name: e.name,
            document: e.document,
            revision: Number(e.revision),
            modifiedMs: Number(e.modifiedMs),
          })),
        });
        // Live cross-window sync (#99, settings.md T10): on a CONFIRMED mutation of a syncable kind, fan the
        // committed document to every OTHER window (origin already applied it optimistically). A `put` is
        // confirmed only when the server echoes the stored entry (matching id) — an empty-entries put is a
        // rejection the origin rolls back, so it fans nothing. A `delete` reaching WS_RESULT is always
        // success (a delete FAILURE arrives as a correlated ERROR/wsError, never a WS_RESULT).
        if (entry !== undefined && SYNCABLE_RESOURCES.has(entry.resource)) {
          let changed: ResourceChangedMessage | undefined;
          if (entry.op === 'put') {
            const stored = result?.entries[0];
            if (stored !== undefined && stored.id === entry.id) {
              changed = {
                kind: 'resourceChanged',
                resource: entry.resource,
                id: stored.id,
                document: stored.document,
              };
            }
          } else if (entry.op === 'delete') {
            changed = {
              kind: 'resourceChanged',
              resource: entry.resource,
              id: entry.id,
              document: '',
            };
          }
          if (changed !== undefined) {
            for (const port of ports) {
              if (port !== entry.port) {
                port.postMessage(changed);
              }
            }
          }
        }
        break;
      }
      case MsgType.COMMAND_ACK: {
        // Non-terminal: route the ACK but keep the entry for the coming RESULT/REJECT/TIMEOUT.
        const entry = commandPorts.get(frame.correlation.toString());
        entry?.port.postMessage({
          kind: 'commandAck',
          correlation: entry.correlation,
          serverTsMicros: (frame.payload as CommandAck | undefined)?.serverTsMicros ?? 0n,
        });
        break;
      }
      case MsgType.COMMAND_RESULT: {
        const entry = commandPorts.get(frame.correlation.toString());
        commandPorts.delete(frame.correlation.toString()); // terminal: free the route
        entry?.port.postMessage({
          kind: 'commandResult',
          correlation: entry.correlation,
          payload: decodeCommandValues((frame.payload as CommandResult | undefined)?.payload ?? {}),
        });
        break;
      }
      case MsgType.COMMAND_REJECT: {
        const reject = frame.payload as CommandReject | undefined;
        const entry = commandPorts.get(frame.correlation.toString());
        commandPorts.delete(frame.correlation.toString()); // terminal: free the route
        entry?.port.postMessage({
          kind: 'commandReject',
          correlation: entry.correlation,
          code: reject?.code ?? '',
          message: reject?.message ?? '',
          fieldErrors: (reject?.fieldErrors ?? []).map((e) => ({
            field: e.field,
            message: e.message,
          })),
        });
        break;
      }
      case MsgType.COMMAND_TIMEOUT: {
        const entry = commandPorts.get(frame.correlation.toString());
        commandPorts.delete(frame.correlation.toString()); // terminal: free the route
        entry?.port.postMessage({
          kind: 'commandTimeout',
          correlation: entry.correlation,
          timeoutMs: (frame.payload as CommandTimeout | undefined)?.timeoutMs ?? 0n,
        });
        break;
      }
      case MsgType.BYE:
        // Server ended the session (e.g. AUTH_EXPIRED grace elapsed after an un-refreshed token).
        expire('expired');
        break;
      case MsgType.ERROR: {
        const err = frame.payload as SwpError | undefined;
        // Route a correlated ERROR to its pending WS_* request so the caller fails fast instead of waiting
        // out its timeout (#96): the resource protocol's failure channel IS a correlated ERROR frame (there
        // is no success/failure discriminator on WS_RESULT). Reject THIS request first, then still run the
        // auth-expire below for an UNAUTHENTICATED/TOKEN_EXPIRED code. A session-level error carries
        // correlation 0 (WS wire correlations start at 1), so it never matches a WS entry.
        const wsEntry = wsPorts.get(Number(frame.correlation));
        if (wsEntry) {
          wsPorts.delete(Number(frame.correlation)); // one terminal per request — first wins
          wsEntry.port.postMessage({
            kind: 'wsError',
            correlation: wsEntry.correlation,
            code: err?.code ?? ErrorCode.UNSPECIFIED,
            message: err?.message ?? '',
          });
        }
        if (err?.code === ErrorCode.UNAUTHENTICATED || err?.code === ErrorCode.TOKEN_EXPIRED) {
          expire('expired', err.message || undefined);
        }
        // The server refused this client's protocol major before the handshake (doc 08
        // §Versioning, #319). Recorded for this attempt's teardown; the server closes next.
        if (err?.code === ErrorCode.UNSUPPORTED_VERSION && !ready) {
          attemptRefusal = refusedFailure(err.message);
        }
        break;
      }
      default:
        break;
    }
  };

  const openSocket = (url: string): void => {
    if (socket) {
      return;
    }
    broadcast(withFailure({ state: 'connecting' }));
    attemptRefusal = undefined;
    let ws: WebSocket;
    try {
      ws = new WebSocket(url);
    } catch (e) {
      // A bad URL throws SyntaxError; an engine may throw SecurityError for a CSP block. Either
      // way the socket never existed: report it and keep backing off like any failed attempt.
      failure = unreachableFailure(url, errorMessage(e));
      broadcast(withFailure({ state: 'disconnected' }));
      if (wantConnected) {
        scheduleReconnect();
      }
      return;
    }
    ws.binaryType = 'arraybuffer';
    socket = ws;
    const target = url;
    let opened = false;
    let tornDown = false;

    ws.onopen = (): void => {
      opened = true;
      seq += 1n;
      // The access token travels in HELLO, never the URL (doc 09). In OIDC mode it is the token the
      // worker holds; in dev mode it is the configured dev token (default 'dev' for the skeleton).
      // On a reconnect we carry `resume` (session token + per-stream acks) so the server replays.
      ws.send(
        encodeProto({
          seq,
          type: MsgType.HELLO,
          subId: 0,
          correlation: 0n,
          payload: create(HelloSchema, {
            token: tokens?.accessToken ?? devToken ?? 'dev',
            proto: { major: PROTOCOL_VERSION_MAJOR, minor: PROTOCOL_VERSION_MINOR },
            client: { app: clientApp, ver: CLIENT_VERSION },
            resume: resumePayload(),
          }),
        })
      );
    };

    ws.onmessage = onMessage;

    // Torn down on the FIRST of `error` and `close` (#319): in Chromium a CSP-blocked socket fires
    // `error` and never `close`, so a teardown on `close` alone left the worker at `connecting` for
    // good, never retrying. Once per socket. That also keeps a replaced socket's late event from
    // tearing down its successor: only this teardown clears `socket`, so a socket has always torn
    // down before another can replace it (the successor test pins it).
    const teardown = (closeReason: string | undefined): void => {
      if (tornDown) {
        return;
      }
      tornDown = true;
      socket = undefined;
      ready = false;
      stopHeartbeat();
      // This attempt's refusal: the server's ERROR, or, when that could not be decoded (another
      // major's framing), the close reason alone, which a major bump keeps stable (ADR-0015
      // amendment, #319).
      const refusal = opened
        ? (attemptRefusal ??
          (closeReason === REFUSAL_CLOSE_REASON ? refusedFailure(undefined) : undefined))
        : undefined;
      attemptRefusal = undefined;
      const ours = closedByUs === ws;
      if (ours) {
        closedByUs = undefined;
      }
      // Only an attempt we still wanted can fail: a socket we closed ourselves is not a failure. An
      // attempt that opened and dropped for another reason disproves an earlier `unreachable` (the
      // socket did open), and leaves an earlier `refused` standing: it is no evidence either way.
      if (wantConnected && !ours) {
        if (!opened) {
          failure = unreachableFailure(target);
        } else if (refusal !== undefined) {
          failure = refusal;
        } else if (failure?.kind === 'unreachable') {
          failure = undefined;
        }
      }
      broadcast(withFailure({ state: 'disconnected' }));
      if (wantConnected && refusal !== undefined) {
        failQueuedMetadata(refusal.message);
      }
      // Keep subPorts/subscriptions/lastSeq so a reconnect can resume + route replayed frames.
      // Show the data as stale meanwhile, and reconnect (with backoff) while we still want to be.
      markAllSubs('stale');
      // Commands + in-flight WS_* requests, unlike subscriptions, do not resume — a mid-flight command is
      // reported unknown-outcome, an in-flight WS_* request rejects (#96). Queued-but-unsent WS_* requests
      // are KEPT for the reconnect: a transient drop shouldn't fail a request that never went out.
      failAllCommands();
      failAllWsRequests();
      failAllActionParams();
      if (wantConnected) {
        scheduleReconnect();
      }
    };
    ws.onerror = (): void => {
      teardown(undefined);
    };
    ws.onclose = (event?: { reason?: string }): void => {
      teardown(event?.reason);
    };
  };

  // The HELLO.resume payload for a reconnect, or undefined on the first connect (no session yet).
  const resumePayload = ():
    | { sessionToken: string; lastSeq: Record<number, bigint>; controlSeq: bigint }
    | undefined => {
    if (resumeToken === undefined) {
      return undefined;
    }
    const lastSeq: Record<number, bigint> = {};
    for (const [subId, value] of lastSeqBySub) {
      if (subId !== 0) {
        lastSeq[subId] = value;
      }
    }
    return { sessionToken: resumeToken, lastSeq, controlSeq: lastSeqBySub.get(0) ?? 0n };
  };

  const processRequest = (port: HostPort, request: PortRequest): void => {
    switch (request.type) {
      case 'subscribe':
        subPorts.set(request.subId, port);
        // Remember the spec so a GAP / fresh-session reconnect can re-subscribe it.
        subscriptions.set(request.subId, { ...request.spec });
        // A takeover re-attach for a CONTINUOUS-resumed stream binds routing ONLY (connection.md
        // §Takeover re-attach): the server-side stream lives on and its replay follows the
        // RESUMED — re-SUBSCRIBING would force a pointless re-snapshot. One-shot per sub.
        if (request.reattach === true && reattachContinuous.has(request.subId)) {
          reattachContinuous.delete(request.subId);
          confirmedSubs.add(request.subId); // confirmed in the resumed session (pre-takeover)
          break;
        }
        if (request.reattach === true) {
          // GAP / unknown / late re-attach: full re-snapshot. Arm the window's atomic epoch swap
          // first (keep stale rows rendered until the fresh SNAPSHOT swaps in) — the same signal
          // resubscribe() sends on the primary path's gap recovery.
          routeInbound(request.subId, { kind: 'resnapshot', subId: request.subId });
        }
        // The `table-params` gate, checked HERE because this is where the negotiated capability is
        // known (SWP 1.18, ADR-0035). proto3 DISCARDS an unknown field, so sending a scope to a server
        // that predates it would be served the table UNSCOPED — another directory's rows, with
        // nothing anywhere reporting it. Refusing is the fail-closed direction: the view shows a
        // rejection rather than someone else's data.
        //
        // An earlier version gated this in `client.subscribe`, which is called while the connection
        // is still coming up and `capabilities` is legitimately absent — so it stripped the scope from
        // subscriptions bound for a perfectly capable server, producing the very unscoped SUBSCRIBE
        // the gate exists to prevent.
        if (
          Object.keys(request.spec.params ?? {}).length > 0 &&
          !capabilities.includes('table-params')
        ) {
          routeInbound(request.subId, {
            kind: 'reject',
            subId: request.subId,
            code: SubscribeRejectCode.INVALID_PARAMS,
            message:
              'this server does not support scoped subscriptions (capability "table-params"), so ' +
              'the requested scope could not be applied',
            terminal: true,
            // Not STALE: the schema is fine. Remounting and re-subscribing would loop, because the
            // server will refuse the same scope again for as long as it lacks the capability.
            stale: false,
          });
          break;
        }
        sendFrame(MsgType.SUBSCRIBE, request.subId, subscribePayload(request.spec));
        break;
      case 'subscribeUpdate': {
        const spec = subscriptions.get(request.subId);
        // SUBSCRIBE_UPDATE is full-state (doc 08 T19): the wire frame must carry BOTH sort and the
        // expand set. The request may change only one; fill the other from the remembered spec so a
        // sort change never collapses the tree (and an expand change never drops the sort).
        const sort = request.sort ?? spec?.sort ?? [];
        const expandedKeys = request.expandedKeys ?? spec?.hierarchyExpand ?? [];
        const filter = request.filter ?? spec?.filter ?? '';
        if (spec) {
          spec.sort = sort; // keep the remembered spec current for re-subscribe
          spec.hierarchyExpand = expandedKeys;
          spec.filter = filter;
        }
        sendFrame(
          MsgType.SUBSCRIBE_UPDATE,
          request.subId,
          create(SubscribeUpdateSchema, {
            sort: sort.map((s) => ({
              column: s.column,
              dir: s.dir === 'desc' ? SortDir.DESC : SortDir.ASC,
            })),
            hierarchyExpand: expandedKeys,
            filter,
          })
        );
        break;
      }
      case 'viewport': {
        const spec = subscriptions.get(request.subId);
        if (spec) {
          spec.first = request.first;
          spec.last = request.last;
        }
        sendFrame(
          MsgType.VIEWPORT,
          request.subId,
          create(ViewportUpdateSchema, { viewport: { first: request.first, last: request.last } })
        );
        break;
      }
      case 'unsubscribe':
        sendFrame(MsgType.UNSUBSCRIBE, request.subId, create(UnsubscribeSchema, {}));
        subPorts.delete(request.subId);
        subscriptions.delete(request.subId);
        confirmedSubs.delete(request.subId);
        lastSeqBySub.delete(request.subId);
        break;
      case 'actionLog':
        // Accumulate; the 1 Hz timer flushes to one ACTION_LOG frame (drop-oldest at the cap).
        pushBounded(actionRing, request.events);
        break;
      case 'clientMetrics':
        pushBounded(metricRing, request.samples);
        break;
      case 'metadataGet': {
        const wire = ++metadataSeq;
        metadataPorts.set(wire, { port, correlation: request.correlation });
        // Bound the worker-side map: drop the routing entry if no METADATA ever arrives (a live
        // session that never replies). The reply path deletes it first; this is the backstop.
        setTimeout(() => {
          metadataPorts.delete(wire);
        }, METADATA_REPLY_TIMEOUT_MS);
        sendFrameCorr(
          MsgType.METADATA_GET,
          0,
          BigInt(wire),
          create(MetadataGetSchema, { appId: request.appId, etag: request.etag })
        );
        break;
      }
      case 'actionParams': {
        const wire = ++actionParamsSeq;
        actionParamsPorts.set(wire, { port, correlation: request.correlation });
        // Bound the worker-side map: drop the route if no reply ever arrives. The reply deletes it
        // first. The WINDOW has its own, shorter deadline — this one only stops the map growing.
        setTimeout(() => {
          actionParamsPorts.delete(wire);
        }, ACTION_PARAMS_REPLY_TIMEOUT_MS);
        // Control sub 0: the request names a table and a selection rather than addressing a live
        // subscription, so unlike LOCATE it does not ride one.
        sendFrameCorr(
          MsgType.ACTION_PARAMS_GET,
          0,
          BigInt(wire),
          create(ActionParamsGetSchema, {
            action: request.action,
            tableRef: request.tableRef,
            selectionKeys: request.selectionKeys,
            metadataVersion: request.metadataVersion,
            metadataEtag: request.metadataEtag,
            // The WINDOW's deadline, forwarded unchanged. Not the worker's route TTL, which is longer
            // on purpose: the TTL exists so the routing map cannot leak an entry whose reply never
            // comes, while this is the answer to "is anyone still waiting for this?"
            deadlineMs: request.deadlineMs,
          })
        );
        break;
      }
      case 'refresh': {
        const wire = ++refreshSeq;
        refreshPorts.set(wire, { port, correlation: request.correlation });
        // A source read has no bound, so the route is not swept on a timer the way LOCATE's is: the
        // server answers every REFRESH, and a disconnect resolves what is left (see the drop below).
        sendFrameCorr(MsgType.REFRESH, request.subId, BigInt(wire), create(RefreshSchema, {}));
        break;
      }
      case 'locate': {
        const wire = ++locateSeq;
        locatePorts.set(wire, { port, correlation: request.correlation });
        // Bound the worker-side map: drop the route if no LOCATED ever arrives. The reply deletes it first.
        setTimeout(() => {
          locatePorts.delete(wire);
        }, LOCATE_REPLY_TIMEOUT_MS);
        // LOCATE rides the subscription's own sub_id envelope (unlike metadata's control sub_id 0).
        sendFrameCorr(
          MsgType.LOCATE,
          request.subId,
          BigInt(wire),
          create(LocateSchema, {
            query: {
              case: 'prefix',
              value: create(Locate_PrefixSchema, {
                column: request.column,
                prefix: request.prefix,
                fromIndex: request.fromIndex,
                forward: request.forward,
              }),
            },
          })
        );
        break;
      }
      case 'range': {
        const wire = ++rangeSeq;
        rangePorts.set(wire, { port, correlation: request.correlation });
        // Bound the worker-side map: drop the route if no RANGED ever arrives. The reply deletes it first.
        setTimeout(() => {
          rangePorts.delete(wire);
        }, RANGE_REPLY_TIMEOUT_MS);
        // RANGE rides the subscription's own sub_id envelope (like LOCATE, unlike metadata's control sub 0).
        sendFrameCorr(
          MsgType.RANGE,
          request.subId,
          BigInt(wire),
          create(RangeSchema, { anchorKey: request.anchorKey, targetKey: request.targetKey })
        );
        break;
      }
      case 'command': {
        // Encode FIRST, before a route or a sequence number exists. A param whose tag the encoder does
        // not know (a raw bound `true` handed over under a cast, #321) used to throw here after
        // the route was registered: no frame, no reply, and the caller waited out its whole client
        // deadline to be told "unknown". It was never sent, so say so now — a REJECT, which the
        // tracker reports as "not executed", naming the param that could not be encoded.
        const params: Record<string, FieldValue> = {};
        for (const [key, value] of Object.entries(request.params)) {
          try {
            params[key] = encodeCommandValue(value);
          } catch {
            port.postMessage({
              kind: 'commandReject',
              correlation: request.correlation,
              code: COMMAND_UNENCODABLE,
              message: 'The command could not be sent.',
              fieldErrors: [{ field: key, message: 'is not a value this command can carry' }],
            });
            return;
          }
        }
        commandSeq += 1n; // bigint end-to-end — no precision loss before the string key
        const wireCorr = commandSeq;
        const wireKey = wireCorr.toString();
        commandPorts.set(wireKey, { port, correlation: request.correlation });
        // Backstop the route beyond the command's own deadline (the tracker's release normally frees it
        // first); if no timeoutMs was supplied, fall back to the grace alone.
        const routeTtlMs = (request.timeoutMs ?? 0) + COMMAND_ROUTE_GRACE_MS;
        setTimeout(() => {
          commandPorts.delete(wireKey);
        }, routeTtlMs);
        sendFrameCorr(
          MsgType.COMMAND,
          0,
          wireCorr,
          create(CommandSchema, {
            commandId: request.commandId,
            params,
            groupId: request.groupId ?? '',
          })
        );
        break;
      }
      case 'commandRelease': {
        // The tracker's deadline fired: drop the route so a late server reply is ignored.
        for (const [wire, entry] of commandPorts) {
          if (entry.port === port && entry.correlation === request.correlation) {
            commandPorts.delete(wire);
            break;
          }
        }
        break;
      }
      case 'wsRequest': {
        const wire = ++wsSeq;
        wsPorts.set(wire, {
          port,
          correlation: request.correlation,
          op: request.op,
          resource: request.resource,
          id: request.id,
        });
        // Backstop: drop the routing entry if no WS_RESULT ever arrives (the reply path deletes first).
        setTimeout(() => {
          wsPorts.delete(wire);
        }, WS_REPLY_TIMEOUT_MS);
        const corr = BigInt(wire);
        const { resource, id, name, document } = request;
        switch (request.op) {
          case 'get':
            sendFrameCorr(MsgType.WS_GET, 0, corr, create(WsGetSchema, { resource, id }));
            break;
          case 'put':
            sendFrameCorr(
              MsgType.WS_PUT,
              0,
              corr,
              create(WsPutSchema, { resource, id, name, document })
            );
            break;
          case 'list':
            sendFrameCorr(MsgType.WS_LIST, 0, corr, create(WsListSchema, { resource }));
            break;
          case 'delete':
            sendFrameCorr(MsgType.WS_DELETE, 0, corr, create(WsDeleteSchema, { resource, id }));
            break;
          default:
            break;
        }
        break;
      }
      default:
        break;
    }
  };

  // The token is sent in HELLO to whatever URL connects, so in OIDC mode the worker only honours a
  // window-supplied URL whose origin is on the build-time allowlist — otherwise page/XSS code could
  // point the socket (and thus the token) at an attacker. Dev mode skips this (dev token is benign).
  const wsOriginAllowed = (target: string): boolean => {
    try {
      return allowedWsOrigins.includes(new URL(target).origin);
    } catch {
      return false;
    }
  };

  // Connect once authenticated, after validating the destination origin.
  const oidcConnect = (): void => {
    if (!url) {
      return;
    }
    if (!wsOriginAllowed(url)) {
      expire('unauthenticated', 'connection endpoint not allowed');
      return;
    }
    wantConnected = true; // arm auto-reconnect for transient drops
    openSocket(url);
  };

  // Window handed over a one-time {code, verifier} after the IdP redirect: exchange it for tokens
  // (in the worker — the verifier never round-trips through page code), then connect.
  const startAuthExchange = async (code: string, verifier: string): Promise<void> => {
    if (!oidc) {
      return;
    }
    const epoch = authEpoch;
    broadcastAuth('authenticating');
    try {
      const exchanged = await exchangeCode(oidc, { code, verifier });
      // Logout happened while the exchange was in flight — discard the tokens.
      if (epoch !== authEpoch) {
        return;
      }
      tokens = exchanged;
      // Same invariant as `start`: arm the connection before 'authenticated' is observable, so a
      // synchronous subscribe reaction (fallback's direct port) isn't dropped by the gate.
      wantConnected = true;
      broadcastAuth('authenticated');
      scheduleRefresh();
      oidcConnect();
    } catch (e) {
      if (epoch === authEpoch) {
        broadcastAuth('unauthenticated', errorMessage(e));
      }
    }
  };

  const doLogout = (): void => {
    authEpoch += 1;
    clearRefresh();
    if (socket && socket.readyState === WebSocket.OPEN) {
      sendFrame(MsgType.BYE, 0, create(ByeSchema, { reason: 'logout' }));
    }
    tokens = undefined;
    forgetSession(); // wantConnected=false before close, so onclose won't auto-reconnect
    closedByUs = socket;
    socket?.close();
    broadcastAuth('unauthenticated');
  };

  // Fully detach a window's port: UNSUBSCRIBE every stream it owns (the server must stop paying
  // for a dead window — connection.md §Worker lifecycle), drop its queued-but-unsent requests,
  // purge its correlated reply routes (a late reply must NOT be delivered — in fallback mode the
  // synthetic port's outbound side is the bus, where it could interleave with a recreated port
  // for the same window; Codex !279), reap its link members + window binding (issue #58), and
  // stop fanning status to it. Detach is terminal: handleRequest ignores a detached port. Serves
  // both the `pagehide` portClosing and the fallback host's liveness detach of a silent follower.
  const detachPort = (port: HostPort): void => {
    for (const [subId, owner] of [...subPorts]) {
      if (owner === port) {
        sendFrame(MsgType.UNSUBSCRIBE, subId, create(UnsubscribeSchema, {}));
        subPorts.delete(subId);
        subscriptions.delete(subId);
        confirmedSubs.delete(subId);
        lastSeqBySub.delete(subId);
      }
    }
    for (let i = pending.length - 1; i >= 0; i -= 1) {
      const entry = pending[i];
      if (entry !== undefined && entry.port === port) {
        if (entry.timer !== undefined) {
          clearTimeout(entry.timer);
        }
        pending.splice(i, 1);
      }
    }
    for (const [wire, entry] of [...metadataPorts]) {
      if (entry.port === port) {
        metadataPorts.delete(wire);
      }
    }
    for (const [wire, entry] of [...locatePorts]) {
      if (entry.port === port) {
        locatePorts.delete(wire);
      }
    }
    for (const [wire, entry] of [...refreshPorts]) {
      if (entry.port === port) {
        refreshPorts.delete(wire);
      }
    }
    for (const [wire, entry] of [...rangePorts]) {
      if (entry.port === port) {
        rangePorts.delete(wire);
      }
    }
    for (const [wire, entry] of [...actionParamsPorts]) {
      if (entry.port === port) {
        actionParamsPorts.delete(wire);
      }
    }
    for (const [wire, entry] of [...wsPorts]) {
      if (entry.port === port) {
        wsPorts.delete(wire);
      }
    }
    for (const [wire, entry] of [...commandPorts]) {
      if (entry.port === port) {
        commandPorts.delete(wire);
      }
    }
    linkBus.removePort(port);
    const boundWindow = portWindow.get(port);
    if (boundWindow !== undefined && windowPorts.get(boundWindow) === port) {
      windowPorts.delete(boundWindow); // free the routable id with the full detach (design gate)
    }
    portWindow.delete(port);
    ports.delete(port);
  };

  const handleRequest = (port: HostPort, request: PortRequest): void => {
    // Detach is terminal (Codex !279): a port that announced portClosing (or was TTL-detached by
    // the fallback host) must not recreate state — its handler stays installed on the raw port,
    // so gate on membership. onconnect adds the port before any message can arrive.
    if (!ports.has(port)) {
      return;
    }
    // A takeover re-attach carries the window's APPLIED watermark: adopt it NOW — before the
    // connection gate can queue the request — so the HELLO this host is about to send acks what
    // the windows actually consumed, not a possibly-stale cached snapshot (Codex !280). Max-merge:
    // the cached value may be newer for frames the window had not applied when the leader died.
    if (
      request.type === 'subscribe' &&
      request.reattach === true &&
      request.lastSeq !== undefined &&
      request.lastSeq > (lastSeqBySub.get(request.subId) ?? 0n)
    ) {
      lastSeqBySub.set(request.subId, request.lastSeq);
    }
    switch (request.type) {
      case 'start':
        url = request.url;
        devToken = request.devToken;
        clientApp = request.clientApp ?? clientApp;
        if (request.windowId !== undefined) {
          // Bind this window's identity for link keying (#58) + windowSend routing. FIRST-CLAIM-
          // WINS (layout-manager.md §Cross-window move v1, Codex design gate): an id already live
          // on ANOTHER port cannot be claimed — the late claimant keeps its current (or a fresh
          // synthetic) binding, so it can neither intercept the claimant's point-to-point traffic
          // nor collide its link membership. If a link op raced before `start` (a synthetic id
          // was bound + members created under it) or the window re-identifies, reap those members
          // first so they don't orphan under a key no later op will use.
          const claimedBy = windowPorts.get(request.windowId);
          if (claimedBy === undefined || claimedBy === port) {
            const bound = portWindow.get(port);
            if (bound !== undefined && bound !== request.windowId) {
              linkBus.removePort(port);
              windowPorts.delete(bound);
            }
            portWindow.set(port, request.windowId);
            windowPorts.set(request.windowId, port);
          } else {
            // Rejected claim: bind a REAL synthetic id now (not left unbound), so this window
            // still links and routes under an identity that collides with nothing.
            windowIdOf(port);
          }
          // Confirm the EFFECTIVE identity — under first-claim-wins it may be a synthetic
          // fallback, and the client must self-identify by what the host actually bound.
          port.postMessage({ kind: 'windowBound', windowId: windowIdOf(port) });
        }
        // INVARIANT: `wantConnected` is armed BEFORE `broadcastAuth('authenticated')` fires. On
        // the leader-fallback path port delivery is SYNCHRONOUS (host-port.ts), so a window that
        // reacts to 'authenticated' by subscribing re-enters handleRequest mid-`start` — with the
        // old order the connection gate silently dropped that subscribe (caught by the fallback
        // e2e; invisible over an async MessagePort, where reactions land in a later task).
        if (!oidc) {
          // Dev mode (no IdP): the dev-profile server accepts the dev token; no login screen.
          wantConnected = true; // arm auto-reconnect for transient drops
          openSocket(url);
          broadcastAuth('authenticated');
        } else if (tokens) {
          // OIDC mode, already authenticated (this window after exchange, or a sibling window that
          // authenticated this shared worker) — connect straight away (origin-checked; a failed
          // origin check expires the session, which clears wantConnected again).
          wantConnected = true;
          broadcastAuth('authenticated');
          oidcConnect();
        } else {
          // OIDC mode, no token yet: wait for the window to drive login + hand over a code.
          broadcastAuth('unauthenticated');
        }
        return;
      case 'authExchange':
        void startAuthExchange(request.code, request.verifier);
        return;
      case 'logout':
        doLogout();
        return;
      case 'forceReconnect':
        // Drop the socket to exercise reconnect + resume (diagnostics / the kill-and-resume gate).
        // onclose schedules the backoff reconnect while wantConnected; HELLO.resume replays the buffer.
        closedByUs = socket;
        socket?.close();
        return;
      case 'command':
        // Commands never queue or auto-retry (R12): send only on a ready socket, else report
        // unknown-outcome immediately so the caller decides whether to resubmit.
        if (wantConnected && ready && socket) {
          processRequest(port, request);
        } else {
          port.postMessage({ kind: 'commandDisconnected', correlation: request.correlation });
        }
        return;
      case 'commandRelease':
        processRequest(port, request); // idempotent route cleanup, safe in any connection state
        return;
      case 'actionParams':
        // Never queues, for the same reason a LOCATE does not: a buffered request would answer a
        // gesture the user has long since abandoned. No owner-scoping though — unlike LOCATE and
        // RANGE this addresses no subscription, so there is no sub_id for a peer window to hold.
        //
        // Disconnected replies ERROR, not `unsupported`: the server's capability is unknown while
        // there is no session, and "the deployment does not have this feature" is a claim that would
        // silently downgrade the surface instead of failing it closed.
        if (wantConnected && ready && socket) {
          processRequest(port, request);
        } else {
          port.postMessage({
            kind: 'actionParams',
            correlation: request.correlation,
            outcome: 'error',
            defaults: {},
            options: {},
            code: 'ACTION_PARAMS_DISCONNECTED',
            message: 'not connected',
          });
        }
        return;
      case 'locate':
        // A type-ahead LOCATE never queues — a buffered query would answer a stale keystroke after a
        // reconnect. Send only on a ready socket AND only for a sub_id THIS window owns (a SharedWorker
        // serves many windows: another window must not query — nor receive an answer for — a subscription
        // it doesn't hold). Otherwise reply found=false at once so the caller keeps its loaded-window scan.
        if (wantConnected && ready && socket && subPorts.get(request.subId) === port) {
          processRequest(port, request);
        } else {
          port.postMessage({
            kind: 'located',
            correlation: request.correlation,
            found: false,
            index: 0,
            key: '',
          });
        }
        return;
      case 'range':
        // Same owner-scoping as LOCATE (#53 slice 2): a RANGE never queues (a buffered query would answer a
        // stale gesture after reconnect), sends only on a ready socket, and ONLY for a sub_id THIS window
        // owns — a peer window must neither query nor receive an answer for a subscription it doesn't hold.
        // Otherwise reply resolved=false at once so the caller keeps a single-select.
        if (wantConnected && ready && socket && subPorts.get(request.subId) === port) {
          processRequest(port, request);
        } else {
          port.postMessage({
            kind: 'ranged',
            correlation: request.correlation,
            resolved: false,
            keys: [],
            truncated: false,
            spanCount: 0,
          });
        }
        return;
      case 'actionLog':
      case 'clientMetrics':
        // Telemetry accumulates in its own bounded rings independent of connection state — buffer
        // across the pre-login window and reconnect backoff, drain on the next OPEN socket. Never
        // routed through the pending queue (it must not be lost on logout/expiry, nor block on auth).
        processRequest(port, request);
        return;
      case 'linkJoin':
        // Panel linking is client-only (ADR-0016): handled regardless of connection state — it touches
        // no socket and must work whether or not a session is up (e.g. while reconnecting). The window's
        // identity comes from its port binding (not the message), so members key by (windowId, panelId).
        linkBus.join(windowIdOf(port), request.panelId, request.channel, port);
        return;
      case 'linkLeave':
        if (request.channel === undefined) {
          linkBus.leave(windowIdOf(port), request.panelId);
        } else {
          linkBus.leaveChannel(windowIdOf(port), request.panelId, request.channel);
        }
        return;
      case 'linkBroadcast':
        linkBus.broadcast(
          windowIdOf(port),
          request.panelId,
          request.channel,
          request.context,
          request.cause
        );
        return;
      case 'linkEvent':
        // The non-retained class (ADR-0032). A window running NEW code against an OLDER worker or
        // leader falls into `default: break;` below and its events vanish silently — the stale-bundle
        // hazard #121 tracks. Recorded here so the event log is never the only signal that linking
        // works; a link that fires a reaction still proves the bus.
        linkBus.event(windowIdOf(port), request.panelId, request.channel, request.context);
        return;
      case 'portClosing':
        // The window is going away (its `pagehide`, non-bfcache — or, in leader-fallback mode, the
        // host detaching a follower whose liveness pings stopped). Full detach, per connection.md
        // §Worker lifecycle + §Follower liveness.
        detachPort(port);
        return;
      case 'reattachDone':
        // End-of-replay marker consumed by the fallback barrier (fallback.ts), not by the host.
        return;
      case 'windowBroadcast': {
        // Fan the opaque payload to every OTHER window (layout-manager.md §Multi-window v2) —
        // the broadcast sibling of windowSend; same opacity + pre-gate handling.
        const fromWindowId = windowIdOf(port);
        for (const other of ports) {
          if (other !== port) {
            other.postMessage({ kind: 'windowMessage', fromWindowId, payload: request.payload });
          }
        }
        return;
      }
      case 'windowSend': {
        // Point-to-point cross-window routing (layout-manager.md §Cross-window move v1): deliver
        // the OPAQUE payload to the target window's port via the reverse index only — an unknown
        // target is a silent drop (the sender's own timeout is the failure signal). Client-only:
        // handled before the connection gate, works while disconnected.
        const target = windowPorts.get(request.targetWindowId);
        target?.postMessage({
          kind: 'windowMessage',
          fromWindowId: windowIdOf(port),
          payload: request.payload,
        });
        return;
      }
      default:
        break;
    }
    // Drop data requests unless we want a live connection. This covers the pre-login window AND the
    // gap between logout/expiry (which sets wantConnected=false synchronously) and the async socket
    // close — so a stray post-logout subscribe can't repopulate the just-forgotten session state.
    if (!wantConnected) {
      return;
    }
    // Otherwise buffer until the handshake (WELCOME/RESUMED) completes, then flush in order. We buffer
    // even while socketless (during reconnect backoff): wantConnected guarantees a reconnect is
    // scheduled, and dropping here would lose a sort/expand change made mid-outage — the remembered
    // spec would then re-subscribe stale tree state (full-state SUBSCRIBE_UPDATE, doc 08 T19).
    if (ready) {
      processRequest(port, request);
    } else {
      const entry: {
        port: HostPort;
        request: PortRequest;
        timer?: ReturnType<typeof setTimeout>;
        expiresAt?: number;
      } = {
        port,
        request,
      };
      if (request.type === 'wsRequest') {
        // Bound a queued WS_* request's lifetime so a slow reconnect can't flush it AFTER the caller's own
        // timeout — a WS_PUT/WS_DELETE would otherwise mutate server state after perceived failure (#96).
        // Two guards: an absolute `expiresAt` flushPending re-checks (a reconnect settling after the
        // deadline but before the timer task runs still won't stale-send), and the timer for prompt
        // rejection when no reconnect comes. Both are idempotent (the entry is removed first).
        const { correlation } = request;
        entry.expiresAt = Date.now() + WS_QUEUE_TIMEOUT_MS;
        entry.timer = setTimeout(() => {
          const index = pending.indexOf(entry);
          if (index >= 0) {
            pending.splice(index, 1);
            port.postMessage({
              kind: 'wsError',
              correlation,
              code: ErrorCode.UNSPECIFIED,
              message: 'request abandoned before send',
            });
          }
        }, WS_QUEUE_TIMEOUT_MS);
      }
      pending.push(entry);
    }
  };

  // Leader-fallback takeover seeding (connection.md §Host state seam): adopt the incumbent's
  // session before any port attaches, so the replayed `start` reconnects with the cached resume
  // token + watermarks (per-sub RESUMED verdict) under the seeded custody set. No snapshot ⇒
  // fail closed: OIDC has no tokens (login required), dev mode starts fresh — spec'd behaviour.
  const seed = options.initialState;
  if (seed !== undefined) {
    sessionId = seed.sessionId;
    resumeToken = seed.resumeToken;
    heartbeatMs = seed.heartbeatMs > 0 ? seed.heartbeatMs : DEFAULT_HEARTBEAT_MS;
    capabilities = [...seed.capabilities];
    for (const [subId, value] of Object.entries(seed.lastSeqBySub)) {
      lastSeqBySub.set(Number(subId), value);
    }
    // A seeded session was already welcomed once: if the reconnect lands on a fresh WELCOME
    // (resume not honoured), the stale watermarks must be cleared like any post-session WELCOME.
    everWelcomed = resumeToken !== undefined;
    if (seed.tokens !== undefined) {
      tokens = { ...seed.tokens };
      scheduleRefresh();
    }
    auth = { kind: 'auth', state: seed.authState };
  }

  scope.onconnect = (event: HostConnectEvent): void => {
    const port = event.ports[0];
    if (!port) {
      return;
    }
    ports.add(port);
    port.onmessage = (message: { data: unknown }): void => {
      handleRequest(port, message.data as PortRequest);
    };
    port.start();
    port.postMessage(status);
    port.postMessage(auth);
    // Replay the session's notification backlog to the late-attaching window, backfill-flagged
    // (panel-only): a window opened mid-session converges with the others; the store's id-dedupe
    // makes the replay idempotent (doc 08 §Notification recovery, #51).
    for (const message of notificationBacklog) {
      port.postMessage({ ...message, backfill: true });
    }
  };
}

function errorMessage(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

function subscribePayload(spec: SubscribeSpec): ReturnType<typeof create> {
  return create(SubscribeSchema, {
    source: { case: 'tableRef', value: spec.tableRef },
    sort: (spec.sort ?? []).map((s) => ({
      column: s.column,
      dir: s.dir === 'desc' ? SortDir.DESC : SortDir.ASC,
    })),
    viewport: { first: spec.first ?? 0, last: spec.last ?? 49 },
    cadenceMs: spec.cadenceMs ?? 100,
    // Tree view (absent ⇒ flat). The descriptor + the current expand set ride every (re)subscribe so a
    // GAP/fresh-session re-snapshot restores the tree at the same expansion (doc 08 §resume).
    hierarchyExpand: spec.hierarchyExpand ?? [],
    hierarchy: spec.hierarchyParentKey ? { parentKey: spec.hierarchyParentKey } : undefined,
    // Membership filter (tables.md T8); rides every (re)subscribe so the window restores filtered.
    filter: spec.filter ?? '',
    // The SCOPE (SWP 1.18, ADR-0035). Rides every (re)subscribe for the same reason the filter does:
    // a GAP or fresh-session re-subscribe must come back to the SAME data, and for a scoped table
    // "the same data" is the scope, not the window.
    params: scopeParams(spec.params),
  });
}

/**
 * A scope's values as wire `FieldValue`s.
 *
 * A number becomes `int64Value` and anything else `stringValue`. That is deliberately narrow: a scope
 * value is a key-column value, and every param type a table may declare is a scalar the server
 * coerces against the DECLARED type on arrival. Guessing more precisely here would put the client in
 * the business of deciding types it cannot see, which is how the two ends of one rule start to
 * disagree — the server has the declaration and does the coercion.
 */
function scopeParams(
  params: Readonly<Record<string, string | number>> | undefined
): Record<string, FieldValue> {
  const out: Record<string, FieldValue> = {};
  for (const [name, value] of Object.entries(params ?? {})) {
    out[name] =
      typeof value === 'number'
        ? create(FieldValueSchema, { value: { case: 'int64Value', value: BigInt(value) } })
        : create(FieldValueSchema, { value: { case: 'stringValue', value } });
  }
  return out;
}

function decodeDelta(delta: Delta): DecodedDelta {
  return {
    upserts: delta.upserts.map(decodeRow),
    patches: delta.patches.map(decodeRow),
    deletes: delta.deletes.map((r) => ({ index: r.index, key: r.key })),
    moves: delta.moves.map((m) => ({ fromIndex: m.fromIndex, toIndex: m.toIndex, key: m.key })),
    totalRows: Number(delta.totalRows),
  };
}

function decodeRow(row: Row): DecodedRow {
  const fields: Record<string, FieldVal> = {};
  for (const [column, value] of Object.entries(row.fields)) {
    fields[column] = decodeFieldValue(value);
  }
  return { index: row.index, key: row.key, fields };
}

function decodeFieldValue(fv: FieldValue): FieldVal {
  switch (fv.value.case) {
    case 'stringValue':
    case 'decimalValue':
    case 'enumValue':
      return fv.value.value;
    case 'int64Value':
    case 'timestampMicros':
      return Number(fv.value.value);
    case 'float64Value':
    case 'boolValue':
      return fv.value.value;
    case 'bytesValue':
      return fv.value.value;
    default:
      return '';
  }
}

/** The wire outcome as the window tier's string union; an unknown value is treated as cancelled. */
function refreshOutcome(outcome: RefreshOutcome | undefined): RefreshResult {
  switch (outcome) {
    case RefreshOutcome.APPLIED:
      return 'applied';
    case RefreshOutcome.RATE_LIMITED:
      return 'rateLimited';
    case RefreshOutcome.NOT_REFRESHABLE:
      return 'notRefreshable';
    case RefreshOutcome.NOT_READY:
      return 'notReady';
    case RefreshOutcome.UNKNOWN_SUBSCRIPTION:
      return 'unknownSubscription';
    case RefreshOutcome.SOURCE_FAILED:
      return 'sourceFailed';
    default:
      // Includes UNSPECIFIED: an answer we cannot read is not an answer, and `cancelled` is the
      // outcome that says "this did not happen" without claiming to know why.
      return 'cancelled';
  }
}

function toSubStatus(tableStatus: TableStatus): SubStatus {
  const detail = tableStatus.detail || undefined;
  switch (tableStatus.health) {
    case TableHealth.STALE:
      return { state: 'stale', detail };
    case TableHealth.ERROR:
      return { state: 'error', detail };
    default:
      return { state: 'live', detail };
  }
}
