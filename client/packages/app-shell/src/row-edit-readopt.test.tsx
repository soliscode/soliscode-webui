/**
 * A row-editing form's re-adoption (ADR-0055 D9): an additive update (here a layout) re-renders the form in
 * place on the same row and leaves it submittable; only `stale` blocks it. The record view's subscription is
 * mocked: this pins what `mountRowEditForm` does with its presenter, not the state machine.
 */
import type { CommandDefinition } from '@soliscode/components';
import type { ConnectionClient, FrameScheduler, PanelRow } from '@soliscode/connection';
import type { CommandTracker } from '@soliscode/data';
import { screen, waitFor } from '@testing-library/react';
import { createRoot, type Root } from 'react-dom/client';
import { describe, expect, it, vi } from 'vitest';

import type { ViewModel } from './interpreter.js';
import type { MountPortal } from './portal-mount.js';
import type { RecordPresenter } from './record-view.js';

const captured: { presenter?: RecordPresenter } = {};
vi.mock('./record-view.js', () => ({
  mountRecordView: (...args: unknown[]) => {
    captured.presenter = args[6] as RecordPresenter;
    return { params: { set: () => undefined }, dispose: () => undefined };
  },
}));

const { mountRowEditForm } = await import('./row-edit-form.js');

const COMMAND: CommandDefinition = {
  id: 'cmd.amend',
  title: 'Amend',
  timeoutMs: 1000,
  params: [
    { id: 'orderId', type: 'string', required: true, title: 'Order' },
    { id: 'qty', type: 'int64', title: 'Qty' },
  ],
};

const VIEW = {
  id: 'amend',
  type: 'form',
  command: 'cmd.amend',
  table: 'orders',
  keyColumns: ['orderId'],
  params: { orderId: { scopes: 'orderId' } },
  form: { onSuccess: 'keep', load: { orderId: 'orderId', qty: 'qty' } },
  columns: [],
  defaultSort: [],
} as unknown as ViewModel;

function portal(): MountPortal {
  let root: Root | undefined;
  return (_key, host) => ({
    render: (node) => {
      root ??= createRoot(host);
      root.render(node);
    },
    dispose: () => undefined,
  });
}

describe('mountRowEditForm readopt (D9)', () => {
  it('re-renders a changed layout in place, and only a stale binding blocks submit', async () => {
    const container = document.createElement('div');
    document.body.append(container);
    const mounted = mountRowEditForm(container, VIEW, 'p/amend', {
      connection: {} as ConnectionClient,
      frames: {} as FrameScheduler,
      tracker: { submit: vi.fn() } as unknown as CommandTracker,
      getCommand: () => COMMAND,
      mountPortal: portal(),
    });
    const body = document.createElement('div');
    container.append(body);
    captured.presenter?.attach(body);
    const row = { key: 'O-1', index: 0, fields: { orderId: 'O-1', qty: 5 } } as PanelRow;
    captured.presenter?.present({
      state: 'found',
      row,
      refusal: '',
      scope: { orderId: 'O-1' },
      generation: 1,
    });
    expect(await screen.findByLabelText('Qty')).toHaveValue('5');

    const next = {
      ...VIEW,
      form: {
        ...VIEW.form,
        layout: { sections: [{ title: 'Change', fields: ['orderId', 'qty'] }] },
      },
    } as ViewModel;
    expect(mounted.readopt?.(next)).toBe('adopted');
    expect(await screen.findByText('Change')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeEnabled();

    mounted.stale?.();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
    });
    expect(
      mountRowEditForm(container, VIEW, 'p/x', {
        connection: {} as ConnectionClient,
        frames: {} as FrameScheduler,
        tracker: { submit: vi.fn() } as unknown as CommandTracker,
        getCommand: () => undefined,
        mountPortal: portal(),
      }).readopt?.(next)
    ).toBe('needs-reload');
    container.remove();
  });
});
