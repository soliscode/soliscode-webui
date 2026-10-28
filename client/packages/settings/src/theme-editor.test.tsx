import { ThemeEngine, type ThemeDefinition, type ThemeStore } from '@soliscode/theme';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { colorToToken, ThemeEditor } from './theme-editor.js';

/** A minimal stand-in for antd's picked-colour object (only the three methods colorToToken reads). */
const fakeColor = (a: number, hex: string, rgba: string): Parameters<typeof colorToToken>[0] =>
  ({
    toRgb: () => ({ r: 0, g: 0, b: 0, a }),
    toRgbString: () => rgba,
    toHexString: () => hex,
  }) as unknown as Parameters<typeof colorToToken>[0];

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

  it('exposes the semantic anchors (not seeds) as the primary editing surface (ADR-0020)', () => {
    const engine = new ThemeEngine({ store: fakeStore() });
    render(<ThemeEditor engine={engine} />);
    fireEvent.click(screen.getByText('New theme'));
    // Built-in-derived drafts carry the ~15 anchors and no seeds: the anchor pickers are the surface,
    // and the legacy "Advanced: seed ramps" panel is absent when there are no seeds.
    expect(screen.getByLabelText('--sc-color-primary')).toBeInTheDocument();
    expect(screen.getByLabelText('--sc-color-bg-base')).toBeInTheDocument();
    expect(screen.getByText('Primary')).toBeInTheDocument();
    expect(screen.queryByText('Advanced: seed ramps')).toBeNull();
  });

  it('editing an anchor saves the overridden semantic value', async () => {
    const store = fakeStore();
    const engine = new ThemeEngine({ store });
    render(<ThemeEditor engine={engine} />);

    fireEvent.click(screen.getByText('New theme'));
    // The anchor picker exposes the token name as its aria-label; saving persists the draft's semantic.
    expect(screen.getByLabelText('--sc-color-primary')).toBeInTheDocument();
    fireEvent.click(screen.getByText('Save'));
    await waitFor(() => {
      expect(store.saved).toHaveLength(1);
    });
    const saved = store.saved[0];
    expect(saved?.kind).toBe('color');
    if (saved?.kind === 'color') {
      expect(saved.tokens.semantic?.['--sc-color-primary']).toBe('#1677ff');
    }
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

  it('lists a saved theme the engine refused (#310) and deletes it, so it stops counting toward the cap', async () => {
    const store = fakeStore();
    store.saved.push({
      id: 'user.old',
      name: 'Old theme',
      kind: 'color',
      mode: 'light',
      tokens: { semantic: { '--sc-color-text': 'hsl(0 0% 10%)' } },
    });
    const engine = new ThemeEngine({ store });
    const skipped = await engine.loadUserThemes();
    expect(skipped.map((s) => s.id)).toEqual(['user.old']);
    const onAction = vi.fn();
    const { container } = render(<ThemeEditor engine={engine} onAction={onAction} />);
    const row = container.querySelector('[data-theme-unusable="user.old"]');
    expect(row?.textContent).toContain('Old theme');
    expect(row?.textContent).toContain('unusable');
    // Not offered for copy or selection: it never reached the registered list.
    expect(container.querySelector('[data-theme-copy="user.old"]')).toBeNull();
    fireEvent.click(within(row as HTMLElement).getByText('Delete'));
    await waitFor(() => {
      expect(store.deleted).toEqual(['user.old']);
    });
    expect(engine.unusableThemes()).toEqual([]);
    expect(onAction).toHaveBeenCalledWith('theme.delete', { id: 'user.old' });
  });

  it('deleting an unusable save that shares its id with a built-in keeps the built-in (Codex review, !487)', async () => {
    const store = fakeStore();
    store.saved.push({
      id: 'theme.light',
      kind: 'color',
      mode: 'light',
      tokens: { semantic: { '--sc-color-text': 'hsl(0 0% 10%)' } },
    });
    const engine = new ThemeEngine({ store });
    await engine.loadUserThemes();
    expect(engine.unusableThemes().map((t) => t.id)).toEqual(['theme.light']);
    engine.setColorTheme('theme.light'); // the colliding built-in is the ACTIVE theme
    await engine.deleteTheme('theme.light');
    expect(store.deleted).toEqual(['theme.light']);
    expect(engine.list('color').map((t) => t.id)).toContain('theme.light');
    expect(engine.current().color).toBe('theme.light');
    // The same with a colliding dark built-in: deleting it must not switch the active theme to light.
    store.saved.splice(0, store.saved.length, {
      id: 'theme.dark',
      kind: 'color',
      mode: 'dark',
      tokens: { semantic: { '--sc-color-text': 'hsl(0 0% 90%)' } },
    });
    await engine.loadUserThemes();
    engine.setColorTheme('theme.dark');
    await engine.deleteTheme('theme.dark');
    expect(engine.current().color).toBe('theme.dark');
  });

  it('deleting the ACTIVE unusable save (selected though it never registered) falls back to the default', async () => {
    const store = fakeStore();
    store.saved.push({
      id: 'user.old',
      kind: 'color',
      mode: 'light',
      tokens: { semantic: { '--sc-color-text': 'hsl(0 0% 10%)' } },
    });
    const engine = new ThemeEngine({ store });
    await engine.loadUserThemes();
    engine.setColorTheme('user.old'); // a stored preference naming the refused theme
    await engine.deleteTheme('user.old');
    expect(engine.current().color).toBe('theme.light');
  });

  it('the engine refuses to delete an id that is neither a registered nor an unusable user theme', async () => {
    const engine = new ThemeEngine({ store: fakeStore() });
    await expect(engine.deleteTheme('theme.light')).rejects.toThrow(/not an owned theme/);
    await expect(engine.deleteTheme('user.nope')).rejects.toThrow(/not an owned theme/);
  });

  it('colorToToken keeps opaque colours as hex and preserves alpha as rgba (never 8-digit hex)', () => {
    // Opaque → clean 6-digit hex (the contrast lint parses #rrggbb).
    expect(colorToToken(fakeColor(1, '#1677ff', 'rgb(22, 119, 255)'))).toBe('#1677ff');
    // Alpha < 1 (text/overlay anchors) → rgba(), NOT the 8-digit hex the oklch parser would reject.
    expect(colorToToken(fakeColor(0.88, '#000000e0', 'rgba(0, 0, 0, 0.88)'))).toBe(
      'rgba(0, 0, 0, 0.88)'
    );
  });

  it('tucks legacy seed ramps behind an Advanced panel for a seeded theme', () => {
    const engine = new ThemeEngine({ store: fakeStore() });
    // A legacy (pre-ADR-0020) app theme that still ships Tier-0 seeds alongside its anchors.
    const legacy: ThemeDefinition = {
      id: 'app.legacy',
      name: 'Legacy',
      kind: 'color',
      mode: 'light',
      provenance: 'app',
      tokens: {
        ref: { seeds: { brand: '#3366cc' }, ramps: {} },
        semantic: { '--sc-color-primary': '#3366cc' },
      },
    };
    engine.registerThemes([legacy]);
    render(<ThemeEditor engine={engine} />);

    // Copy the seeded theme (last list entry: light, dark, legacy) into a draft.
    const copyButtons = screen.getAllByText('Copy');
    fireEvent.click(copyButtons[copyButtons.length - 1] as HTMLElement);
    // Anchors stay the primary surface; the seed ramp lives behind the Advanced panel.
    expect(screen.getByLabelText('--sc-color-primary')).toBeInTheDocument();
    fireEvent.click(screen.getByText('Advanced: seed ramps'));
    expect(screen.getByLabelText('brand seed')).toBeInTheDocument();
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
