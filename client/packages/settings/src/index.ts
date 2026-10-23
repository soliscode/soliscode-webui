export {
  SettingsService,
  type SettingsServiceOptions,
  valueMatchesDeclaration,
} from './settings-service.js';
export { useSetting } from './use-setting.js';
export { SettingsForm, type SettingsFormProps } from './settings-form.js';
export { SettingsDialog, type SettingsDialogProps } from './settings-dialog.js';
export {
  SOUND_DEFAULT_SENTINEL,
  SOUND_OVERRIDE_WIDGET,
  registerSettingWidget,
  renderWidget,
  type SettingWidget,
  type SettingWidgetDescriptor,
  type SettingWidgetProps,
  widgetSupportsCompact,
} from './widgets.js';
export { createConnectionThemeStore } from './theme-store.js';
export {
  createConnectionSettingsStore,
  type ConnectionSettingsStoreOptions,
  type SettingsStoreTimer,
} from './connection-settings-store.js';
export { ThemeEditor } from './theme-editor.js';
export type {
  Scope,
  SettingType,
  SettingDeclaration,
  SettingsContext,
  SettingsAccessor,
  ScopedValue,
  SettingsStore,
  Unsubscribe,
} from './types.js';
export { PanelSettings, type PanelSettingsProps, visiblePanelSettings } from './panel-settings.js';
