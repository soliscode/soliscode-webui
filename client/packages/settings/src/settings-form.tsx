import { Form } from 'antd';
import type { ReactElement } from 'react';

import type { Scope, SettingDeclaration, SettingsAccessor } from './types.js';
import { useSetting } from './use-setting.js';
import { renderWidget } from './widgets.js';

export interface SettingsFormProps {
  accessor: SettingsAccessor;
  /** Declarations to render (e.g. `service.declarations('global')`). */
  declarations: SettingDeclaration[];
  /** The scope a change writes to. */
  scope: Scope;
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
      {renderWidget(decl, value, commit, 'row', (next) => accessor.validates(decl.id, next))}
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
