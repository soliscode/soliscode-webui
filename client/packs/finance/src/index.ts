/**
 * The finance panel pack (ADR-0045 D9): `finance.candlestick`, `finance.order-book`,
 * `finance.depth-chart`, `finance.time-and-sales` and `finance.depth-ladder`.
 *
 * Imports only `@soliscode/panel-sdk` and the shared modules (ECharts here). That restriction is the
 * point: the pack is the proof that the public contract is enough for a real panel, so a building block
 * it needs that is not SDK API is a contract gap to close in the SDK, never a private import
 * (`.dependency-cruiser.cjs` enforces it).
 *
 * `id` and `version` must equal `pack.json` (the shell refuses a module that disagrees with the
 * declaration it registered; a test pins them equal).
 */
import { definePack } from '@soliscode/panel-sdk';

import { candlestickMount } from './candlestick.js';
import { depthChartMount } from './depth-chart.js';
import { depthLadderMount } from './depth-ladder.js';
import { orderBookMount } from './order-book.js';
import { timeAndSalesMount } from './time-and-sales.js';

export default definePack({
  id: 'finance',
  version: '1.0.0',
  contract: 1,
  views: {
    candlestick: candlestickMount(),
    'order-book': orderBookMount(),
    'depth-chart': depthChartMount(),
    'time-and-sales': timeAndSalesMount(),
    'depth-ladder': depthLadderMount(),
  },
});
