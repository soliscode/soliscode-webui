/**
 * `@soliscode/settings/values`: the setting value rule alone, with no React or antd (#277). The package's
 * main entry also exports the settings UI, so importing it loads antd; the panel SDK's declaration
 * parser and the application-definition schema CLI need only this rule, and the CLI runs where no React
 * is installed.
 */
export { valueMatchesDeclaration } from './settings-service.js';
export type { Scope, SettingDeclaration, SettingType } from './types.js';
