import { defineConfig } from 'vitest/config';

// The registry + cascade + accessor are pure; the useSetting hook + the settings form (React/AntD)
// run under jsdom. Coverage reported, not gated.
export default defineConfig({
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/vitest.setup.ts'],
    // Like app-shell/components/layout (issue #59): the antd React surfaces here (SettingsForm,
    // ThemeEditor) are a heavy jsdom import/environment, and the FIRST test in a file absorbs that
    // lazy-import cost. Under the full parallel coverage run that tail latency exceeds the 5s default
    // — a scheduling artefact, not a hang (the same test passes in ~10ms when the file runs alone).
    testTimeout: 20_000,
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/vitest.setup.ts'],
    },
  },
});
