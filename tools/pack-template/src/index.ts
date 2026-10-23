/**
 * The pack's entry: its DEFAULT export is the pack (the shell reads nothing else). `id` and `version`
 * must equal pack.json's, and there is one mount per declared view-type NAME.
 */
import { definePack } from '@soliscode/panel-sdk';

import { listMount } from './list.js';

export default definePack({
  id: 'example',
  version: '1.0.0',
  contract: 1,
  views: { list: listMount },
});
