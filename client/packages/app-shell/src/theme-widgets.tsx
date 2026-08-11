/**
 * The theme axis setting widgets (ADR-0023 §5, amended by #110): `theme.color` / `theme.density`
 * render the same engine-driven DROPDOWN in BOTH the Settings dialog row and the topbar pin
 * strip — theme ids
 * are runtime-dynamic (user themes load async), so the options come from the {@link ThemeEngine},
 * never the declaration. The widget is NOT the applier (#89 unchanged): `commit` reports the
 * user's pick; the shell's apply-effects drive the engine off the persisted setting. The engine
 * reaches the widgets via context (registry registration is module-global; engines are
 * per-window), and the displayed value tracks the ENGINE's active selection.
 */
import { Select } from 'antd';
import { createContext, useContext, useEffect, useState, type ReactElement } from 'react';
import { registerSettingWidget, type SettingWidgetProps } from '@soliscode/settings';
import type { ThemeEngine } from '@soliscode/theme';

export interface ThemeWidgetHost {
  engine: ThemeEngine;
  /** #89: a pick before the persisted settings load would be overwritten by it — gate commits. */
  settingsLoaded: boolean;
}

export const ThemeEngineContext = createContext<ThemeWidgetHost | null>(null);

/** Strip the `theme.`/`density.` namespace for a compact option label. */
function label(id: string): string {
  return id.replace(/^(theme|density)\./, '');
}

function ThemeAxisWidget({
  axis,
  commit,
}: {
  axis: 'color' | 'density';
  commit: (next: unknown) => void;
}): ReactElement | null {
  const host = useContext(ThemeEngineContext);
  const engine = host?.engine ?? null;
  // Track the engine's registrations + active selection live (user themes load async; a switch
  // from ANY surface must reflect here).
  const [, bump] = useState(0);
  useEffect(() => {
    if (engine === null) {
      return;
    }
    return engine.onChange(() => {
      bump((n) => n + 1);
    });
  }, [engine]);
  if (host === null || engine === null) {
    console.warn('[theme-widgets] no ThemeEngineContext — theme axis widget cannot render');
    return null;
  }
  return (
    // data-theme-switcher: the e2e/test hook carried over from the retired hardcoded switcher.
    // A DROPDOWN (not a Segmented strip, #110): the theme list grows with user themes, and the
    // closed select keeps the topbar cluster compact.
    <span data-theme-switcher="">
      <Select
        size="small"
        disabled={!host.settingsLoaded}
        aria-label={axis === 'color' ? 'Color theme' : 'Density'}
        value={engine.current()[axis]}
        options={engine.list(axis).map((t) => ({ value: t.id, label: label(t.id) }))}
        popupMatchSelectWidth={false}
        style={{ minWidth: axis === 'color' ? 90 : 110 }}
        onChange={(value) => {
          commit(value);
        }}
      />
    </span>
  );
}

let registered = false;

/**
 * Register the theme axis widgets (idempotent; called from the shell module). Both declare a
 * compact rendition — they are the framework's default topbar pins.
 */
export function registerThemeWidgets(): void {
  if (registered) {
    return;
  }
  registered = true;
  registerSettingWidget('theme-color', {
    compact: true,
    widget: ({ commit }: SettingWidgetProps) => <ThemeAxisWidget axis="color" commit={commit} />,
  });
  registerSettingWidget('theme-density', {
    compact: true,
    widget: ({ commit }: SettingWidgetProps) => <ThemeAxisWidget axis="density" commit={commit} />,
  });
}
