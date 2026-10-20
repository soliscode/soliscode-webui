import { defineConfig } from 'vite';
// The version HELLO carries (#251). The root `build` sets SC_CLIENT_VERSION through
// tools/client-version (stamped release, else the single release tag on HEAD, else the dev value);
// a filtered package build leaves it unset, which is the dev value. A SET value that is not a
// version fails the build here rather than shipping `ver: ''`.
import { DEV_VERSION, assertClientVersion } from '../../../tools/client-version/client-version.mjs';

const fromEnv = process.env.SC_CLIENT_VERSION;
const clientVersion = fromEnv === undefined ? DEV_VERSION : assertClientVersion(fromEnv);

// Lib mode (doc 12); two entries — the window client (index) and the worker core.
export default defineConfig({
  define: { __SC_CLIENT_VERSION__: JSON.stringify(clientVersion) },
  build: {
    lib: {
      entry: { index: 'src/index.ts', 'worker-core': 'src/worker-core.ts' },
      formats: ['es'],
    },
    sourcemap: true,
    rolldownOptions: {
      external: ['@soliscode/protocol', '@bufbuild/protobuf'],
    },
  },
});
