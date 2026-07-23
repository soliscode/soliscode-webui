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
 *
 * `disabled` until persisted settings have loaded: a pick made before `load()` resolves would be
 * overwritten by the loaded server value (which reseeds the setting map), silently losing the choice. The
 * engine already shows the user's theme from the localStorage fast-path during that brief window (#89).
 */
export function ThemeSwitcher({
  engine,
  onSelect,
  disabled = false,
}: {
  engine: ThemeEngine;
  onSelect?: (axis: 'color' | 'density', value: string) => void;
  disabled?: boolean;
}): ReactElement {
  const current = engine.current();
  return (
    <Space size="middle" data-theme-switcher="">
      <Segmented
        size="small"
        disabled={disabled}
        aria-label="Color theme"
        value={current.color}
        options={engine.list('color').map((t) => ({ value: t.id, label: label(t.id) }))}
        onChange={(value) => {
          onSelect?.('color', value);
        }}
      />
      <Segmented
        size="small"
        disabled={disabled}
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
