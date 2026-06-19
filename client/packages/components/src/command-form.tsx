import type { CommandTracker, CommandState, CommandValue } from '@soliscode/connection';
import { Alert, Button, DatePicker, Form, Input, InputNumber, Select, Switch } from 'antd';
import { useMemo, useState } from 'react';

import { compileFields, type FieldContract, type ParamDeclaration } from './field-contract.js';

/** A command parameter plus its rendering hints (doc 07 §commands). */
export interface FieldDeclaration extends ParamDeclaration {
  title?: string;
  placeholder?: string;
  help?: string;
  default?: unknown;
  /** Masked input; excluded from audit params server-side (doc 09). */
  sensitive?: boolean;
}

/** A command the form renders + submits (the doc 07 commands[] entry, client view). */
export interface CommandDefinition {
  id: string;
  title?: string;
  params: FieldDeclaration[];
  timeoutMs: number;
  /** Shown on COMMAND_TIMEOUT (R12 — explicit, no auto-retry). */
  unknownOutcomeGuidance?: string;
}

export interface CommandFormProps {
  command: CommandDefinition;
  /** The one per-window tracker (forms-engine.md: one tracker serves all surfaces). */
  tracker: CommandTracker;
  initialValues?: Record<string, unknown>;
  /** What to do on a successful result (default: keep the form). */
  onSuccess?: 'reset' | 'close' | 'keep';
  onResult?: (payload: Record<string, CommandValue>) => void;
  onClose?: () => void;
}

/** Convert an AntD form value to the value the field contract validates/serializes. */
function toContractValue(type: ParamDeclaration['type'], value: unknown): unknown {
  if (type === 'timestamp' && value != null && typeof (value as { valueOf?: unknown }).valueOf === 'function') {
    return (value as { valueOf(): number }).valueOf(); // dayjs/Date → epoch millis
  }
  return value;
}

function control(declaration: FieldDeclaration, disabled: boolean): React.ReactNode {
  const common = { disabled, placeholder: declaration.placeholder };
  switch (declaration.type) {
    case 'enum':
      return (
        <Select
          {...common}
          options={(declaration.values ?? []).map((value) => ({ label: value, value }))}
        />
      );
    case 'int64':
      return <InputNumber {...common} stringMode precision={0} style={{ width: '100%' }} />;
    case 'float64':
      return <InputNumber {...common} style={{ width: '100%' }} />;
    case 'decimal':
      return <InputNumber {...common} stringMode style={{ width: '100%' }} />;
    case 'bool':
      return <Switch disabled={disabled} />;
    case 'timestamp':
      return <DatePicker {...common} showTime style={{ width: '100%' }} />;
    case 'string':
    default:
      return declaration.sensitive ? <Input.Password {...common} /> : <Input {...common} />;
  }
}

/**
 * Generates an AntD form from a command's parameter metadata, validates with the shared field contract
 * (so it can't drift from the server), submits through the {@link CommandTracker}, and renders the full
 * lifecycle inline (forms.md): sent (disabled + loading), acked (processing), result (success),
 * reject (field_errors mapped onto fields; unmatched + the top message in a form-level Alert), and
 * timeout (the metadata guidance, with explicit no-auto-retry wording).
 */
export function CommandForm(props: CommandFormProps): React.ReactElement {
  const { command, tracker, initialValues, onSuccess = 'keep', onResult, onClose } = props;
  const [form] = Form.useForm();
  const [state, setState] = useState<CommandState | undefined>(undefined);

  const fields = useMemo<Map<string, FieldContract>>(() => compileFields(command.params), [command.params]);

  const inFlight = state?.phase === 'sent' || state?.phase === 'acked';

  const rejectAlert =
    state?.phase === 'reject'
      ? alertFor('error', state.message, state.fieldErrors.filter((e) => !fields.has(e.field)))
      : undefined;
  const timeoutAlert =
    state?.phase === 'timeout'
      ? alertFor(
          'warning',
          `${command.unknownOutcomeGuidance ?? 'No response — the outcome is unknown.'} This command is not retried automatically.`,
          []
        )
      : undefined;

  const submit = (values: Record<string, unknown>): void => {
    const params: Record<string, CommandValue> = {};
    for (const declaration of command.params) {
      const contract = fields.get(declaration.id);
      if (!contract) {
        continue;
      }
      const wire = contract.toWire(toContractValue(declaration.type, values[declaration.id]));
      if (wire !== undefined) {
        params[declaration.id] = wire;
      }
    }
    const handle = tracker.submit(command.id, params, { timeoutMs: command.timeoutMs });
    handle.onChange((next) => {
      setState(next);
      if (next.phase === 'result') {
        onResult?.(next.payload);
        if (onSuccess === 'reset') {
          form.resetFields();
        } else if (onSuccess === 'close') {
          onClose?.();
        }
      } else if (next.phase === 'reject') {
        const matched = next.fieldErrors.filter((e) => fields.has(e.field));
        form.setFields(matched.map((e) => ({ name: e.field, errors: [e.message] })));
      }
    });
  };

  return (
    <Form
      form={form}
      layout="vertical"
      initialValues={initialValues}
      onFinish={submit}
      aria-label={command.title ?? command.id}
    >
      {command.params.map((declaration) => (
        <Form.Item
          key={declaration.id}
          name={declaration.id}
          label={declaration.title ?? declaration.id}
          tooltip={declaration.help}
          valuePropName={declaration.type === 'bool' ? 'checked' : 'value'}
          rules={[
            {
              validator: (_rule, value: unknown) => {
                const error = fields.get(declaration.id)?.validate(toContractValue(declaration.type, value));
                return error ? Promise.reject(new Error(error)) : Promise.resolve();
              },
            },
          ]}
        >
          {control(declaration, inFlight)}
        </Form.Item>
      ))}

      {state?.phase === 'acked' ? <Alert type="info" title="Accepted — processing…" showIcon /> : null}
      {rejectAlert}
      {timeoutAlert}
      {state?.phase === 'result' ? <Alert type="success" title="Done." showIcon /> : null}

      <Form.Item>
        <Button type="primary" htmlType="submit" loading={inFlight} disabled={inFlight}>
          {command.title ?? 'Submit'}
        </Button>
      </Form.Item>
    </Form>
  );
}

function alertFor(
  type: 'error' | 'warning',
  message: string,
  unmatched: { field: string; message: string }[]
): React.ReactElement {
  const description =
    unmatched.length > 0 ? unmatched.map((e) => `${e.field}: ${e.message}`).join('; ') : undefined;
  return <Alert type={type} title={message} description={description} showIcon />;
}
