import { Input, InputNumber, Select, Switch } from 'antd';
import type { ReactElement } from 'react';

import type { SettingDeclaration } from './types.js';

/**
 * Map a declaration + its current value to a controlled AntD control (settings-framework.md widgets).
 * The `commit` callback receives the new value (or `null`/`undefined` when a control is cleared — the
 * caller resets the scope override so the value falls back through the cascade). Shared by both settings
 * surfaces: {@code SettingsForm} (panel/dialog forms) and the global {@code SettingsDialog}. A later slice
 * turns this into a registry with a {@code registerSettingWidget} extension point + color/soundRef widgets.
 */
export function renderWidget(
  decl: SettingDeclaration,
  value: unknown,
  commit: (next: unknown) => void
): ReactElement {
  switch (decl.type) {
    case 'boolean':
      return (
        <Switch
          checked={value === true}
          onChange={(checked) => {
            commit(checked);
          }}
        />
      );
    case 'enum':
      return (
        <Select
          value={value as string | number | undefined}
          style={{ minWidth: 180 }}
          options={(decl.values ?? []).map((v) => ({
            value: v as string | number,
            label: String(v),
          }))}
          onChange={(next) => {
            commit(next);
          }}
        />
      );
    case 'integer':
    case 'number':
    case 'decimal':
    case 'duration':
      return (
        <InputNumber
          value={typeof value === 'number' ? value : undefined}
          min={decl.minimum}
          max={decl.maximum}
          onChange={(next) => {
            commit(next);
          }}
        />
      );
    default:
      return (
        <Input
          value={typeof value === 'string' ? value : ''}
          onChange={(e) => {
            commit(e.target.value);
          }}
        />
      );
  }
}
