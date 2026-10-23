// The build: ONE ES module beside pack.json and pack-index.json in dist/, running on the shell's React,
// antd and ECharts (never a copy of its own). Install dist/ as <webui.packs.dir>/example/.
import { panelPack } from '@soliscode/panel-sdk/vite';

export default panelPack({ root: import.meta.dirname });
