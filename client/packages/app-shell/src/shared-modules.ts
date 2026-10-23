/**
 * The shared modules an operator panel pack uses instead of its own copies (ADR-0045 D4/D10, #275).
 *
 * The shared set is part of contract 1: React, react-dom, antd, ECharts and the panel SDK. A pack built
 * with `@soliscode/panel-sdk/vite` imports each of them through a shim that reads this registry, so the
 * pack's React UI runs on the shell's React and reads the shell's antd context (its theme, density and
 * font), and its charts use the shell's ECharts.
 *
 * This module is LAZY: the registry pins the full antd and ECharts namespaces (a pack may use any
 * export), which costs ~340 KB gzipped. Imported only when an operator pack's panel first mounts, a
 * deployment without operator packs never downloads it (measured in ADR-0045 §S5). Within one build each
 * module has ONE instance, so the namespaces here are the very ones the shell already runs.
 *
 * `react-dom/client` is deliberately not shared: a pack must never `createRoot` (D4).
 */
import * as antd from 'antd';
import * as echartsCharts from 'echarts/charts';
import * as echartsComponents from 'echarts/components';
import * as echartsCore from 'echarts/core';
import * as echartsRenderers from 'echarts/renderers';
import * as react from 'react';
import * as reactDom from 'react-dom';
import * as jsxRuntime from 'react/jsx-runtime';
import * as sdk from '@soliscode/panel-sdk';

/** The global the preset's shims read. Also exported by the SDK's preset as the same literal. */
export const SHARED_MODULES_GLOBAL = '__SC_SHARED_MODULES__';

/** Install the registry, once. Idempotent: every window installs its own (each is its own realm). */
export function installSharedModules(): void {
  const g = globalThis as Record<string, unknown>;
  if (g[SHARED_MODULES_GLOBAL] !== undefined) {
    return;
  }
  g[SHARED_MODULES_GLOBAL] = Object.freeze({
    react,
    'react/jsx-runtime': jsxRuntime,
    'react-dom': reactDom,
    antd,
    'echarts/core': echartsCore,
    'echarts/charts': echartsCharts,
    'echarts/components': echartsComponents,
    'echarts/renderers': echartsRenderers,
    '@soliscode/panel-sdk': sdk,
  });
}
