// Built exactly as a third party's pack would be: the SDK's preset, nothing else (ADR-0045 D10).
import { panelPack } from '@soliscode/panel-sdk/vite';

export default panelPack({ root: import.meta.dirname, entry: 'src/index.tsx' });
