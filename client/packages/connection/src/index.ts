export {
  createConnectionClient,
  type ConnectionClient,
  type ConnectionOptions,
  type MetadataResult,
  type SubscriptionChannel,
  type ActionParamsRequest,
  type ActionParamsResult,
  type LocatedResult,
  type RangedResult,
  type SubscribedInfo,
  type SubscribeRejection,
  type ResourceClient,
  type ResourceEntry,
  type WorkspaceClient,
  type WorkspaceEntry,
  type LinkBus,
} from './client.js';
export {
  coldPaintSupport,
  type ConnStatus,
  type AuthMessage,
  type AuthState,
  type MetadataMessage,
  type MetadataFailedMessage,
  type ConnFailure,
  type MetadataUpdateMessage,
  type PortRequest,
  type SubMessage,
  type SubscribeSpec,
  type SortSpec,
  type DecodedDelta,
  type DecodedRow,
  type DecodedColumn,
  type FieldVal,
  type SubStatus,
  type SubscriptionState,
  type RefreshResult,
  INITIAL_SUBSCRIPTION_STATE,
  type CommandValue,
  type CommandMessage,
  type CommandFieldErrorData,
  type NotificationMessage,
  type NotificationActionData,
  type NotificationSeverity,
  type ChannelId,
  type Context,
  type HostChangedMessage,
  type LinkContextMessage,
  type WindowBoundMessage,
  type WindowMessage,
  DEFAULT_HEARTBEAT_MS,
  TIMESTAMP_COLUMN_TYPE,
  DECIMAL_COLUMN_TYPE,
  INT64_COLUMN_TYPE,
} from './status.js';
export { resolveSwpGateway, type SwpGateway } from './swp-gateway.js';
export { LinkBusCore, CHANNEL_NONE, type LinkPort } from './link-bus.js';
export {
  buildAuthorizeUrl,
  buildLogoutUrl,
  createPkcePair,
  discover,
  exchangeCode,
  randomToken,
  refreshTokens,
  type OidcConfig,
  type PkcePair,
  type TokenSet,
} from './auth.js';
export {
  PanelStore,
  type PanelRow,
  type SeriesBinding,
  type PanelStoreStatus,
} from './panel-store.js';
export {
  createFrameScheduler,
  type FrameScheduler,
  type FrameMember,
  type FrameSchedulerOptions,
  type Raf,
  type Clock,
} from './frame-scheduler.js';
export {
  SeriesBuffer,
  lttb,
  type SeriesPoint,
  type SeriesBufferOptions,
  type SeriesRange,
} from './series-buffer.js';
export {
  runConnectionWorker,
  type ConnectionWorkerOptions,
  type HostSnapshot,
} from './worker-core.js';
export {
  directPortPair,
  type HostConnectEvent,
  type HostPort,
  type HostScope,
} from './host-port.js';
export {
  BUS_CHANNEL_NAME,
  BUS_VERSION,
  LEADER_LOCK_NAME,
  TO_ALL,
  createLeaderElection,
  type BusChannel,
  type BusControl,
  type BusEnvelope,
  type ElectionRole,
  type EpochStore,
  type LeaderElection,
  type LeaderElectionOptions,
  type LockManagerLike,
} from './leader-election.js';
export {
  FOLLOWER_PING_INTERVAL_MS,
  FOLLOWER_TTL_INTERVALS,
  startLeaderHost,
  type LeaderHost,
  type LeaderHostOptions,
} from './leader-host.js';
export {
  EPOCH_STORAGE_KEY,
  TAKEOVER_BARRIER_MS,
  createFallbackConnection,
  type FallbackConnection,
  type FallbackConnectionOptions,
} from './fallback.js';
export {
  selectConnectionHost,
  type ConnectionHostSelection,
  type SelectConnectionHostOptions,
} from './select-host.js';
export {
  createTelemetryCollector,
  type TelemetrySink,
  type TelemetryGauges,
  type TelemetryCollectorOptions,
} from './telemetry.js';
// CommandTracker moved to @soliscode/data (data-layer.md; Codex M5.19 review, #19) — forms depend on
// the data layer, not connection directly. The raw command transport stays here (client.submitCommand).
export { onNextFrame, FRAME_FALLBACK_MS, type Raf as FrameRaf } from './frame-wakeup.js';
