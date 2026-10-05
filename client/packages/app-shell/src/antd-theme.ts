import { UI_FONT_FAMILY, type TokenMap } from '@soliscode/theme';
import { theme as antdTheme, type ThemeConfig } from 'antd';

/**
 * Bridge the resolved `--sc-*` tokens + the active mode into an AntD `ConfigProvider` theme
 * (theme-engine.md §AntD bridge): the semantic tier → colors (stable across seed restyles; the dark
 * algorithm handles AntD's derived tokens), and the density tier → control height / font size /
 * padding. Lives in the app shell (where antd is available) so `@soliscode/theme` stays
 * dependency-free.
 */
export function deriveAntdTheme(tokens: Readonly<TokenMap>, mode: 'light' | 'dark'): ThemeConfig {
  const pick = (name: `--sc-${string}`, fallback: string): string => {
    const value = tokens[name];
    return value !== undefined && value !== '' ? value : fallback;
  };
  const pickPx = (name: `--sc-${string}`, fallback: number): number => {
    const value = tokens[name];
    const parsed = value !== undefined ? Number.parseInt(value, 10) : Number.NaN;
    return Number.isNaN(parsed) ? fallback : parsed;
  };
  return {
    algorithm: mode === 'dark' ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm,
    token: {
      // Semantic anchors → AntD v5 seed tokens, near-1:1 (ADR-0020).
      colorBgBase: pick('--sc-color-bg-base', mode === 'dark' ? '#141414' : '#f5f5f5'),
      colorBgLayout: pick('--sc-color-bg-base', mode === 'dark' ? '#141414' : '#f5f5f5'),
      colorBgContainer: pick('--sc-color-bg-surface', mode === 'dark' ? '#1f1f1f' : '#ffffff'),
      colorBgElevated: pick('--sc-color-bg-elevated', mode === 'dark' ? '#262626' : '#ffffff'),
      // Text → AntD *map* tokens (colorText/…), NOT colorTextBase: the anchors already carry the
      // final alpha'd values, so feeding colorTextBase (the seed AntD re-derives the ramp from) would
      // wash component text out. Map the resolved values straight through (ADR-0020 Tier-1 table).
      colorText: pick(
        '--sc-color-text',
        mode === 'dark' ? 'rgba(255, 255, 255, 0.85)' : 'rgba(0, 0, 0, 0.88)'
      ),
      colorTextSecondary: pick(
        '--sc-color-text-secondary',
        mode === 'dark' ? 'rgba(255, 255, 255, 0.65)' : 'rgba(0, 0, 0, 0.65)'
      ),
      colorTextDisabled: pick(
        '--sc-color-text-disabled',
        mode === 'dark' ? 'rgba(255, 255, 255, 0.30)' : 'rgba(0, 0, 0, 0.25)'
      ),
      colorPrimary: pick('--sc-color-primary', mode === 'dark' ? '#1668dc' : '#1677ff'),
      colorSuccess: pick('--sc-color-success', mode === 'dark' ? '#49aa19' : '#52c41a'),
      colorWarning: pick('--sc-color-warning', mode === 'dark' ? '#d89614' : '#faad14'),
      colorError: pick('--sc-color-error', mode === 'dark' ? '#dc4446' : '#ff4d4f'),
      colorInfo: pick('--sc-color-info', mode === 'dark' ? '#1668dc' : '#1677ff'),
      colorBorder: pick('--sc-color-border', mode === 'dark' ? '#424242' : '#d9d9d9'),
      colorBorderSecondary: pick(
        '--sc-color-border-subtle',
        mode === 'dark' ? '#303030' : '#f0f0f0'
      ),
      // Density tier → AntD control sizing (theme-engine.md).
      controlHeight: pickPx('--sc-control-height', 32),
      fontSize: pickPx('--sc-font-size', 13),
      padding: pickPx('--sc-pad', 8),
      // One font for every surface (#225). AntD's own default is nearly this list, but it spells the
      // first entry `"system-ui"` QUOTED — a quoted name is a family name, not the CSS generic — so
      // AntD never resolved the platform UI font and fell through to `-apple-system`/`Segoe UI`. Feeding
      // it from the shared constant is also what makes the three surfaces agree EXACTLY rather than
      // approximately: the shell chrome inherits the same string from the document root and the grid
      // interpolates it. They resolve to the same face on macOS today and could diverge anywhere else.
      fontFamily: UI_FONT_FAMILY,
    },
  };
}
