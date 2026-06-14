/**
 * SharedWorker connection core (M0 walking skeleton, doc 14 task 3). Owns a single WebSocket
 * shared across all windows, completes the SWP handshake (HELLO ⇒ WELCOME), runs PING
 * heartbeats, and fans connection status to every connected window port. The full design
 * (reconnect/resume, token custody, subscription registry) lands in M1/M2 — see
 * docs/design/components/frontend/connection.md.
 *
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
  type Welcome,
} from '@soliscode/protocol';

import { DEFAULT_HEARTBEAT_MS, type ConnStatus } from './status.js';

type SharedWorkerScope = {
  onconnect: ((event: MessageEvent) => void) | null;
};

export function runConnectionWorker(scope: SharedWorkerScope): void {
  const ports = new Set<MessagePort>();
  let socket: WebSocket | undefined;
  let status: ConnStatus = { state: 'disconnected' };
  let seq = 0n;
  let heartbeat: ReturnType<typeof setInterval> | undefined;

  const broadcast = (next: ConnStatus): void => {
    status = next;
    for (const port of ports) {
      port.postMessage(status);
    }
  };

  const sendPing = (ws: WebSocket): void => {
    if (ws.readyState !== WebSocket.OPEN) {
      return;
    }
    seq += 1n;
    ws.send(
      encodeProto({
        seq,
        type: MsgType.PING,
        subId: 0,
        correlation: 0n,
        payload: create(PingSchema, { ts: BigInt(Date.now()) }),
      })
    );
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

    ws.onmessage = (event: MessageEvent): void => {
      const frame = decodeProto(new Uint8Array(event.data as ArrayBuffer));
      if (frame.type === MsgType.WELCOME) {
        const welcome = frame.payload as Welcome | undefined;
        broadcast({ state: 'connected', sessionId: welcome?.sessionId });
        const intervalMs = welcome?.heartbeatMs ?? DEFAULT_HEARTBEAT_MS;
        heartbeat ??= setInterval(() => {
          sendPing(ws);
        }, intervalMs);
      }
    };

    ws.onclose = (): void => {
      socket = undefined;
      if (heartbeat) {
        clearInterval(heartbeat);
        heartbeat = undefined;
      }
      broadcast({ state: 'disconnected' });
    };
  };

  scope.onconnect = (event: MessageEvent): void => {
    const port = event.ports[0];
    if (!port) {
      return;
    }
    ports.add(port);
    port.onmessage = (message: MessageEvent): void => {
      // Port input is untyped at runtime — validate before acting.
      const request = message.data as { type?: string; url?: string };
      if (request.type === 'start' && typeof request.url === 'string') {
        openSocket(request.url);
      }
    };
    port.start();
    port.postMessage(status);
  };
}
