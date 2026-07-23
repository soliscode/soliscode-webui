import type { ThemeEngine } from '@soliscode/theme';
import { Segmented, Space } from 'antd';
import type { ReactElement } from 'react';

/** Strip the `theme.`/`density.` namespace for a compact option label. */
function label(id: string): string {
  return id.replace(/^(theme|density)\./, '');
}

/**
 * The runtime color + density switcher (settings.md / theme-engine.md). Lists the engine's
 * registered themes per axis as segmented controls; the displayed value tracks the engine's active
 * selection (kept current by the app shell as the persisted setting applies).
 *
 * The switcher is NOT the applier (#89): {@code onSelect} reports the USER's pick to the shell, which
 * writes the global `theme.color` / `theme.density` setting; a settings apply-effect then drives
 * {@link ThemeEngine.setColorTheme}/{@link ThemeEngine.setDensity}. One authority (the setting) keeps the
 * selection consistent across reloads + windows, rather than the switcher and settings both mutating the
 * engine. (The setting write is optimistic-synchronous, so the switch is still immediate.)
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
          onSelect?.('color', value);
        }}
      />
      <Segmented
        size="small"
        aria-label="Density"
        value={current.density}
        options={engine.list('density').map((t) => ({ value: t.id, label: label(t.id) }))}
        onChange={(value) => {
          onSelect?.('density', value);
        }}
      />
    </Space>
  );
}
