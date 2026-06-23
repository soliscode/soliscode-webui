import { ThemeEngine, type ThemeDefinition, type ThemeStore } from '@soliscode/theme';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ThemeEditor } from './theme-editor.js';

/** An in-memory ThemeStore (the connection-backed store is unit-tested separately). */
function fakeStore(): ThemeStore & { saved: ThemeDefinition[]; deleted: string[] } {
  const saved: ThemeDefinition[] = [];
  const deleted: string[] = [];
  return {
    saved,
    deleted,
    list: () => Promise.resolve([...saved]),
    put: (theme) => {
      saved.push(theme);
      return Promise.resolve(theme.id);
    },
    delete: (id) => {
      deleted.push(id);
      return Promise.resolve();
    },
  };
}

describe('ThemeEditor', () => {
  it('lists the built-in color themes with provenance and offers copy-only (no delete)', () => {
    const engine = new ThemeEngine({ store: fakeStore() });
    render(<ThemeEditor engine={engine} />);

    expect(screen.getByText('theme.light')).toBeInTheDocument();
    expect(screen.getByText('theme.dark')).toBeInTheDocument();
    expect(screen.getAllByText('builtin').length).toBeGreaterThanOrEqual(2);
    // No user themes yet ⇒ no Delete actions (built-in/app are read-only, copy-to-edit).
    expect(screen.queryByText('Delete')).toBeNull();
    expect(screen.getAllByText('Copy').length).toBeGreaterThanOrEqual(2);
  });

  it('New theme opens a draft pane with an editable name', () => {
    const engine = new ThemeEngine({ store: fakeStore() });
    render(<ThemeEditor engine={engine} />);
    fireEvent.click(screen.getByText('New theme'));
    expect(screen.getByLabelText('Theme name')).toBeInTheDocument();
  });

  it('copy → rename → save persists an owned theme and records audit actions', async () => {
    const store = fakeStore();
    const engine = new ThemeEngine({ store });
    const onAction = vi.fn();
    render(<ThemeEditor engine={engine} onAction={onAction} />);

    fireEvent.click(screen.getAllByText('Copy')[0] as HTMLElement);
    fireEvent.change(screen.getByLabelText('Theme name'), { target: { value: 'Sunset' } });
    fireEvent.click(screen.getByText('Save'));

    await waitFor(() => {
      expect(store.saved).toHaveLength(1);
    });
    expect(store.saved[0]?.name).toBe('Sunset');
    expect(onAction).toHaveBeenCalledWith(
      'theme.copy',
      expect.objectContaining({ from: 'theme.light' })
    );
    expect(onAction).toHaveBeenCalledWith(
      'theme.save',
      expect.objectContaining({ name: 'Sunset' })
    );
    // The saved theme now appears as an owned (deletable) entry.
    expect(screen.getByText('Sunset')).toBeInTheDocument();
    expect(screen.getByText('Delete')).toBeInTheDocument();
  });

  it('deletes an owned theme through the engine + store and records the action', async () => {
    const store = fakeStore();
    const engine = new ThemeEngine({ store });
    const onAction = vi.fn();
    render(<ThemeEditor engine={engine} onAction={onAction} />);

    // Create + save one owned theme.
    fireEvent.click(screen.getByText('New theme'));
    fireEvent.click(screen.getByText('Save'));
    await waitFor(() => {
      expect(store.saved).toHaveLength(1);
    });

    fireEvent.click(screen.getByText('Delete'));
    await waitFor(() => {
      expect(store.deleted).toHaveLength(1);
    });
    expect(onAction).toHaveBeenCalledWith(
      'theme.delete',
      expect.objectContaining({ id: store.deleted[0] })
    );
  });

  it('surfaces a save failure and keeps the draft open', async () => {
    const store = fakeStore();
    store.put = () => Promise.reject(new Error('resource limit'));
    const engine = new ThemeEngine({ store });
    render(<ThemeEditor engine={engine} />);

    fireEvent.click(screen.getByText('New theme'));
    fireEvent.click(screen.getByText('Save'));

    expect(await screen.findByText('resource limit')).toBeInTheDocument(); // error surfaced
    expect(screen.getByLabelText('Theme name')).toBeInTheDocument(); // draft stays open
  });
});
