/**
 * The finance panel pack (ADR-0045 D9): `finance.candlestick`, `finance.order-book`,
 * `finance.depth-chart`, `finance.time-and-sales` and `finance.depth-ladder`.
 *
 * Imports only `@soliscode/panel-sdk` and the shared modules (ECharts here). That restriction is the
 * point: the pack is the proof that the public contract is enough for a real panel, so a building block
 * it needs that is not SDK API is a contract gap to close in the SDK, never a private import
 * (`.dependency-cruiser.cjs` enforces it).
 *
 * `id`, `version` and `contract` must equal `pack.json` (the shell refuses a module that disagrees with the
 * declaration it registered; a test pins them equal).
 */
import { definePack, type MountPanel, type MountPanel2 } from '@soliscode/panel-sdk';

import { candlestickMount } from './candlestick.js';
import { withoutCommands } from './commandless-context.js';
import { depthChartMount } from './depth-chart.js';
import { depthLadderMount } from './depth-ladder.js';
import { orderBookMount } from './order-book.js';
import { timeAndSalesMount } from './time-and-sales.js';

/** Each view type's own mount: only the ladder's takes contract 2's context. */
export interface FinanceMounts {
  readonly candlestick: MountPanel;
  readonly orderBook: MountPanel;
  readonly depthChart: MountPanel;
  readonly timeAndSales: MountPanel;
  readonly depthLadder: MountPanel2;
}

/**
 * The registration (#299, ADR-0048 D4): the pack is contract 2, so the shell hands every mount a
 * context with `commands`; every panel but the ladder is registered through `withoutCommands`, so the
 * key is absent from what it receives. Exported so a test can pass probes and see what each receives.
 */
export function financeViews(m: FinanceMounts): Record<string, MountPanel2> {
  const commandless =
    (mount: MountPanel): MountPanel2 =>
    (element, ctx) =>
      mount(element, withoutCommands(ctx));
  return {
    candlestick: commandless(m.candlestick),
    'order-book': commandless(m.orderBook),
    'depth-chart': commandless(m.depthChart),
    'time-and-sales': commandless(m.timeAndSales),
    'depth-ladder': m.depthLadder,
  };
}

export default definePack({
  id: 'finance',
  version: '1.1.0',
  contract: 2,
  views: financeViews({
    candlestick: candlestickMount(),
    orderBook: orderBookMount(),
    depthChart: depthChartMount(),
    timeAndSales: timeAndSalesMount(),
    depthLadder: depthLadderMount(),
  }),
});
