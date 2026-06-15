/**
 * Window-side connection client (doc 14 tasks 3 + 7): attaches to the app's SharedWorker, surfaces
 * connection status, and opens subscriptions. The container supplies the already-constructed
 * `SharedWorker` so this package owns no worker-URL/bundling concern. Connection status arrives as a
 * bare {@link ConnStatus}; subscription traffic arrives as {@link SubMessage} (tagged with `kind`).
 */
import type {
  ConnStatus,
  DecodedColumn,
  DecodedDelta,
  PortRequest,
  SortSpec,
  SubMessage,
  SubscribeSpec,
  SubStatus,
} from './status.js';

export interface SubscribedInfo {
  schema: DecodedColumn[];
  totalRows: number;
}

export interface SubscribeRejection {
  code: number;
  message: string;
}

/** A live subscription: callbacks for its frames plus viewport/teardown controls. */
export interface SubscriptionChannel {
  readonly subId: number;
  onSubscribed(cb: (info: SubscribedInfo) => void): () => void;
  onDelta(cb: (delta: DecodedDelta) => void): () => void;
  onReject(cb: (rejection: SubscribeRejection) => void): () => void;
  onStatus(cb: (status: SubStatus) => void): () => void;
  setViewport(first: number, last: number): void;
  updateSort(sort: SortSpec[]): void;
  unsubscribe(): void;
}

export interface ConnectionClient {
  onStatus(cb: (s: ConnStatus) => void): () => void;
  status(): ConnStatus;
  subscribe(spec: SubscribeSpec): SubscriptionChannel;
}

interface ChannelInternals {
  dispatch: (message: SubMessage) => void;
}

export function createConnectionClient(worker: SharedWorker, url: string): ConnectionClient {
  const port = worker.port;
  let current: ConnStatus = { state: 'connecting' };
  const statusListeners = new Set<(s: ConnStatus) => void>();
  const channels = new Map<number, ChannelInternals>();

  // v1: allocate sub ids client-side from a random base + counter, unique-enough across the few
  // windows sharing one worker. Production allocates them worker-side (connection.md registry).
  const idBase = Math.floor(Math.random() * 1_000_000) * 1000;
  let idCounter = 0;

  const send = (request: PortRequest): void => {
    port.postMessage(request);
  };

  port.onmessage = (event: MessageEvent): void => {
    const data = event.data as ConnStatus | SubMessage;
    if ('kind' in data) {
      channels.get(data.subId)?.dispatch(data);
      return;
    }
    current = data;
    for (const cb of statusListeners) {
      cb(current);
    }
  };
  port.start();
  send({ type: 'start', url });

  const subscribe = (spec: SubscribeSpec): SubscriptionChannel => {
    const subId = idBase + ++idCounter;
    const subscribedCbs = new Set<(info: SubscribedInfo) => void>();
    const deltaCbs = new Set<(delta: DecodedDelta) => void>();
    const rejectCbs = new Set<(rejection: SubscribeRejection) => void>();
    const statusCbs = new Set<(status: SubStatus) => void>();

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
      onStatus(cb) {
        statusCbs.add(cb);
        return () => statusCbs.delete(cb);
      },
      setViewport(first, last) {
        send({ type: 'viewport', subId, first, last });
      },
      updateSort(sort) {
        send({ type: 'subscribeUpdate', subId, sort });
      },
      unsubscribe() {
        send({ type: 'unsubscribe', subId });
        channels.delete(subId);
      },
    };

    const dispatch = (message: SubMessage): void => {
      switch (message.kind) {
        case 'subscribed':
          for (const cb of subscribedCbs) {
            cb({ schema: message.schema, totalRows: message.totalRows });
          }
          break;
        case 'delta':
          for (const cb of deltaCbs) {
            cb(message.delta);
          }
          break;
        case 'reject':
          for (const cb of rejectCbs) {
            cb({ code: message.code, message: message.message });
          }
          // Reject is terminal — release the channel.
          channels.delete(subId);
          break;
        case 'tableStatus':
          for (const cb of statusCbs) {
            cb(message.status);
          }
          break;
        default:
          break;
      }
    };

    channels.set(subId, { dispatch });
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
    subscribe,
  };
}
