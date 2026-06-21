import { theme as antdTheme } from 'antd';
import { describe, expect, it } from 'vitest';

import { deriveAntdTheme } from './antd-theme.js';

describe('deriveAntdTheme', () => {
  it('maps resolved tokens + the light mode (default algorithm)', () => {
    const cfg = deriveAntdTheme(
      { '--sc-color-bg': '#f7f9fb', '--sc-color-text': '#171b21', '--sc-color-primary': '#2563eb' },
      'light'
    );
    expect(cfg.algorithm).toBe(antdTheme.defaultAlgorithm);
    expect(cfg.token?.colorBgBase).toBe('#f7f9fb');
    expect(cfg.token?.colorTextBase).toBe('#171b21');
    expect(cfg.token?.colorPrimary).toBe('#2563eb');
  });

  it('uses the dark algorithm and safe fallbacks for an empty token map', () => {
    const cfg = deriveAntdTheme({}, 'dark');
    expect(cfg.algorithm).toBe(antdTheme.darkAlgorithm);
    expect(cfg.token?.colorBgBase).toBe('#0f1318'); // dark fallback
    expect(cfg.token?.colorTextBase).toBe('#f7f9fb');
  });
});
