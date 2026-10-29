/**
 * `@soliscode/panel-sdk/testing`: the panel pack kit (ADR-0045 D11, §S6; #276). Test-only: it is not a
 * shared module, so the build preset refuses it in a pack bundle, and the shell never imports it.
 */
export { assertPack, checkPack, type PackReport } from './check-pack.js';
export {
  fakePanel,
  viewTypeOf,
  type FakePanel,
  type FakePanelOptions,
  type SentCommand,
} from './fake-panel.js';
