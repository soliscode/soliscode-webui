/** Connection status fanned from the worker to every window (M0 skeleton). */
export interface ConnStatus {
  state: 'connecting' | 'connected' | 'disconnected';
  sessionId?: string;
}

/** Messages a window port sends to the worker. */
export type PortRequest = { type: 'start'; url: string };

export const DEFAULT_HEARTBEAT_MS = 5000;
