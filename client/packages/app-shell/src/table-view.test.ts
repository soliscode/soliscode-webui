import type {
  ConnectionClient,
  SubscribeRejection,
  SubscribedInfo,
  SubscriptionChannel,
} from '@soliscode/connection';
import type { TableViewConfig } from '@soliscode/components';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { mountTableView } from './table-view.js';
import type { ViewModel } from './interpreter.js';

// A controllable subscription channel: captures the onSubscribed/onReject callbacks so a test can drive
// the stream, and records every updateFilter payload so we can assert the wire effect of a reject revert.
interface Harness {
  connection: ConnectionClient;
  emitSubscribed: (info: SubscribedInfo) => void;
  emitReject: (rejection: SubscribeRejection) => void;
  updateFilterCalls: string[];
}

function makeHarness(): Harness {
  let subscribedCb: ((info: SubscribedInfo) => void) | undefined;
  let rejectCb: ((rejection: SubscribeRejection) => void) | undefined;
  const updateFilterCalls: string[] = [];
  const channel: SubscriptionChannel = {
    subId: 1,
    onSubscribed: (cb) => {
      subscribedCb = cb;
      return () => undefined;
    },
    onDelta: () => () => undefined,
    onReject: (cb) => {
      rejectCb = cb;
      return () => undefined;
    },
    onStatus: () => () => undefined,
    setViewport: vi.fn(),
    updateSort: vi.fn(),
    updateExpanded: vi.fn(),
    updateFilter: vi.fn((filter: string) => updateFilterCalls.push(filter)),
    unsubscribe: vi.fn(),
  };
  const connection = {
    subscribe: (): SubscriptionChannel => channel,
  } as unknown as ConnectionClient;
  return {
    connection,
    emitSubscribed: (info) => subscribedCb?.(info),
    emitReject: (rejection) => rejectCb?.(rejection),
    updateFilterCalls,
  };
}

function tableConfig(overrides: Partial<TableViewConfig> = {}): TableViewConfig {
  return {
    columns: [{ ref: 'symbol', flashOnChange: false, searchable: true }],
    columnGroups: [],
    editable: [],
    userFilter: true,
    search: false,
    defaultSort: [{ column: 'symbol', dir: 'asc' }],
    ...overrides,
  };
}

function view(config: TableViewConfig): ViewModel {
  return {
    id: 'view.prices',
    title: 'Prices',
    panelType: 'table',
    table: 'prices',
    columns: [{ ref: 'symbol', flashOnChange: false }],
    defaultSort: [{ column: 'symbol', dir: 'asc' }],
    tableConfig: config,
    requiredRoles: [],
  };
}

describe('mountTableView filter/search', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  it('re-sends the last-good filter on a non-terminal reject (corrects the worker spec, not just the UI)', () => {
    const h = makeHarness();
    const dispose = mountTableView(container, view(tableConfig()), h.connection);
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    // Type a filter → after the debounce it goes to the wire as a non-empty structured filter.
    const inputEl = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
    expect(inputEl).not.toBeNull();
    if (inputEl) {
      inputEl.value = 'AAP';
      inputEl.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
    expect(h.updateFilterCalls.at(-1)).toContain('AAP');

    // The server rejects it (non-terminal). The revert must re-send the last-good (empty) filter so the
    // worker's optimistically-cached bad filter is overwritten — otherwise a later sort/reconnect resends it.
    h.emitReject({ code: 4, message: 'invalid filter', terminal: false });
    expect(h.updateFilterCalls.at(-1)).toBe(''); // re-sent the reverted no-filter
    dispose();
  });

  it('does not render filter/search controls for a hierarchical view (server rejects tree+filter)', () => {
    const h = makeHarness();
    const config = tableConfig({ search: true, hierarchy: { parentKey: 'parent' } });
    const dispose = mountTableView(container, view(config), h.connection);
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(container.querySelector('.sc-filter-row')).toBeNull();
    expect(container.querySelector('.sc-search-input')).toBeNull();
    dispose();
  });
});
