/**
 * The pack's entry: its DEFAULT export is the pack (the shell reads nothing else). `id`, `version` and
 * `contract` must equal pack.json's, and there is one mount per declared view-type NAME.
 *
 * Contract 2 adds `ctx.commands` (ADR-0048): a view type may declare command intents in pack.json, and
 * an application maps them to its own commands. A panel that sends types its mount `MountPanel2`; this
 * list sends nothing, so it stays a `MountPanel`, whose context has no `commands` to reach.
 */
import { definePack } from '@soliscode/panel-sdk';

import { listMount } from './list.js';

export default definePack({
  id: 'example',
  version: '1.0.0',
  contract: 2,
  views: { list: listMount },
});
