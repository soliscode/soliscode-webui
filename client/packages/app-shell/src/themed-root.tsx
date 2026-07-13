/**
 * Wraps a separately-mounted panel React root (the form + notification panels own their own `createRoot`,
 * outside the shell's top-level `ConfigProvider`) in the app's live AntD theme. Without it, AntD components
 * in those roots fall back to AntD's DEFAULT (light) theme — a dark-mode "light island" (issue #64). It
 * re-derives on a theme switch via the engine's `onChange`, exactly like the main shell tree.
 */
import type { ThemeEngine } from '@soliscode/theme';
import { ConfigProvider } from 'antd';
import { useEffect, useState, type ReactElement, type ReactNode } from 'react';

import { deriveAntdTheme } from './antd-theme.js';

export function ThemedAntdRoot({
  engine,
  children,
}: {
  engine: ThemeEngine;
  children: ReactNode;
}): ReactElement {
  const [, retheme] = useState(0);
  useEffect(
    () =>
      engine.onChange(() => {
        retheme((n) => n + 1);
      }),
    [engine]
  );
  return (
    <ConfigProvider theme={deriveAntdTheme(engine.tokens(), engine.mode())}>
      {children}
    </ConfigProvider>
  );
}
