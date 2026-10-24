import { panelPack } from '@soliscode/panel-sdk/vite';

// Built exactly as a third party's pack is (ADR-0046 D2): the SDK's preset, nothing else. `dist/` is the
// install directory (pack.json, pack-index.json, the hashed bundle and its map), and the preset fails
// the build on any import outside the contract-1 shared set, transitive ones included.
export default panelPack({ root: import.meta.dirname });
