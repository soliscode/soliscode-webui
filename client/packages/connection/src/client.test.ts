import { describe, expect, it, vi } from 'vitest';

import type { OidcConfig } from './auth.js';
import { createConnectionClient } from './client.js';
import type {
  AuthMessage,
  ConnStatus,
  Context,
  DecodedDelta,
  LinkContextMessage,
  ActionParamsMessage,
  LocatedMessage,
  MetadataFailedMessage,
  MetadataMessage,
  PortRequest,
  RangedMessage,
  SubMessage,
  WsResultMessage,
  WsErrorMessage,
} from './status.js';

// Fake SharedWorker/MessagePort — the window client is pure message-passing, no browser needed.
/** The ACTION_PARAMS_GET port request a test just caused, so its deadline can be asserted. */
function actionParamsRequest(
  sent: unknown[]
): Extract<PortRequest, { type: 'actionParams' }> | undefined {
  return sent.find(
    (m): m is Extract<PortRequest, { type: 'actionParams' }> =>
      (m as PortRequest).type === 'actionParams'
  );
}

function fakeWorker(): { worker: SharedWorker; emit: (data: unknown) => void; sent: unknown[] } {
  const sent: unknown[] = [];
  let onmessage: ((e: MessageEvent) => void) | null = null;
  const port = {
    start: vi.fn(),
    postMessage: (m: unknown) => sent.push(m),
    set onmessage(cb: ((e: MessageEvent) => void) | null) {
      onmessage = cb;
    },
    get onmessage() {
      return onmessage;
    },
  };
  const worker = { port } as unknown as SharedWorker;
  const emit = (data: unknown): void => onmessage?.({ data } as MessageEvent);
  return { worker, emit, sent };
}

function decoded(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}

const OIDC: OidcConfig = {
  authorizationEndpoint: 'https://idp.test/auth',
  tokenEndpoint: 'https://idp.test/token',
  endSessionEndpoint: 'https://idp.test/logout',
  clientId: 'webui',
  redirectUri: 'https://app.test/callback',
  postLogoutRedirectUri: 'https://app.test/',
};

const PKCE_KEY = 'swp.oidc.pkce';

function fakeStorage(initial: Record<string, string> = {}): Storage {
  const map = new Map(Object.entries(initial));
  return {
    getItem: (k: string) => map.get(k) ?? null,
    setItem: (k: string, v: string) => void map.set(k, v),
    removeItem: (k: string) => void map.delete(k),
    clear: () => {
      map.clear();
    },
    key: (i: number) => [...map.keys()][i] ?? null,
    get length() {
      return map.size;
    },
  };
}

function fakeLocation(href: string) {
  return { href, assign: vi.fn<(url: string) => void>() };
}

describe('createConnectionClient', () => {
  it('sends a start request with the URL and reports status updates', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://localhost:8080/swp');

    const start = sent.find(
      (m): m is Extract<PortRequest, { type: 'start' }> => (m as PortRequest).type === 'start'
    );
    expect(start?.url).toBe('ws://localhost:8080/swp');
    // The window's link identity rides `start` (issue #58) — a non-empty per-load id, bound worker-side.
    expect(typeof start?.windowId).toBe('string');
    expect(start?.windowId).not.toBe('');
    expect(client.status().state).toBe('connecting');

    const seen: ConnStatus[] = [];
    client.onStatus((s) => seen.push(s));
    emit({ state: 'connected', sessionId: 's-1' } satisfies ConnStatus);

    expect(client.status()).toEqual({ state: 'connected', sessionId: 's-1' });
    expect(seen.at(-1)).toEqual({ state: 'connected', sessionId: 's-1' });
  });

  it('unsubscribes status listeners', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: ConnStatus[] = [];
    const off = client.onStatus((s) => seen.push(s));
    off();
    emit({ state: 'disconnected' } satisfies ConnStatus);
    expect(seen).toHaveLength(1); // only the immediate replay
  });

  it('subscribes, routes subscription frames by subId, and tears down', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const channel = client.subscribe({
      tableRef: 'prices',
      sort: [{ column: 'symbol', dir: 'asc' }],
      first: 0,
      last: 9,
    });

    const subReq = sent.find(
      (m): m is Extract<PortRequest, { type: 'subscribe' }> =>
        (m as PortRequest).type === 'subscribe'
    );
    expect(subReq?.subId).toBe(channel.subId);
    expect(subReq?.spec.tableRef).toBe('prices');

    const deltas: DecodedDelta[] = [];
    const totals: number[] = [];
    channel.onDelta((d) => deltas.push(d));
    channel.onSubscribed((info) => totals.push(info.totalRows));

    emit({
      kind: 'subscribed',
      subId: channel.subId,
      schema: [{ id: 'symbol', type: 1 }],
      totalRows: 3,
      seq: 2n,
    } satisfies SubMessage);
    emit({
      kind: 'delta',
      subId: channel.subId,
      delta: decoded({ upserts: [{ index: 0, key: 'AAPL', fields: {} }], totalRows: 3 }),
      seq: 3n,
    } satisfies SubMessage);
    // A frame for an unknown subId is ignored.
    emit({
      kind: 'delta',
      subId: 424242,
      delta: decoded({ totalRows: 0 }),
      seq: 4n,
    } satisfies SubMessage);

    expect(totals).toEqual([3]);
    expect(deltas).toHaveLength(1);
    expect(deltas[0]?.upserts[0]?.key).toBe('AAPL');

    channel.setViewport(10, 19);
    expect(sent).toContainEqual<PortRequest>({
      type: 'viewport',
      subId: channel.subId,
      first: 10,
      last: 19,
    });

    channel.unsubscribe();
    expect(sent).toContainEqual<PortRequest>({ type: 'unsubscribe', subId: channel.subId });
    // After teardown, further frames are dropped.
    emit({
      kind: 'delta',
      subId: channel.subId,
      delta: decoded({ totalRows: 9 }),
      seq: 5n,
    } satisfies SubMessage);
    expect(deltas).toHaveLength(1);
  });

  it('dispatches a resnapshot message to the owning channel only', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const a = client.subscribe({ tableRef: 'prices' });
    const b = client.subscribe({ tableRef: 'orders' });
    let aCount = 0;
    let bCount = 0;
    a.onResnapshot(() => {
      aCount += 1;
    });
    b.onResnapshot(() => {
      bCount += 1;
    });

    emit({ kind: 'resnapshot', subId: a.subId } satisfies SubMessage);
    expect(aCount).toBe(1);
    expect(bCount).toBe(0); // routed by subId, not broadcast
  });

  it('never sends OIDC endpoints to the worker in the start request', () => {
    const { worker, sent } = fakeWorker();
    createConnectionClient(worker, {
      url: 'ws://x/swp',
      oidc: OIDC,
      storage: fakeStorage(),
      location: fakeLocation('https://app.test/'),
      history: { replaceState: vi.fn() },
    });
    const start = sent.find(
      (m): m is Extract<PortRequest, { type: 'start' }> => (m as PortRequest).type === 'start'
    );
    // The worker holds its own build-time OIDC config; the window must not pass endpoints here
    // (else XSS could redirect the token exchange). Only the connect URL travels.
    expect(start?.url).toBe('ws://x/swp');
    expect((start as unknown as Record<string, unknown>).oidc).toBeUndefined();
  });

  it('getMetadata sends a metadataGet request and resolves on the matching reply', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const promise = client.getMetadata('market-app', 'e1');

    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'metadataGet' }> =>
        (m as PortRequest).type === 'metadataGet'
    );
    expect(req?.appId).toBe('market-app');
    expect(req?.etag).toBe('e1');

    emit({
      kind: 'metadata',
      correlation: req?.correlation ?? -1,
      appId: 'market-app',
      version: '1.4.0',
      etag: 'e2',
      notModified: false,
      definition: '{"app":{"id":"market-app"}}',
    } satisfies MetadataMessage);

    const result = await promise;
    expect(result.version).toBe('1.4.0');
    expect(result.definition).toContain('market-app');
  });

  // #319: the worker, which knows which attempt a request waited for, fails it on a refusal.
  it('getMetadata rejects at once with the message of a metadataFailed', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const promise = client.getMetadata();
    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'metadataGet' }> =>
        (m as PortRequest).type === 'metadataGet'
    );
    emit({
      kind: 'metadataFailed',
      correlation: req?.correlation ?? -1,
      message: "the server refused this client's protocol version 1.21",
    } satisfies MetadataFailedMessage);
    await expect(promise).rejects.toThrow("the server refused this client's protocol version 1.21");
  });

  // #319: a status's failure is display-only; it must not fail a request (it may be stale).
  it('a refused status alone does not fail getMetadata, and the timeout then names it', async () => {
    vi.useFakeTimers();
    try {
      const { worker, emit } = fakeWorker();
      const client = createConnectionClient(worker, 'ws://x/swp');
      emit({
        state: 'disconnected',
        failure: { kind: 'unreachable', message: 'the socket to ws://x/swp never opened' },
      } satisfies ConnStatus);
      const promise = client.getMetadata();
      const settled = vi.fn();
      promise.then(settled, settled);
      await vi.advanceTimersByTimeAsync(1_000);
      expect(settled).not.toHaveBeenCalled();
      const outcome = expect(promise).rejects.toThrow(
        'metadata request timed out: the socket to ws://x/swp never opened'
      );
      await vi.advanceTimersByTimeAsync(15_000);
      await outcome;
    } finally {
      vi.useRealTimers();
    }
  });

  it('a metadata timeout with no failure names the connection state', async () => {
    vi.useFakeTimers();
    try {
      const { worker } = fakeWorker();
      const client = createConnectionClient(worker, 'ws://x/swp');
      const outcome = expect(client.getMetadata()).rejects.toThrow(
        'metadata request timed out (connection: connecting)'
      );
      await vi.advanceTimersByTimeAsync(15_000);
      await outcome;
    } finally {
      vi.useRealTimers();
    }
  });

  it('channel.locate sends a locate request and resolves on the matching reply', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['locate'] } satisfies ConnStatus); // gate open
    const channel = client.subscribe({ tableRef: 'prices' });

    const promise = channel.locate('symbol', 'SIM05', 0, true);
    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'locate' }> => (m as PortRequest).type === 'locate'
    );
    expect(req).toMatchObject({
      type: 'locate',
      subId: channel.subId,
      column: 'symbol',
      prefix: 'SIM05',
      fromIndex: 0,
      forward: true,
    });

    emit({
      kind: 'located',
      correlation: req?.correlation ?? -1,
      found: true,
      index: 5000,
      key: 'SIM05000',
    } satisfies LocatedMessage);

    expect(await promise).toEqual({ found: true, index: 5000, key: 'SIM05000' });
  });

  it('channel.locate resolves found=false without a round-trip when locate is not advertised', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: [] } satisfies ConnStatus); // no 'locate' capability
    const channel = client.subscribe({ tableRef: 'prices' });

    const result = await channel.locate('symbol', 'SIM05', 0, true);
    expect(result).toEqual({ found: false, index: 0, key: '' });
    // The gate short-circuits: no locate frame is ever sent to the worker.
    expect(sent.some((m) => (m as PortRequest).type === 'locate')).toBe(false);
  });

  it('actionParams resolves UNSUPPORTED without a round-trip when the capability is absent', async () => {
    // The one place §7 says fail-closed does NOT apply. A capability the server never claimed is a
    // deployment fact, and reporting it as an error would brick every action that declares
    // `optionsFromServer` on a deployment that simply has not enabled the feature.
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: [] } satisfies ConnStatus);

    const result = await client.actionParams({
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: ['k1'],
      metadataVersion: '3',
      metadataEtag: 'e',
    });
    expect(result).toEqual({ kind: 'unsupported' });
    expect(sent.some((m) => (m as PortRequest).type === 'actionParams')).toBe(false);
  });

  it('actionParams reports DISCONNECTED as an error, never as unsupported', () => {
    // `ConnStatus.capabilities` is ABSENT while connecting or disconnected, not empty — so a
    // capability-only gate answered `unsupported` to every request made offline, and the surface
    // would fall back to the metadata-declared option set instead of failing closed. A downgrade,
    // not a degradation, and the existing "capability absent" test could not tell the two apart
    // because it emits `connected` with an empty list.
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'disconnected' } satisfies ConnStatus);
    const pending = client.actionParams({
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '3',
      metadataEtag: 'e',
    });
    expect(sent.some((m) => (m as PortRequest).type === 'actionParams')).toBe(false);
    return expect(pending).resolves.toEqual({
      kind: 'error',
      code: 'ACTION_PARAMS_DISCONNECTED',
      message: 'not connected',
    });
  });

  it('actionParams sends the request and resolves defaults + options on the matching reply', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);

    const pending = client.actionParams({
      action: 'view:panel.blotter/grid#cancel-order',
      tableRef: 'blotter',
      selectionKeys: ['O-1', 'O-2'],
      metadataVersion: '3',
      metadataEtag: 'W/"abc"',
    });
    const request = sent.find(
      (m): m is Extract<PortRequest, { type: 'actionParams' }> =>
        (m as PortRequest).type === 'actionParams'
    );
    expect(request?.action).toBe('view:panel.blotter/grid#cancel-order');
    expect(request?.selectionKeys).toEqual(['O-1', 'O-2']);
    emit({
      kind: 'actionParams',
      correlation: request?.correlation ?? 0,
      outcome: 'ok',
      // An int64 default rides as a BIGINT, the command carrier's shape — the row-cell decoder would
      // have narrowed it to a JS number and lost precision on exactly the ids commands carry.
      defaults: { qty: { t: 'int64', v: 100n } },
      options: { venue: ['LSE', 'XETR'] },
      code: '',
      message: '',
    } satisfies ActionParamsMessage);
    await expect(pending).resolves.toEqual({
      kind: 'ok',
      defaults: { qty: { t: 'int64', v: 100n } },
      options: { venue: ['LSE', 'XETR'] },
    });
  });

  it('actionParams reports a serviced refusal as an ERROR, distinct from unsupported', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);

    const pending = client.actionParams({
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '3',
      metadataEtag: 'e',
    });
    const request = sent.find(
      (m): m is Extract<PortRequest, { type: 'actionParams' }> =>
        (m as PortRequest).type === 'actionParams'
    );
    emit({
      kind: 'actionParams',
      correlation: request?.correlation ?? 0,
      outcome: 'error',
      defaults: {},
      options: {},
      code: 'ACTION_PARAMS_STALE_METADATA',
      message: 'the active version is 4',
    } satisfies ActionParamsMessage);
    await expect(pending).resolves.toEqual({
      kind: 'error',
      code: 'ACTION_PARAMS_STALE_METADATA',
      message: 'the active version is 4',
    });
  });

  it('a host change FAILS an in-flight actionParams rather than degrading it', () => {
    // Fifteen lines of "FAIL, not degrade" rationale sat beside `locate`'s degrade path with nothing
    // asserting the difference. A locate that cannot be answered falls back to a loaded-window scan —
    // a worse answer to the same question. This one has no fallback.
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);
    const pending = client.actionParams({
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '3',
      metadataEtag: 'e',
    });
    expect(sent.some((m) => (m as PortRequest).type === 'actionParams')).toBe(true);
    emit({ kind: 'hostChanged' });
    return expect(pending).resolves.toEqual({
      kind: 'error',
      code: 'ACTION_PARAMS_HOST_CHANGED',
      message: 'the connection host changed while the request was in flight',
    });
  });

  it('actionParams FAILS CLOSED on timeout — it never degrades to "no defaults"', async () => {
    // The LOCATE timeout has no test on either hop, which is tolerable there: a locate that times out
    // degrades to a loaded-window scan, a worse answer to the same question. This one has no such
    // fallback — resolving "ok, no defaults" would open a form on values nobody supplied.
    vi.useFakeTimers();
    try {
      const { worker, emit, sent } = fakeWorker();
      const client = createConnectionClient(worker, 'ws://x/swp');
      emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);
      const pending = client.actionParams({
        action: 'view:p/v#a',
        tableRef: 't',
        selectionKeys: [],
        metadataVersion: '3',
        metadataEtag: 'e',
        timeoutMs: 1_000,
      });
      // ONE deadline: the number that arms this timer is the number the SERVER is told to use
      // (SWP 1.17), so the two cannot drift. Deriving them separately is invisible when it goes
      // wrong — the server would run a plugin for a form that had already closed, or give up while
      // the caller was still waiting. Asserting the sent value here pins the floor and the identity
      // in one place.
      expect(actionParamsRequest(sent)?.deadlineMs).toBe(8_000);
      await vi.advanceTimersByTimeAsync(9_000);
      await expect(pending).resolves.toEqual({
        kind: 'error',
        code: 'ACTION_PARAMS_TIMEOUT',
        message: 'the server did not answer in time',
      });
    } finally {
      vi.useRealTimers();
    }
  });

  it('actionParams sends an INTEGER deadline, whatever the caller passed', () => {
    // The deadline is written to a wire `uint32`, and protobuf-es throws on a non-integer — so a
    // fractional `timeoutMs` would fail during frame encoding, the request would never leave, and the
    // window would wait out its whole timer for a reply nobody sent. `timeoutMs` is a public
    // parameter on this client, not only a metadata-derived one, so the value is not pre-validated.
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);

    void client.actionParams({
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '3',
      metadataEtag: 'e',
      timeoutMs: 9_000.5,
    });

    const deadline = actionParamsRequest(sent)?.deadlineMs;
    expect(deadline).toBe(9_000);
    expect(Number.isInteger(deadline)).toBe(true);
  });

  it('actionParams floors a NaN deadline instead of encoding one', () => {
    // Worse than a fraction: `Math.min(Math.max(NaN, 8000), 12000)` is NaN, so the timer fires at 0
    // AND the encode throws — the request fails instantly and invisibly.
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);

    void client.actionParams({
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '3',
      metadataEtag: 'e',
      timeoutMs: Number.NaN,
    });

    expect(actionParamsRequest(sent)?.deadlineMs).toBe(8_000);
  });

  it('actionParams CAPS a caller deadline, so it cannot outlive the worker route', async () => {
    // §7 bounds the request by the target command's own `timeoutMs` — capped. Nothing bounds
    // `timeoutMs` in metadata, so without a ceiling a 30 s command left the window waiting 15 s past
    // the point the WORKER had already dropped its route: the reply would be discarded and the
    // surface would sit busy until a timeout it could have reported much earlier.
    //
    // An earlier version of this test PINNED that bug — it drove 30 s and asserted the promise
    // settled at 31 s.
    vi.useFakeTimers();
    try {
      const { worker, emit, sent } = fakeWorker();
      const client = createConnectionClient(worker, 'ws://x/swp');
      emit({ state: 'connected', capabilities: ['action-params'] } satisfies ConnStatus);
      const pending = client.actionParams({
        action: 'view:p/v#a',
        tableRef: 't',
        selectionKeys: [],
        metadataVersion: '3',
        metadataEtag: 'e',
        timeoutMs: 30_000,
      });
      // ...and the CAP is the number the server is told too, not just the one this timer uses.
      expect(actionParamsRequest(sent)?.deadlineMs).toBe(12_000);
      let settled = false;
      void pending.then(() => (settled = true));
      await vi.advanceTimersByTimeAsync(9_000);
      expect(settled).toBe(false); // past the 8 s floor: the caller's longer deadline is honoured
      await vi.advanceTimersByTimeAsync(4_000);
      expect(settled).toBe(true); // and capped at 12 s, inside the worker's 15 s route TTL
    } finally {
      vi.useRealTimers();
    }
  });

  it('channel.range sends a range request and resolves on the matching reply', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: ['range'] } satisfies ConnStatus); // gate open
    const channel = client.subscribe({ tableRef: 'prices' });

    const promise = channel.range('SIM00010', 'SIM00005');
    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'range' }> => (m as PortRequest).type === 'range'
    );
    expect(req).toMatchObject({
      type: 'range',
      subId: channel.subId,
      anchorKey: 'SIM00010',
      targetKey: 'SIM00005',
    });

    const keys = ['SIM00005', 'SIM00006', 'SIM00007', 'SIM00008', 'SIM00009', 'SIM00010'];
    emit({
      kind: 'ranged',
      correlation: req?.correlation ?? -1,
      resolved: true,
      keys,
      truncated: false,
      spanCount: 6,
    } satisfies RangedMessage);

    expect(await promise).toEqual({ resolved: true, keys, truncated: false, spanCount: 6 });
  });

  it('channel.range resolves resolved=false without a round-trip when range is not advertised', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', capabilities: [] } satisfies ConnStatus); // no 'range' capability
    const channel = client.subscribe({ tableRef: 'prices' });

    const result = await channel.range('SIM00010', 'SIM00005');
    expect(result).toEqual({ resolved: false, keys: [], truncated: false, spanCount: 0 });
    // The gate short-circuits: no range frame is ever sent to the worker.
    expect(sent.some((m) => (m as PortRequest).type === 'range')).toBe(false);
  });

  it('workspaces.save sends a put wsRequest and resolves the stored entry', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const promise = client.workspaces.save('default', 'Default', '{"windows":[]}');

    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest'
    );
    expect(req?.op).toBe('put');
    expect(req?.resource).toBe('workspace');
    expect(req?.id).toBe('default');
    expect(req?.document).toBe('{"windows":[]}');

    emit({
      kind: 'wsResult',
      correlation: req?.correlation ?? -1,
      resource: 'workspace',
      entries: [
        { id: 'default', name: 'Default', document: '{"windows":[]}', revision: 3, modifiedMs: 42 },
      ],
    } satisfies WsResultMessage);

    const stored = await promise;
    expect(stored?.revision).toBe(3);
    expect(stored?.document).toContain('windows');
  });

  it('resources(kind) binds the WS_* CRUD to an arbitrary resource kind (e.g. theme)', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const themes = client.resources('theme');

    // save → a put wsRequest carrying resource:'theme'
    const savePromise = themes.save('sunset', 'Sunset', '{"kind":"color"}');
    const put = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest' && (m as { op: string }).op === 'put'
    );
    expect(put?.resource).toBe('theme');
    expect(put?.id).toBe('sunset');
    emit({
      kind: 'wsResult',
      correlation: put?.correlation ?? -1,
      resource: 'theme',
      entries: [
        { id: 'sunset', name: 'Sunset', document: '{"kind":"color"}', revision: 1, modifiedMs: 7 },
      ],
    } satisfies WsResultMessage);
    expect((await savePromise)?.revision).toBe(1);

    // list → a list wsRequest carrying resource:'theme', returning full docs (theme listing)
    const listPromise = themes.list();
    const listReq = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest' && (m as { op: string }).op === 'list'
    );
    expect(listReq?.resource).toBe('theme');
    emit({
      kind: 'wsResult',
      correlation: listReq?.correlation ?? -1,
      resource: 'theme',
      entries: [
        { id: 'sunset', name: 'Sunset', document: '{"kind":"color"}', revision: 1, modifiedMs: 7 },
      ],
    } satisfies WsResultMessage);
    const all = await listPromise;
    expect(all.map((t) => t.id)).toEqual(['sunset']);
    expect(all[0]?.document).toContain('color');
  });

  it('rejects the WS request promise on a wsError, not a hang or an empty resolve (#96)', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const listPromise = client.resources('theme').list();
    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest' && (m as { op: string }).op === 'list'
    );
    // The worker routes a correlated server ERROR (or a disconnect drain) as a wsError — the request must
    // REJECT with the diagnostic, so loadUserThemes() sees a failure to retry rather than latching an empty
    // list as "no themes".
    emit({
      kind: 'wsError',
      correlation: req?.correlation ?? -1,
      code: 4,
      message: 'theme storage unavailable',
    } satisfies WsErrorMessage);
    await expect(listPromise).rejects.toThrow('theme storage unavailable');
  });

  it('workspaces.save resolves undefined when the server returns no entry (rejected)', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const promise = client.workspaces.save('big', 'Big', 'x');
    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest'
    );
    emit({
      kind: 'wsResult',
      correlation: req?.correlation ?? -1,
      resource: 'workspace',
      entries: [],
    } satisfies WsResultMessage);
    expect(await promise).toBeUndefined();
  });

  it('workspaces.load returns the entry and list returns all entries', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');

    const loadPromise = client.workspaces.load('default');
    const getReq = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest' && (m as { op: string }).op === 'get'
    );
    expect(getReq?.id).toBe('default');
    emit({
      kind: 'wsResult',
      correlation: getReq?.correlation ?? -1,
      resource: 'workspace',
      entries: [{ id: 'default', name: 'D', document: '{}', revision: 1, modifiedMs: 1 }],
    } satisfies WsResultMessage);
    expect((await loadPromise)?.id).toBe('default');

    const listPromise = client.workspaces.list();
    const listReq = sent.find(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest' && (m as { op: string }).op === 'list'
    );
    emit({
      kind: 'wsResult',
      correlation: listReq?.correlation ?? -1,
      resource: 'workspace',
      entries: [
        { id: 'a', name: 'A', document: '', revision: 1, modifiedMs: 1 },
        { id: 'b', name: 'B', document: '', revision: 2, modifiedMs: 2 },
      ],
    } satisfies WsResultMessage);
    expect((await listPromise).map((w) => w.id)).toEqual(['a', 'b']);
  });

  it('routes concurrent workspace requests to their own replies by correlation', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');

    const loadA = client.workspaces.load('a');
    const loadB = client.workspaces.load('b');
    const reqs = sent.filter(
      (m): m is Extract<PortRequest, { type: 'wsRequest' }> =>
        (m as PortRequest).type === 'wsRequest'
    );
    expect(reqs).toHaveLength(2);
    expect(reqs[0]?.correlation).not.toBe(reqs[1]?.correlation);

    // Reply to B first, then A — each promise resolves with its own result regardless of order.
    emit({
      kind: 'wsResult',
      correlation: reqs[1]?.correlation ?? -1,
      resource: 'workspace',
      entries: [{ id: 'b', name: 'B', document: '{}', revision: 1, modifiedMs: 1 }],
    } satisfies WsResultMessage);
    emit({
      kind: 'wsResult',
      correlation: reqs[0]?.correlation ?? -1,
      resource: 'workspace',
      entries: [{ id: 'a', name: 'A', document: '{}', revision: 1, modifiedMs: 1 }],
    } satisfies WsResultMessage);

    expect((await loadA)?.id).toBe('a');
    expect((await loadB)?.id).toBe('b');
  });

  it('onMetadataUpdate fires when the worker pushes a metadataUpdate', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: string[] = [];
    const off = client.onMetadataUpdate((u) => seen.push(`${u.appId}@${u.version}`));

    emit({ kind: 'metadataUpdate', appId: 'dev-harness', version: '0.2.0', etag: 'e2' });
    expect(seen).toEqual(['dev-harness@0.2.0']);

    off();
    emit({ kind: 'metadataUpdate', appId: 'dev-harness', version: '0.3.0', etag: 'e3' });
    expect(seen).toEqual(['dev-harness@0.2.0']); // unsubscribed
  });

  it('onResourceChange fires only for its kind and stops after unsubscribe (#99)', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: string[] = [];
    const off = client.onResourceChange('settings', (id, document) =>
      seen.push(`${id}=${document}`)
    );

    emit({ kind: 'resourceChanged', resource: 'settings', id: 'global', document: '{"a":1}' });
    expect(seen).toEqual(['global={"a":1}']);

    // A change for a DIFFERENT kind must not reach the settings listener.
    emit({ kind: 'resourceChanged', resource: 'theme', id: 't1', document: '{}' });
    expect(seen).toEqual(['global={"a":1}']);

    off();
    emit({ kind: 'resourceChanged', resource: 'settings', id: 'global', document: '{"a":2}' });
    expect(seen).toEqual(['global={"a":1}']); // unsubscribed
  });

  it('reports auth state from worker auth messages', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: string[] = [];
    client.onAuth((a) => seen.push(a.state));
    emit({ kind: 'auth', state: 'authenticated' } satisfies AuthMessage);
    expect(client.authState()).toBe('authenticated');
    expect(seen).toEqual(['unauthenticated', 'authenticated']); // immediate replay + update
  });

  it('login parks a PKCE verifier and redirects to the IdP authorize endpoint', async () => {
    const { worker } = fakeWorker();
    const storage = fakeStorage();
    const location = fakeLocation('https://app.test/');
    const client = createConnectionClient(worker, {
      url: 'ws://x/swp',
      oidc: OIDC,
      storage,
      location,
      history: { replaceState: vi.fn() },
    });

    await client.login();

    const parked = JSON.parse(storage.getItem(PKCE_KEY) ?? '{}') as {
      verifier?: string;
      state?: string;
    };
    expect(parked.verifier).toBeTruthy();
    expect(parked.state).toBeTruthy();

    const target = new URL(location.assign.mock.calls[0]?.[0] ?? '');
    expect(target.origin + target.pathname).toBe(OIDC.authorizationEndpoint);
    expect(target.searchParams.get('code_challenge_method')).toBe('S256');
    expect(target.searchParams.get('state')).toBe(parked.state);
    expect(target.searchParams.get('code_challenge')).toBeTruthy();
  });

  it('consumes the redirect: exchanges code+verifier, clears storage, scrubs the URL', () => {
    const { worker, sent } = fakeWorker();
    const storage = fakeStorage({
      [PKCE_KEY]: JSON.stringify({ verifier: 'ver-1', state: 'st-1' }),
    });
    const history = { replaceState: vi.fn() };
    createConnectionClient(worker, {
      url: 'ws://x/swp',
      oidc: OIDC,
      storage,
      location: fakeLocation('https://app.test/callback?code=auth-1&state=st-1'),
      history,
    });

    expect(sent).toContainEqual<PortRequest>({
      type: 'authExchange',
      code: 'auth-1',
      verifier: 'ver-1',
    });
    expect(storage.getItem(PKCE_KEY)).toBeNull(); // single-use
    const scrubbed = history.replaceState.mock.calls[0]?.[2] as string;
    expect(scrubbed).not.toContain('code=');
    expect(scrubbed).not.toContain('state=');
  });

  it('drops the redirect on a state mismatch (CSRF guard)', () => {
    const { worker, sent } = fakeWorker();
    createConnectionClient(worker, {
      url: 'ws://x/swp',
      oidc: OIDC,
      storage: fakeStorage({ [PKCE_KEY]: JSON.stringify({ verifier: 'v', state: 'expected' }) }),
      location: fakeLocation('https://app.test/callback?code=auth-1&state=ATTACKER'),
      history: { replaceState: vi.fn() },
    });
    expect(sent.some((m) => (m as PortRequest).type === 'authExchange')).toBe(false);
  });

  it('logout requests token discard and redirects to RP-initiated IdP logout', () => {
    const { worker, sent } = fakeWorker();
    const location = fakeLocation('https://app.test/');
    const client = createConnectionClient(worker, {
      url: 'ws://x/swp',
      oidc: OIDC,
      storage: fakeStorage(),
      location,
      history: { replaceState: vi.fn() },
    });
    client.logout();
    expect(sent).toContainEqual<PortRequest>({ type: 'logout' });
    const target = new URL(location.assign.mock.calls[0]?.[0] ?? '');
    expect(target.origin + target.pathname).toBe(OIDC.endSessionEndpoint);
    expect(target.searchParams.get('post_logout_redirect_uri')).toBe('https://app.test/');
  });

  it('recordAction posts an actionLog request with a JSON detail + epoch-micros timestamp', () => {
    vi.useFakeTimers();
    vi.setSystemTime(1_700);
    try {
      const { worker, sent } = fakeWorker();
      const client = createConnectionClient(worker, 'ws://x/swp');
      client.recordAction('panel.open', {
        windowId: 'w1',
        panelId: 'p1',
        detail: { tableRef: 'prices' },
      });
      const req = sent.find(
        (m): m is Extract<PortRequest, { type: 'actionLog' }> =>
          (m as { type?: string }).type === 'actionLog'
      );
      expect(req?.events).toEqual([
        {
          tsMicros: 1_700_000, // 1_700 ms × 1000
          windowId: 'w1',
          panelId: 'p1',
          action: 'panel.open',
          detail: '{"tableRef":"prices"}',
        },
      ]);
    } finally {
      vi.useRealTimers();
    }
  });

  it('recordAction defaults the scope to empty and omits detail when none given', () => {
    const { worker, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    client.recordAction('login.start');
    const req = sent.find(
      (m): m is Extract<PortRequest, { type: 'actionLog' }> =>
        (m as { type?: string }).type === 'actionLog'
    );
    expect(req?.events[0]).toMatchObject({
      windowId: '',
      panelId: '',
      action: 'login.start',
      detail: '',
    });
  });

  it('recordMetric posts a clientMetrics request, including tags when supplied', () => {
    const { worker, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    client.recordMetric('client.long_frames', 3);
    client.recordMetric('client.panel_count', 4, { origin: 'client' });
    const reqs = sent.filter(
      (m): m is Extract<PortRequest, { type: 'clientMetrics' }> =>
        (m as { type?: string }).type === 'clientMetrics'
    );
    expect(reqs[0]?.samples[0]).toMatchObject({ name: 'client.long_frames', value: 3 });
    expect(reqs[0]?.samples[0]?.tags).toBeUndefined();
    expect(reqs[1]?.samples[0]).toMatchObject({
      name: 'client.panel_count',
      value: 4,
      tags: { origin: 'client' },
    });
  });
});

describe('notification pre-listener buffer (#51 boot race)', () => {
  const message = (id: string, backfill?: boolean) => ({
    kind: 'notification' as const,
    id,
    severity: 'info' as const,
    title: id,
    body: '',
    eventClass: 'evt',
    actions: [],
    ts: 1,
    ...(backfill ? { backfill: true } : {}),
  });

  it('replays pre-subscribe arrivals backfill-flagged, then passes live through unflagged', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit(message('n-1')); // heal/live arrivals before the runtime mounts (React effect)
    emit(message('n-2', true));

    const got: string[] = [];
    client.onNotification((n) => got.push(`${n.id}:${String(n.backfill ?? false)}`));
    // Replay is history to the subscriber regardless of how it arrived: flagged, panel-only.
    expect(got).toEqual(['n-1:true', 'n-2:true']);

    emit(message('n-3'));
    expect(got).toEqual(['n-1:true', 'n-2:true', 'n-3:false']); // live stays unflagged
  });

  it('logout/expiry clears the ring — a post-re-login subscriber never sees the prior user history', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit(message('n-private'));
    emit({ kind: 'auth', state: 'unauthenticated' }); // logout boundary (module-scope client survives)

    const got: string[] = [];
    client.onNotification((n) => got.push(n.id));
    expect(got).toHaveLength(0); // no replay across the auth boundary

    emit(message('n-next-session'));
    expect(got).toEqual(['n-next-session']); // live delivery unaffected
  });

  it('replays to EVERY new subscriber (StrictMode remount discards the first store) and stays bounded', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    for (let i = 0; i < 510; i += 1) {
      emit(message(`n-${String(i)}`));
    }
    const got: string[] = [];
    const off = client.onNotification((n) => got.push(n.id));
    expect(got).toHaveLength(500); // bounded: oldest 10 dropped
    expect(got[0]).toBe('n-10');

    // StrictMode: the first runtime (and its store) is disposed; the remounted one must get the
    // same replay — the ring is permanent, not consumed by the first subscriber.
    off();
    emit(message('n-live'));
    const later: string[] = [];
    client.onNotification((n) => later.push(n.id));
    expect(later).toHaveLength(500); // 'n-live' rode the ring in; oldest dropped to stay bounded
    expect(later.at(-1)).toBe('n-live');
  });
});

describe('panel linking window routing (window-scoped origin exclusion, issue #58)', () => {
  const linkPush = (over: Partial<LinkContextMessage>, ticker: string): LinkContextMessage => ({
    kind: 'linkContext',
    channel: 'red',
    contextType: 'fdc3.instrument',
    context: { type: 'fdc3.instrument', id: { ticker } },
    cause: 'user',
    origin: 'P',
    ...over,
  });

  it('delivers a broadcast from a same-id panel in another window, but suppresses our own echo', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const start = sent.find(
      (m): m is Extract<PortRequest, { type: 'start' }> => (m as PortRequest).type === 'start'
    );
    const myWindowId = start?.windowId ?? '';
    expect(myWindowId).not.toBe('');

    const got: string[] = [];
    client.linkBus.onContext('P', (context: Context) => {
      got.push(context.id?.ticker ?? '');
    });
    client.linkBus.join('P', 'red');

    // A broadcast originating from panel 'P' in ANOTHER window: our same-id 'P' still receives it — the
    // pre-fix panelId-only exclusion would have wrongly dropped it.
    emit(linkPush({ originWindow: 'other-window' }, 'AAPL'));
    expect(got).toEqual(['AAPL']);

    // Our OWN echo (origin 'P' in OUR window): excluded, so a bidirectional link doesn't double-deliver.
    emit(linkPush({ originWindow: myWindowId }, 'MSFT'));
    expect(got).toEqual(['AAPL']);

    // Old-worker skew (no `originWindow`): fall back to origin-by-panelId (treat as own → excluded).
    emit(linkPush({}, 'TSLA'));
    expect(got).toEqual(['AAPL']);
  });
});

// Session replay on a leader-fallback takeover (ADR-0005; connection.md §Takeover re-attach): the
// client — not the (dead) host — retains its session vocabulary and replays it on `hostChanged`,
// and synthesizes the failure paths the dead host can no longer run. SharedWorker path unaffected
// (it never sends `hostChanged`).
describe('client session replay (hostChanged, ADR-0005 takeover)', () => {
  it('replays start (same windowId), each live sub with its EFFECTIVE spec, and link joins', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const firstStart = sent.find((m) => (m as PortRequest).type === 'start') as {
      windowId?: string;
    };

    const channel = client.subscribe({ tableRef: 'prices', sort: [{ column: 'sym', dir: 'asc' }] });
    channel.updateSort([{ column: 'px', dir: 'desc' }]);
    channel.updateFilter('{"all":[]}');
    channel.setViewport(10, 60);
    client.linkBus.join('watchlist', 'red');
    // The applied watermark rides the replay: the last delta this window consumed was seq 7.
    emit({ kind: 'delta', subId: channel.subId, delta: decoded({}), seq: 7n });

    sent.length = 0;
    emit({ kind: 'hostChanged' });

    const replayedStart = sent.find((m) => (m as PortRequest).type === 'start') as {
      windowId?: string;
    };
    expect(replayedStart).toBeDefined();
    expect(replayedStart.windowId).toBe(firstStart.windowId); // identical identity, not a fresh one

    const replayedSub = sent.find((m) => (m as PortRequest).type === 'subscribe') as {
      subId: number;
      reattach?: boolean;
      lastSeq?: bigint;
      spec: { tableRef: string; sort?: unknown; filter?: string; first?: number; last?: number };
    };
    expect(replayedSub.subId).toBe(channel.subId);
    expect(replayedSub.reattach).toBe(true);
    expect(replayedSub.lastSeq).toBe(7n); // the applied watermark — no duplicate replay (Codex !280)
    // The EFFECTIVE spec: initial spec merged with every later update + the latest viewport.
    expect(replayedSub.spec.sort).toEqual([{ column: 'px', dir: 'desc' }]);
    expect(replayedSub.spec.filter).toBe('{"all":[]}');
    expect(replayedSub.spec.first).toBe(10);
    expect(replayedSub.spec.last).toBe(60);

    expect(sent).toContainEqual({ type: 'linkJoin', panelId: 'watchlist', channel: 'red' });
    // The end-of-replay marker closes the replay — the successor's barrier keys on it.
    expect(sent.at(-1)).toEqual({ type: 'reattachDone' });
  });

  it('replays EVERY channel a panel is on after a host takeover (ADR-0031)', () => {
    // The window proxy's membership map drives two things: the incoming dispatch filter and this
    // replay. It used to be single-valued, so a panel following several sources would have worked
    // perfectly until a takeover — at which point it silently re-joined one arbitrary channel and
    // dropped the rest. Nothing would look broken; the panel would just stop following two of its
    // three sources.
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    client.linkBus.join('blotter', 'red');
    client.linkBus.join('blotter', 'blue');

    sent.length = 0;
    emit({ kind: 'hostChanged' });

    expect(sent).toContainEqual({ type: 'linkJoin', panelId: 'blotter', channel: 'red' });
    expect(sent).toContainEqual({ type: 'linkJoin', panelId: 'blotter', channel: 'blue' });
  });

  it('delivers context from ANY channel the panel is on, and says which (ADR-0031)', () => {
    // The source identity is on the wire and used to be thrown away at this boundary. A panel that
    // follows several sources cannot tell them apart without it — which is what the fan-in rule
    // ("most recent arrival per type wins") needs in order to mean anything.
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: [string, string][] = [];
    client.linkBus.onContext('blotter', (context, _cause, channel) => {
      seen.push([channel, String(context.id?.ticker)]);
    });
    client.linkBus.join('blotter', 'red');
    client.linkBus.join('blotter', 'blue');

    for (const [channel, ticker] of [
      ['red', 'AAPL'],
      ['blue', 'MSFT'],
      ['green', 'IBM'], // a channel this panel is NOT on
    ] as const) {
      emit({
        kind: 'linkContext',
        channel,
        contextType: 'fdc3.instrument',
        context: { type: 'fdc3.instrument', id: { ticker } },
        cause: 'user',
        origin: 'watchlist',
        originWindow: 'w-other',
      });
    }

    expect(seen).toEqual([
      ['red', 'AAPL'],
      ['blue', 'MSFT'],
    ]);
  });

  it('leaves ONE channel without dropping the others (ADR-0031)', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: string[] = [];
    client.linkBus.onContext('blotter', (_context, _cause, channel) => seen.push(channel));
    client.linkBus.join('blotter', 'red');
    client.linkBus.join('blotter', 'blue');

    client.linkBus.leave('blotter', 'red');
    expect(sent).toContainEqual({ type: 'linkLeave', panelId: 'blotter', channel: 'red' });

    for (const channel of ['red', 'blue'] as const) {
      emit({
        kind: 'linkContext',
        channel,
        contextType: 'fdc3.instrument',
        context: { type: 'fdc3.instrument', id: { ticker: 'AAPL' } },
        cause: 'user',
        origin: 'watchlist',
        originWindow: 'w-other',
      });
    }
    expect(seen).toEqual(['blue']);

    // …and with no channel named, every membership goes (the panel is closing).
    client.linkBus.leave('blotter');
    expect(sent).toContainEqual({ type: 'linkLeave', panelId: 'blotter' });
  });

  it('does not replay an unsubscribed or terminally-rejected subscription', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const gone = client.subscribe({ tableRef: 'a' });
    gone.unsubscribe();
    const rejected = client.subscribe({ tableRef: 'b' });
    emit({
      kind: 'reject',
      subId: rejected.subId,
      code: 1,
      message: 'unknown table',
      terminal: true,
      stale: false,
    });
    const kept = client.subscribe({ tableRef: 'c' });

    sent.length = 0;
    emit({ kind: 'hostChanged' });
    const replayed = sent
      .filter((m) => (m as PortRequest).type === 'subscribe')
      .map((m) => (m as { subId: number }).subId);
    expect(replayed).toEqual([kept.subId]);
  });

  it('fails in-flight correlated work fast: locate degrades, metadata and WS reject', async () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    emit({ state: 'connected', sessionId: 's', capabilities: ['locate', 'range'] });
    const channel = client.subscribe({ tableRef: 'prices' });

    const located = channel.locate('sym', 'A', 0, true);
    const metadata = client.getMetadata();
    const loaded = client.workspaces.load('w-1');
    expect(sent.filter((m) => (m as PortRequest).type === 'locate')).toHaveLength(1);

    emit({ kind: 'hostChanged' });

    await expect(located).resolves.toEqual({ found: false, index: 0, key: '' });
    await expect(metadata).rejects.toThrow('connection host changed');
    await expect(loaded).rejects.toThrow('connection host changed');
  });

  it('surfaces commandDisconnected for in-flight commands only (terminals already freed theirs)', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const events: { kind: string; correlation: number }[] = [];
    client.onCommandEvent((e) => events.push({ kind: e.kind, correlation: e.correlation }));

    client.submitCommand(101, 'order.submit', {});
    client.submitCommand(102, 'order.submit', {});
    client.submitCommand(103, 'order.submit', {});
    emit({ kind: 'commandResult', correlation: 101, payload: {} }); // completed before the takeover
    client.releaseCommand(103); // tracker gave up before the takeover

    events.length = 0;
    emit({ kind: 'hostChanged' });
    expect(events).toEqual([{ kind: 'commandDisconnected', correlation: 102 }]);
  });
});

describe('window broadcast (registry seam, #34)', () => {
  it('sends windowBroadcast and dispatches inbound windowMessage to listeners', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: { from: string; payload: unknown }[] = [];
    const off = client.onWindowMessage((from, payload) => seen.push({ from, payload }));

    client.broadcastToWindows({ reg: 1 });
    expect(sent).toContainEqual({ type: 'windowBroadcast', payload: { reg: 1 } });

    emit({ kind: 'windowMessage', fromWindowId: 'w-2', payload: { reg: 2 } });
    expect(seen).toEqual([{ from: 'w-2', payload: { reg: 2 } }]);
    off();
    emit({ kind: 'windowMessage', fromWindowId: 'w-2', payload: { reg: 3 } });
    expect(seen).toHaveLength(1); // unsubscribed
  });
});

describe('pre-close hook ordering (#34, Codex !284)', () => {
  it('runs onBeforeClose callbacks BEFORE portClosing goes out on a real pagehide', () => {
    const listeners = new Map<string, (event: { persisted: boolean }) => void>();
    vi.stubGlobal('addEventListener', (name: string, cb: (event: { persisted: boolean }) => void) =>
      listeners.set(name, cb)
    );
    try {
      const { worker, sent } = fakeWorker();
      const client = createConnectionClient(worker, 'ws://x/swp');
      client.onBeforeClose(() => {
        client.broadcastToWindows({ swpRegistry: 'windowClosed' });
      });

      listeners.get('pagehide')?.({ persisted: false });
      const types = sent.map((m) => (m as { type?: string }).type);
      const closing = types.indexOf('portClosing');
      const goodbye = types.indexOf('windowBroadcast');
      expect(goodbye).toBeGreaterThanOrEqual(0);
      expect(closing).toBeGreaterThanOrEqual(0);
      expect(goodbye).toBeLessThan(closing); // the goodbye beats the terminal detach
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe('subscription state (ADR-0035 §4)', () => {
  /** A subscribed channel plus the emit hook, so each test starts from a live subscription. */
  function subscribed(): {
    emit: (data: unknown) => void;
    channel: ReturnType<ReturnType<typeof createConnectionClient>['subscribe']>;
  } {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://localhost:8080/swp');
    emit({ state: 'connected' } satisfies ConnStatus);
    const channel = client.subscribe({ tableRef: 't', sort: [], first: 0, last: 9 });
    return { emit, channel };
  }

  it('hands a late subscriber the CURRENT state, not just the next change', () => {
    const { emit, channel } = subscribed();
    emit({
      kind: 'tableStatus',
      subId: channel.subId,
      status: { state: 'stale' },
    } satisfies SubMessage);

    // Subscribing AFTER the frame arrived. A per-frame callback would report nothing here, and a
    // toolbar that mounted a moment late would render a healthy panel for a lagging source — which
    // is indistinguishable from the feature working, and is how the frame this replaces went
    // unconsumed for the life of the protocol.
    const seen: string[] = [];
    channel.onState((state) => seen.push(`${state.health}/${String(state.incomplete)}`));

    expect(seen).toEqual(['stale/false']);
  });

  it('merges the two frames into one state', () => {
    const { emit, channel } = subscribed();
    const seen: string[] = [];
    channel.onState((state) => seen.push(`${state.health}/${String(state.incomplete)}`));

    emit({ kind: 'subState', subId: channel.subId, incomplete: true });
    emit({ kind: 'tableStatus', subId: channel.subId, status: { state: 'error' } });
    emit({ kind: 'subState', subId: channel.subId, incomplete: false });

    // Health comes from one frame and the data state from the other, produced by different parties
    // on the server; neither overwrites the other's half.
    expect(seen).toEqual(['live/false', 'live/true', 'error/true', 'error/false']);
  });

  it('does not re-emit a state that did not change', () => {
    const { emit, channel } = subscribed();
    const seen: string[] = [];
    channel.onState(() => seen.push('x'));
    emit({ kind: 'subState', subId: channel.subId, incomplete: true });
    emit({ kind: 'subState', subId: channel.subId, incomplete: true });
    expect(seen).toEqual(['x', 'x']); // the replay on subscribe, then ONE change
  });

  it('keeps `incomplete` across a disconnect — the rows are still a prefix', () => {
    const { emit, channel } = subscribed();
    emit({ kind: 'subState', subId: channel.subId, incomplete: true });
    const seen: boolean[] = [];
    channel.onState((state) => seen.push(state.incomplete));

    emit({ state: 'disconnected' } satisfies ConnStatus);

    // Nothing about losing the socket makes the truncated rows on screen whole. (A transient flag
    // WOULD have had to be cleared here, which is one of the things that went with `refreshing`.)
    expect(seen).toEqual([true]);
  });
});

describe('manual refresh (ADR-0035 slice 4d)', () => {
  function connected(capabilities: string[] = ['refresh']): {
    emit: (data: unknown) => void;
    sent: unknown[];
    channel: ReturnType<ReturnType<typeof createConnectionClient>['subscribe']>;
  } {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://localhost:8080/swp');
    emit({ state: 'connected', capabilities } satisfies ConnStatus);
    const channel = client.subscribe({ tableRef: 't', sort: [], first: 0, last: 9 });
    return { emit, sent, channel };
  }

  it('resolves on the ANSWER, carrying its outcome', async () => {
    const { emit, sent, channel } = connected();
    const asked = channel.refresh();
    const request = sent.find(
      (m): m is Extract<PortRequest, { type: 'refresh' }> => (m as PortRequest).type === 'refresh'
    );
    expect(request?.subId).toBe(channel.subId);

    emit({ kind: 'refreshed', correlation: request?.correlation ?? 0, outcome: 'applied' });

    await expect(asked).resolves.toBe('applied');
  });

  it('resolves without a round trip when the server cannot answer', async () => {
    const { sent, channel } = connected([]); // no `refresh` capability
    // A control that asked a server which cannot answer would otherwise wait forever — the
    // pending-with-no-answer failure, arriving by way of version skew rather than by design.
    await expect(channel.refresh()).resolves.toBe('cancelled');
    expect(sent.some((m) => (m as PortRequest).type === 'refresh')).toBe(false);
  });

  it('settles what is in flight when the connection drops', async () => {
    const { emit, channel } = connected();
    const asked = channel.refresh();

    emit({ state: 'disconnected' } satisfies ConnStatus);

    // A request does not survive its connection: the answer went nowhere, and on reconnect there is
    // nothing to correlate it with.
    await expect(asked).resolves.toBe('cancelled');
  });
});
