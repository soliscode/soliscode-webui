import type { TokenMap } from '@soliscode/theme';
import { theme as antdTheme, type ThemeConfig } from 'antd';

/**
 * Bridge the resolved `--sc-*` semantic tokens + the active mode into an AntD `ConfigProvider` theme
 * (theme-engine.md §AntD bridge). Lives in the app shell (where antd is available) so `@soliscode/
 * theme` stays dependency-free. Maps at the semantic tier so it's stable across seed restyles; the
 * dark algorithm handles AntD's own derived tokens.
 */
export function deriveAntdTheme(tokens: Readonly<TokenMap>, mode: 'light' | 'dark'): ThemeConfig {
  const pick = (name: `--sc-${string}`, fallback: string): string => {
    const value = tokens[name];
    return value !== undefined && value !== '' ? value : fallback;
  };
  return {
    algorithm: mode === 'dark' ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm,
    token: {
      colorBgBase: pick('--sc-color-bg', mode === 'dark' ? '#0f1318' : '#f7f9fb'),
      colorTextBase: pick('--sc-color-text', mode === 'dark' ? '#f7f9fb' : '#171b21'),
      colorPrimary: pick('--sc-color-primary', '#2563eb'),
      colorError: pick('--sc-color-negative', '#dc2626'),
      colorSuccess: pick('--sc-color-positive', '#1ea672'),
      colorBorder: pick('--sc-color-border', mode === 'dark' ? '#272d35' : '#dde3ea'),
    },
  };
}
