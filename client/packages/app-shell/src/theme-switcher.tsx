import type { ThemeEngine } from '@soliscode/theme';
import { Segmented, Space } from 'antd';
import type { ReactElement } from 'react';

/** Strip the `theme.`/`density.` namespace for a compact option label. */
function label(id: string): string {
  return id.replace(/^(theme|density)\./, '');
}

/**
 * The runtime color + density switcher (settings.md / theme-engine.md). Lists the engine's
 * registered themes per axis as segmented controls and switches on change — the engine repaints
 * `:root` and emits `onChange`, which the app shell observes to re-derive the AntD/dockview theme.
 * (Selection is not yet settings-persisted; that lands with the WS_* settings resource — issue #54.)
 *
 * {@code onSelect} fires only on a USER selection (not a programmatic/engine-driven change), so the
 * shell can record it as an audit action (doc 10) without double-counting non-interactive repaints.
 */
export function ThemeSwitcher({
  engine,
  onSelect,
}: {
  engine: ThemeEngine;
  onSelect?: (axis: 'color' | 'density', value: string) => void;
}): ReactElement {
  const current = engine.current();
  return (
    <Space size="middle" data-theme-switcher="">
      <Segmented
        size="small"
        aria-label="Color theme"
        value={current.color}
        options={engine.list('color').map((t) => ({ value: t.id, label: label(t.id) }))}
        onChange={(value) => {
          engine.setColorTheme(value);
          onSelect?.('color', value);
        }}
      />
      <Segmented
        size="small"
        aria-label="Density"
        value={current.density}
        options={engine.list('density').map((t) => ({ value: t.id, label: label(t.id) }))}
        onChange={(value) => {
          engine.setDensity(value);
          onSelect?.('density', value);
        }}
      />
    </Space>
  );
}
