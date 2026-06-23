import { theme as antdTheme } from 'antd';
import { describe, expect, it } from 'vitest';

import { deriveAntdTheme } from './antd-theme.js';

describe('deriveAntdTheme', () => {
  it('maps the semantic anchors + the light mode (default algorithm)', () => {
    const cfg = deriveAntdTheme(
      {
        '--sc-color-bg-base': '#f5f5f5',
        '--sc-color-bg-surface': '#ffffff',
        '--sc-color-text': 'rgba(0, 0, 0, 0.88)',
        '--sc-color-primary': '#1677ff',
      },
      'light'
    );
    expect(cfg.algorithm).toBe(antdTheme.defaultAlgorithm);
    expect(cfg.token?.colorBgBase).toBe('#f5f5f5');
    expect(cfg.token?.colorBgContainer).toBe('#ffffff');
    expect(cfg.token?.colorText).toBe('rgba(0, 0, 0, 0.88)'); // map token, not colorTextBase seed
    expect(cfg.token?.colorPrimary).toBe('#1677ff');
  });

  it('uses the dark algorithm and safe fallbacks for an empty token map', () => {
    const cfg = deriveAntdTheme({}, 'dark');
    expect(cfg.algorithm).toBe(antdTheme.darkAlgorithm);
    expect(cfg.token?.colorBgBase).toBe('#141414'); // dark fallback
    expect(cfg.token?.colorText).toBe('rgba(255, 255, 255, 0.85)'); // dark text map token fallback
  });

  it('maps the density tier to AntD control sizing (px → number)', () => {
    const cfg = deriveAntdTheme(
      { '--sc-control-height': '24px', '--sc-font-size': '12px', '--sc-pad': '4px' },
      'light'
    );
    expect(cfg.token?.controlHeight).toBe(24);
    expect(cfg.token?.fontSize).toBe(12);
    expect(cfg.token?.padding).toBe(4);
  });
});
