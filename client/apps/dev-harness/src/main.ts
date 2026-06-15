import { createConnectionClient, PanelStore } from '@soliscode/connection';

const stateEl = document.querySelector('[data-testid="state"]');
const sessionEl = document.querySelector('[data-testid="session"]');
const totalEl = document.querySelector('[data-testid="total"]');
const rowsEl = document.querySelector('[data-testid="rows"]');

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

// Subscribe to the simulator-fed prices table and render the conflated viewport.
const store = new PanelStore();
const channel = client.subscribe({
  tableRef: 'prices',
  sort: [{ column: 'symbol', dir: 'asc' }],
  first: 0,
  last: 19,
  cadenceMs: 100,
});
channel.onDelta((delta) => {
  store.applyDelta(delta);
});

store.onChange(() => {
  if (totalEl) {
    totalEl.textContent = String(store.total());
  }
  if (!rowsEl) {
    return;
  }
  const rows = store.rows().map((row) => {
    const tr = document.createElement('tr');
    tr.dataset['key'] = row.key;
    const symbol = document.createElement('td');
    symbol.textContent = String(row.fields['symbol'] ?? row.key);
    const price = document.createElement('td');
    price.dataset['testid'] = 'price';
    price.textContent = String(row.fields['price'] ?? '');
    tr.append(symbol, price);
    return tr;
  });
  rowsEl.replaceChildren(...rows);
});
