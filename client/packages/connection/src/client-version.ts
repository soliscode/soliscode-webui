// The client build version HELLO carries as `client.ver` (#251; session.proto `ClientInfo.ver`).
// Defined at build time by this package's vite.config.ts from tools/client-version. Guarded because
// anything compiling the source without that config (a test runner, a consumer's bundler) must still
// get a value, and the dev value is the honest one there.
declare const __SC_CLIENT_VERSION__: string | undefined;

export const CLIENT_VERSION: string =
  typeof __SC_CLIENT_VERSION__ === 'string' ? __SC_CLIENT_VERSION__ : '0.1.0-SNAPSHOT';
