import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { IntentDisambiguationModal } from './intent-disambiguation.js';
import type { IntentHandler } from './intent-resolver.js';

const handlers: IntentHandler[] = [
  { panelId: 'panel.a', title: 'Chart A' },
  { panelId: 'panel.b', title: 'Chart B' },
];

describe('IntentDisambiguationModal (#69)', () => {
  it('is hidden when intent is null and shown with a button per candidate when set', () => {
    const { rerender } = render(
      <IntentDisambiguationModal intent={null} handlers={[]} onPick={vi.fn()} onCancel={vi.fn()} />
    );
    expect(screen.queryByRole('button', { name: 'Chart A' })).toBeNull();

    rerender(
      <IntentDisambiguationModal
        intent="ViewChart"
        handlers={handlers}
        onPick={vi.fn()}
        onCancel={vi.fn()}
      />
    );
    expect(screen.getByRole('button', { name: 'Chart A' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Chart B' })).toBeInTheDocument();
  });

  it('calls onPick with the chosen panel id', () => {
    const onPick = vi.fn();
    render(
      <IntentDisambiguationModal
        intent="ViewChart"
        handlers={handlers}
        onPick={onPick}
        onCancel={vi.fn()}
      />
    );
    fireEvent.click(screen.getByRole('button', { name: 'Chart B' }));
    expect(onPick).toHaveBeenCalledWith('panel.b');
  });

  it('calls onCancel on Escape', () => {
    const onCancel = vi.fn();
    render(
      <IntentDisambiguationModal
        intent="ViewChart"
        handlers={handlers}
        onPick={vi.fn()}
        onCancel={onCancel}
      />
    );
    fireEvent.keyDown(document.querySelector('.ant-modal-wrap') ?? document.body, {
      key: 'Escape',
    });
    expect(onCancel).toHaveBeenCalled();
  });
});
