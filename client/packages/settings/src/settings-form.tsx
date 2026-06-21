import { Form, Input, InputNumber, Select, Switch } from 'antd';
import type { ReactElement } from 'react';

import type { Scope, SettingDeclaration, SettingsAccessor } from './types.js';
import { useSetting } from './use-setting.js';

export interface SettingsFormProps {
  accessor: SettingsAccessor;
  /** Declarations to render (e.g. `service.declarations('global')`). */
  declarations: SettingDeclaration[];
  /** The scope a change writes to. */
  scope: Scope;
}

/** Map a declaration + current value to a controlled AntD control (settings-framework.md widgets). */
function control(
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

/** One declaration as a labeled control bound to the accessor (commits at `scope` on change). */
function Field({
  accessor,
  decl,
  scope,
}: {
  accessor: SettingsAccessor;
  decl: SettingDeclaration;
  scope: Scope;
}): ReactElement {
  const value = useSetting<unknown>(accessor, decl.id);
  const commit = (next: unknown): void => {
    // A cleared control (e.g. InputNumber → null) resets the scope override so the value falls back
    // through the cascade to its inherited/default, rather than stranding at null.
    if (next === null || next === undefined) {
      void accessor.reset(decl.id, scope);
    } else {
      void accessor.set(decl.id, next, scope);
    }
  };
  return (
    <Form.Item label={decl.title} help={decl.ui?.help} data-setting={decl.id}>
      {control(decl, value, commit)}
    </Form.Item>
  );
}

/**
 * A schema-driven settings form: each declaration rendered as a labeled control bound to the
 * accessor, committing to `scope` on change (live, optimistic). The general settings dialog wraps
 * this per scope tab; a panel header menu wraps the `panel`/`view`-scoped subset.
 */
export function SettingsForm({ accessor, declarations, scope }: SettingsFormProps): ReactElement {
  return (
    <Form layout="vertical">
      {declarations.map((decl) => (
        <Field key={decl.id} accessor={accessor} decl={decl} scope={scope} />
      ))}
    </Form>
  );
}
