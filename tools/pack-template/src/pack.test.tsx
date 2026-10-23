import { assertPack, fakePanel, viewTypeOf } from '@soliscode/panel-sdk/testing';
import { describe, expect, it } from 'vitest';

import declaration from '../pack.json';

import { listMount } from './list.js';

describe('the example pack', () => {
  // The kit: the module agrees with pack.json, and every declared type mounts, updates and disposes on
  // the context the shell would give it, with valid, partial and absent data.
  it('passes the panel pack kit', async () => {
    await assertPack(await import('./index.js'), declaration);
  });

  // Your own tests drive the same fake context.
  it('lists each row by its label', async () => {
    const panel = fakePanel(viewTypeOf(declaration, 'example.list'));
    const instance = listMount(panel.element, panel.ctx);
    await panel.flush();
    expect(panel.element.textContent).toContain('label-0');
    panel.change();
    await panel.flush();
    expect(panel.element.textContent).toContain('label-3');
    instance.dispose();
    await panel.close();
  });
});
