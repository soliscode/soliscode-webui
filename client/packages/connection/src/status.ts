/** Connection status fanned from the worker to every window. */
export interface ConnStatus {
  state: 'connecting' | 'connected' | 'disconnected';
  sessionId?: string;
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

/** Source health for a subscription's table. */
export interface SubStatus {
  state: 'live' | 'stale' | 'error';
  detail?: string;
}

/** Messages a window port sends to the worker. */
export type PortRequest =
  | { type: 'start'; url: string }
  | { type: 'subscribe'; subId: number; spec: SubscribeSpec }
  | { type: 'subscribeUpdate'; subId: number; sort: SortSpec[] }
  | { type: 'viewport'; subId: number; first: number; last: number }
  | { type: 'unsubscribe'; subId: number };

/**
 * Subscription-scoped messages the worker posts back to the owning port. Connection status stays a
 * bare {@link ConnStatus}; these carry a `kind` discriminator so the window can tell them apart.
 */
export type SubMessage =
  | { kind: 'subscribed'; subId: number; schema: DecodedColumn[]; totalRows: number }
  | { kind: 'delta'; subId: number; delta: DecodedDelta }
  | { kind: 'reject'; subId: number; code: number; message: string }
  | { kind: 'tableStatus'; subId: number; status: SubStatus };
