import type { CommandValue } from '@soliscode/connection';
import type { CommandState, CommandTracker } from '@soliscode/data';
import { Alert, Button, DatePicker, Form, Input, InputNumber, Select, Switch } from 'antd';
import { useEffect, useMemo, useRef, useState } from 'react';

import {
  compileField,
  compileFields,
  type FieldContract,
  type ParamDeclaration,
} from './field-contract.js';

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
  /**
   * This command's parameter form asks the SERVER what its parameters should default to, when the
   * form OPENS (ADR-0029 §7/§9, SWP 1.16). Declared on the COMMAND, not the action: the servicer is
   * routed by the target command, so two actions aiming at one command cannot disagree about whether
   * server defaults are part of correctness.
   *
   * The form itself never performs the round trip — its host resolves the defaults BEFORE opening and
   * passes them in `initialValues`, because §7 is fail-closed: a form that opened and then changed
   * its own values underneath the user is worse than one that did not open.
   */
  defaultsFromServer?: boolean;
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

/** Convert an AntD form value to the value the field contract validates/serializes. A `list` recurses per
 *  element through its `items` type (#67); a `timestamp` (dayjs/Date) → epoch millis. */
function toContractValue(declaration: ParamDeclaration, value: unknown): unknown {
  if (declaration.type === 'list') {
    if (!Array.isArray(value) || declaration.items === undefined) {
      return value;
    }
    const itemDeclaration: ParamDeclaration = { ...declaration, type: declaration.items };
    return value.map((element) => toContractValue(itemDeclaration, element));
  }
  if (
    declaration.type === 'timestamp' &&
    value != null &&
    typeof (value as { valueOf?: unknown }).valueOf === 'function'
  ) {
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
 * The repeatable control for a `list` param (#67): an AntD `Form.List` of the element (`items`-typed)
 * control with add/remove, so a user can author a homogeneous scalar list. Each element validates through
 * the item contract (present + its scalar rules); the whole list submits via the list field contract's
 * `toWire` (a `ListValue`). `bulk:"array"` (slice 3) is the other producer — it binds a selection headlessly.
 */
function ListField({
  declaration,
  disabled,
}: {
  declaration: FieldDeclaration;
  disabled: boolean;
}): React.ReactElement {
  const itemDeclaration: FieldDeclaration = {
    ...declaration,
    type: declaration.items ?? 'string',
    items: undefined,
    // Every element must be PRESENT (a list has no holes) — the list itself carries `required`. This
    // mirrors the shared field contract (compileField retypes list elements to required), so AntD's
    // per-element rule rejects an empty element rather than letting `toWire` silently drop it.
    required: true,
  };
  const itemContract = compileField(itemDeclaration); // cheap; ListField renders only for a list param
  return (
    <Form.Item
      label={declaration.title ?? declaration.id}
      tooltip={declaration.help}
      required={declaration.required}
    >
      <Form.List name={declaration.id}>
        {(entries, { add, remove }) => (
          <div
            data-command-list={declaration.id}
            style={{ display: 'flex', flexDirection: 'column', gap: '4px' }}
          >
            {entries.map((entry) => (
              <div key={entry.key} style={{ display: 'flex', gap: '8px', alignItems: 'baseline' }}>
                <Form.Item
                  name={entry.name}
                  noStyle
                  valuePropName={itemDeclaration.type === 'bool' ? 'checked' : 'value'}
                  rules={[
                    {
                      validator: (_rule, value: unknown) => {
                        const error = itemContract.validate(
                          toContractValue(itemDeclaration, value)
                        );
                        return error ? Promise.reject(new Error(error)) : Promise.resolve();
                      },
                    },
                  ]}
                >
                  {control(itemDeclaration, disabled)}
                </Form.Item>
                <Button
                  size="small"
                  disabled={disabled}
                  onClick={() => {
                    remove(entry.name);
                  }}
                >
                  Remove
                </Button>
              </div>
            ))}
            <Button
              size="small"
              disabled={disabled}
              data-command-list-add={declaration.id}
              onClick={() => {
                add();
              }}
            >
              Add
            </Button>
          </div>
        )}
      </Form.List>
    </Form.Item>
  );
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

  const fields = useMemo<Map<string, FieldContract>>(
    () => compileFields(command.params),
    [command.params]
  );

  // The current command's onChange disposer + a synchronous guard against a double-submit before state
  // updates. The disposer is cleared on unmount and replaced on each submit (no stale setState / leak).
  const unsubscribe = useRef<(() => void) | null>(null);
  const submitting = useRef(false);
  useEffect(() => () => unsubscribe.current?.(), []);

  // Declaration defaults seed the form (caller initialValues win); a Switch defaults to false so a
  // required boolean shows + stores a concrete value rather than an "absent" undefined.
  const mergedInitialValues = useMemo<Record<string, unknown>>(() => {
    const seed: Record<string, unknown> = {};
    for (const declaration of command.params) {
      if (declaration.default !== undefined) {
        seed[declaration.id] = declaration.default;
      } else if (declaration.type === 'bool') {
        seed[declaration.id] = false;
      }
    }
    return { ...seed, ...initialValues };
  }, [command.params, initialValues]);

  const inFlight = state?.phase === 'sent' || state?.phase === 'acked';

  const rejectAlert =
    state?.phase === 'reject'
      ? alertFor(
          'error',
          state.message,
          state.fieldErrors.filter((e) => !fields.has(e.field))
        )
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
    if (submitting.current) {
      return; // synchronous guard: ignore a second submit before the 'sent' state lands
    }
    submitting.current = true;
    const params: Record<string, CommandValue> = {};
    for (const declaration of command.params) {
      const contract = fields.get(declaration.id);
      if (!contract) {
        continue;
      }
      const wire = contract.toWire(toContractValue(declaration, values[declaration.id]));
      if (wire !== undefined) {
        params[declaration.id] = wire;
      }
    }
    unsubscribe.current?.(); // drop any prior command's subscription before tracking this one
    const handle = tracker.submit(command.id, params, { timeoutMs: command.timeoutMs });
    unsubscribe.current = handle.onChange((next) => {
      setState(next);
      const terminal =
        next.phase === 'result' || next.phase === 'reject' || next.phase === 'timeout';
      if (terminal) {
        submitting.current = false; // re-armed for a deliberate resubmit
      }
      if (next.phase === 'result') {
        onResult?.(next.payload);
        if (onSuccess === 'reset') {
          form.resetFields();
          setState(undefined);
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
      initialValues={mergedInitialValues}
      onFinish={submit}
      aria-label={command.title ?? command.id}
    >
      {command.params.map((declaration) =>
        declaration.type === 'list' ? (
          <ListField key={declaration.id} declaration={declaration} disabled={inFlight} />
        ) : (
          <Form.Item
            key={declaration.id}
            name={declaration.id}
            label={declaration.title ?? declaration.id}
            tooltip={declaration.help}
            valuePropName={declaration.type === 'bool' ? 'checked' : 'value'}
            rules={[
              {
                validator: (_rule, value: unknown) => {
                  const error = fields
                    .get(declaration.id)
                    ?.validate(toContractValue(declaration, value));
                  return error ? Promise.reject(new Error(error)) : Promise.resolve();
                },
              },
            ]}
          >
            {control(declaration, inFlight)}
          </Form.Item>
        )
      )}

      {state?.phase === 'acked' ? (
        <Alert type="info" title="Accepted — processing…" showIcon />
      ) : null}
      {rejectAlert}
      {timeoutAlert}
      {state?.phase === 'result' ? <Alert type="success" title="Done." showIcon /> : null}

      <Form.Item shouldUpdate>
        {() => {
          // Disabled while any field fails the same contract that validates it (forms.md T4).
          const current = form.getFieldsValue() as Record<string, unknown>;
          const invalid = command.params.some(
            (declaration) =>
              fields
                .get(declaration.id)
                ?.validate(toContractValue(declaration, current[declaration.id])) !== undefined
          );
          return (
            <Button
              type="primary"
              htmlType="submit"
              loading={inFlight}
              disabled={inFlight || invalid}
            >
              {command.title ?? 'Submit'}
            </Button>
          );
        }}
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
