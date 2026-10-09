import { createFrameScheduler } from '@soliscode/connection';
import type {
  ConnectionClient,
  SubscribeRejection,
  SubscribedInfo,
  SubscriptionChannel,
} from '@soliscode/connection';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';
import { mountRecordView } from './record-view.js';

/**
 * A STALE rejection must make a view RE-SUBSCRIBE, in every view kind that subscribes.
 *
 * `stale` is the only reject code for which the stream is gone rather than refused — a republished
 * output schema (#45), or a `principal` param whose claim moved (#197) — and the only recovery the
 * shell offers is `host.requestReload()`, which remounts and re-subscribes. A view that renders
 * `stale` as a refusal leaves a dead stream behind permanent error text until the user reloads by
 * hand.
 *
 * `table-view` and `chart-view` have always branched on it; `record-view` did not, and NOTHING
 * pinned the behaviour for any view kind — which is why it could be missed in the kind #180 gave
 * view params to, making a scoped record view silently unrecoverable. This file is that pin.
 */
describe('a stale rejection re-subscribes', () => {
  let rejectCb: ((rejection: SubscribeRejection) => void) | undefined;
  let subscribedCb: ((info: SubscribedInfo) => void) | undefined;
  let host: PanelHost;
  let requestReload: ReturnType<typeof vi.fn>;
  let container: HTMLElement;

  function channel(): SubscriptionChannel {
    return {
      onDelta: () => () => {},
      onReject: (cb: (rejection: SubscribeRejection) => void) => {
        rejectCb = cb;
        return () => {};
      },
      onSubscribed: (cb: (info: SubscribedInfo) => void) => {
        subscribedCb = cb;
        return () => {};
      },
      onResnapshot: () => () => {},
      onState: () => () => {},
      updateFilter: vi.fn(),
      updateViewport: vi.fn(),
      updateParams: vi.fn(),
      locate: vi.fn(),
      range: vi.fn(),
      refresh: vi.fn(),
      unsubscribe: vi.fn(),
    } as unknown as SubscriptionChannel;
  }

  function connection(): ConnectionClient {
    return {
      subscribe: () => channel(),
      onStatus: () => () => {},
      status: () => 'live',
    } as unknown as ConnectionClient;
  }

  const recordView: ViewModel = {
    kind: 'record',
    table: 'positions',
    columns: [],
  } as unknown as ViewModel;

  beforeEach(() => {
    rejectCb = undefined;
    subscribedCb = undefined;
    requestReload = vi.fn();
    host = { requestReload } as unknown as PanelHost;
    container = document.createElement('div');
    document.body.append(container);
  });

  afterEach(() => {
    container.remove();
    vi.restoreAllMocks();
  });

  function reject(rejection: Partial<SubscribeRejection>): void {
    expect(rejectCb, 'the view must have registered an onReject handler').toBeDefined();
    rejectCb?.({
      code: 7,
      message: 're-subscribe to positions',
      terminal: true,
      stale: false,
      ...rejection,
    });
  }

  it('reloads a record view, rather than rendering a permanent refusal', async () => {
    const mounted = mountRecordView(
      container,
      recordView,
      connection(),
      createFrameScheduler(),
      host
    );
    subscribedCb?.({ subId: 1, schema: [], totalRows: 0 } as unknown as SubscribedInfo);

    reject({ stale: true });
    // The reload is deferred to a microtask so the reject dispatch unwinds before the panel is
    // disposed — the same deferral table-view uses.
    await Promise.resolve();

    expect(
      requestReload,
      'a stale record view must re-subscribe, not show error text'
    ).toHaveBeenCalled();
    mounted.dispose();
  });

  it('does NOT reload a record view on an ordinary refusal', async () => {
    const mounted = mountRecordView(
      container,
      recordView,
      connection(),
      createFrameScheduler(),
      host
    );
    subscribedCb?.({ subId: 1, schema: [], totalRows: 0 } as unknown as SubscribedInfo);

    reject({ stale: false, message: 'this session cannot supply param' });
    await Promise.resolve();

    expect(
      requestReload,
      'a refusal is terminal: reloading would retry it forever'
    ).not.toHaveBeenCalled();
    expect(container.textContent).toContain('cannot supply');
    mounted.dispose();
  });
});
