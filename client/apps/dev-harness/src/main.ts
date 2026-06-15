import { createConnectionClient, PanelStore } from '@soliscode/connection';
import { SolisGrid } from '@soliscode/components';

const stateEl = document.querySelector('[data-testid="state"]');
const sessionEl = document.querySelector('[data-testid="session"]');
const totalEl = document.querySelector('[data-testid="total"]');
const gridEl = document.querySelector<HTMLElement>('[data-testid="grid"]');

const worker = new SharedWorker(new URL('./swp.worker.ts', import.meta.url), {
  type: 'module',
  name: 'swp',
});

// The monolith terminates the WebSocket on port 8080 (the page is served separately by Vite).
const wsUrl = `ws://${location.hostname}:8080/swp`;
const client = createConnectionClient(worker, wsUrl);

client.onStatus((status) => {
  if (stateEl) {
    stateEl.textContent = status.state;
  }
  if (sessionEl) {
    sessionEl.textContent = status.sessionId ?? '';
  }
});

// Subscribe to the simulator-fed prices table and render it in the virtualized grid.
const store = new PanelStore();
const channel = client.subscribe({
  tableRef: 'prices',
  sort: [{ column: 'symbol', dir: 'asc' }],
  first: 0,
  last: 49,
  cadenceMs: 100,
});
channel.onDelta((delta) => {
  store.applyDelta(delta);
});

store.onChange(() => {
  if (totalEl) {
    totalEl.textContent = String(store.total());
  }
});

if (gridEl) {
  new SolisGrid(gridEl, store, {
    columns: [
      { id: 'symbol', title: 'Symbol' },
      { id: 'price', title: 'Price', flashOnChange: true },
      { id: 'bidSize', title: 'Bid' },
      { id: 'askSize', title: 'Ask' },
    ],
    rowHeight: 24,
    overscan: 10,
    initialSort: { column: 'symbol', dir: 'asc' },
    onViewport: (first, last) => {
      channel.setViewport(first, last);
    },
    onSort: (column, dir) => {
      channel.updateSort([{ column, dir }]);
    },
  });
}
