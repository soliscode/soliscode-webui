import { render } from '@testing-library/react';
import { ThemeEngine } from '@soliscode/theme';
import { Button, ConfigProvider } from 'antd';
import { afterEach, describe, expect, it } from 'vitest';

import { deriveAntdTheme } from './antd-theme.js';
import { parseAppModel } from './interpreter.js';

// #310, the measured sink: before the token rule, this app-theme value reached AntD's generated <style>
// text as `--ant-color-bg-container:red;}body{display:none}.x{…`, a rule hiding the whole page.
const HOSTILE = 'red;}body{display:none}.x{color:red';

afterEach(() => {
  document.head.querySelectorAll('style').forEach((s) => {
    s.remove();
  });
});

describe('an app theme cannot inject CSS through AntD (#310)', () => {
  it('the hostile theme is skipped, and the AntD styles carry none of it', () => {
    const model = parseAppModel(
      JSON.stringify({
        metadataVersion: '1.0',
        app: { id: 'a', version: '1' },
        themes: [
          {
            id: 'theme.evil',
            kind: 'color',
            mode: 'light',
            tokens: { semantic: { '--sc-color-bg-surface': HOSTILE, '--sc-color-text': HOSTILE } },
          },
        ],
      })
    );
    const engine = new ThemeEngine();
    expect(engine.registerThemes(model.themes).map((s) => s.id)).toEqual(['theme.evil']);
    engine.setColorTheme('theme.evil'); // not registered: falls back
    render(
      <ConfigProvider theme={deriveAntdTheme(engine.tokens(), engine.mode())}>
        <Button type="primary">x</Button>
      </ConfigProvider>
    );
    const css = [...document.querySelectorAll('style')].map((s) => s.textContent).join('\n');
    expect(css.length).toBeGreaterThan(0);
    expect(css).not.toContain('display:none');
    expect(css).not.toContain('red;}');
  });
});
