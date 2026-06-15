/**
 * SharedWorker connection core (doc 14 tasks 3 + 7). Owns a single WebSocket shared across all
 * windows: completes the SWP handshake (HELLO ⇒ WELCOME), runs PING heartbeats, fans connection
 * status to every window port, and routes subscription traffic — SUBSCRIBE/VIEWPORT/UNSUBSCRIBE
 * out, SUBSCRIBED/DELTA/SUBSCRIBE_REJECT/TABLE_STATUS decoded and posted back to the owning port.
 * Protobuf decode runs only here, never on a window main thread (L3).
 *
 * Reconnect/resume and token custody land in M2 — see docs/design/components/frontend/connection.md.
 * Hosted by a per-app SharedWorker entry that calls `runConnectionWorker(self)`.
 */
import { create } from '@bufbuild/protobuf';
import {
  decodeProto,
  encodeProto,
  HelloSchema,
  MsgType,
  PingSchema,
  PROTOCOL_VERSION_MAJOR,
  PROTOCOL_VERSION_MINOR,
  SortDir,
  SubscribeSchema,
  SubscribeUpdateSchema,
  TableHealth,
  UnsubscribeSchema,
  ViewportUpdateSchema,
  type Delta,
  type FieldValue,
  type Row,
  type SubscribeReject,
  type Subscribed,
  type TableStatus,
  type Welcome,
} from '@soliscode/protocol';

import {
  DEFAULT_HEARTBEAT_MS,
  type ConnStatus,
  type DecodedColumn,
  type DecodedDelta,
  type DecodedRow,
  type FieldVal,
  type PortRequest,
  type SubMessage,
  type SubscribeSpec,
  type SubStatus,
} from './status.js';

type SharedWorkerScope = {
  onconnect: ((event: MessageEvent) => void) | null;
};

export function runConnectionWorker(scope: SharedWorkerScope): void {
  const ports = new Set<MessagePort>();
  const subPorts = new Map<number, MessagePort>();
  const pending: Array<{ port: MessagePort; request: PortRequest }> = [];
  let socket: WebSocket | undefined;
  let status: ConnStatus = { state: 'disconnected' };
  let seq = 0n;
  let ready = false;
  let heartbeat: ReturnType<typeof setInterval> | undefined;

  const broadcast = (next: ConnStatus): void => {
    status = next;
    for (const port of ports) {
      port.postMessage(status);
    }
  };

  const sendFrame = (type: MsgType, subId: number, payload: ReturnType<typeof create>): void => {
    if (!socket || socket.readyState !== WebSocket.OPEN) {
      return;
    }
    seq += 1n;
    socket.send(encodeProto({ seq, type, subId, correlation: 0n, payload }));
  };

  const sendPing = (): void => {
    sendFrame(MsgType.PING, 0, create(PingSchema, { ts: BigInt(Date.now()) }));
  };

  const routeInbound = (subId: number, message: SubMessage): void => {
    const port = subPorts.get(subId);
    if (port) {
      port.postMessage(message);
    }
  };

  const onMessage = (event: MessageEvent): void => {
    const frame = decodeProto(new Uint8Array(event.data as ArrayBuffer));
    switch (frame.type) {
      case MsgType.WELCOME: {
        const welcome = frame.payload as Welcome | undefined;
        broadcast({ state: 'connected', sessionId: welcome?.sessionId });
        const intervalMs = welcome?.heartbeatMs ?? DEFAULT_HEARTBEAT_MS;
        heartbeat ??= setInterval(() => {
          sendPing();
        }, intervalMs);
        // Handshake complete: flush subscription requests buffered before the socket was ready.
        ready = true;
        const queued = pending.splice(0);
        for (const item of queued) {
          processRequest(item.port, item.request);
        }
        break;
      }
      case MsgType.SUBSCRIBED: {
        const sub = frame.payload as Subscribed;
        const schema: DecodedColumn[] = sub.schema.map((c) => ({ id: c.id, type: c.type }));
        routeInbound(frame.subId, {
          kind: 'subscribed',
          subId: frame.subId,
          schema,
          totalRows: Number(sub.totalRows),
        });
        break;
      }
      case MsgType.DELTA:
        routeInbound(frame.subId, {
          kind: 'delta',
          subId: frame.subId,
          delta: decodeDelta(frame.payload as Delta),
        });
        break;
      case MsgType.SUBSCRIBE_REJECT: {
        const reject = frame.payload as SubscribeReject;
        routeInbound(frame.subId, {
          kind: 'reject',
          subId: frame.subId,
          code: reject.code,
          message: reject.message,
        });
        // Reject is terminal — release the routing entry.
        subPorts.delete(frame.subId);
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
      default:
        break;
    }
  };

  const openSocket = (url: string): void => {
    if (socket) {
      return;
    }
    broadcast({ state: 'connecting' });
    const ws = new WebSocket(url);
    ws.binaryType = 'arraybuffer';
    socket = ws;

    ws.onopen = (): void => {
      seq += 1n;
      ws.send(
        encodeProto({
          seq,
          type: MsgType.HELLO,
          subId: 0,
          correlation: 0n,
          payload: create(HelloSchema, {
            token: 'dev',
            proto: { major: PROTOCOL_VERSION_MAJOR, minor: PROTOCOL_VERSION_MINOR },
            client: { app: 'dev-harness', ver: '0.1.0' },
          }),
        })
      );
    };

    ws.onmessage = onMessage;

    ws.onclose = (): void => {
      socket = undefined;
      ready = false;
      subPorts.clear();
      pending.length = 0;
      if (heartbeat) {
        clearInterval(heartbeat);
        heartbeat = undefined;
      }
      broadcast({ state: 'disconnected' });
    };
  };

  const processRequest = (port: MessagePort, request: PortRequest): void => {
    switch (request.type) {
      case 'subscribe':
        subPorts.set(request.subId, port);
        sendFrame(MsgType.SUBSCRIBE, request.subId, subscribePayload(request.spec));
        break;
      case 'subscribeUpdate':
        sendFrame(
          MsgType.SUBSCRIBE_UPDATE,
          request.subId,
          create(SubscribeUpdateSchema, {
            sort: request.sort.map((s) => ({
              column: s.column,
              dir: s.dir === 'desc' ? SortDir.DESC : SortDir.ASC,
            })),
          })
        );
        break;
      case 'viewport':
        sendFrame(
          MsgType.VIEWPORT,
          request.subId,
          create(ViewportUpdateSchema, { viewport: { first: request.first, last: request.last } })
        );
        break;
      case 'unsubscribe':
        sendFrame(MsgType.UNSUBSCRIBE, request.subId, create(UnsubscribeSchema, {}));
        subPorts.delete(request.subId);
        break;
      default:
        break;
    }
  };

  const handleRequest = (port: MessagePort, request: PortRequest): void => {
    if (request.type === 'start') {
      openSocket(request.url);
      return;
    }
    // Subscription requests buffer until the handshake (WELCOME) completes, then flush in order.
    // Only buffer while a socket is actually awaiting WELCOME; with no socket, drop (no stale
    // replay on a later reconnect — re-subscription is the caller's job in M2).
    if (ready) {
      processRequest(port, request);
    } else if (socket) {
      pending.push({ port, request });
    }
  };

  scope.onconnect = (event: MessageEvent): void => {
    const port = event.ports[0];
    if (!port) {
      return;
    }
    ports.add(port);
    port.onmessage = (message: MessageEvent): void => {
      handleRequest(port, message.data as PortRequest);
    };
    port.start();
    port.postMessage(status);
  };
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
  });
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
