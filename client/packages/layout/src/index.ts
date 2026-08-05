export { LayoutHost, type LayoutHostProps } from './layout-host.js';
export {
  type LayoutController,
  type OpenPanelSpec,
  type WorkspaceLayout,
  type MountForContent,
} from './layout-controller.js';
export {
  createPanelVisibility,
  type PanelMount,
  type PanelVisibility,
  type VisibilitySource,
} from './mounted-panel.js';
export { PanelRegistry, type PanelSpec } from './panel-registry.js';
export {
  CHANNEL_NONE,
  DEFAULT_CHANNELS,
  type ChannelOption,
  type LinkMembership,
  type MoveTargets,
} from './panel-tab.js';
