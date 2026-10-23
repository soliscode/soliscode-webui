/**
 * The finance panel pack (ADR-0045 D9): `finance.candlestick`.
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

export default definePack({
  id: 'finance',
  version: '1.0.0',
  contract: 1,
  views: { candlestick: candlestickMount() },
});
