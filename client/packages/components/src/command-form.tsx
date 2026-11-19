import type { CommandValue } from '@soliscode/connection';
import type { CommandHandle, CommandState, CommandTracker } from '@soliscode/data';
import {
  Alert,
  Button,
  Col,
  DatePicker,
  Form,
  Input,
  InputNumber,
  Row,
  Select,
  Switch,
} from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useEffect, useMemo, useRef, useState } from 'react';

import {
  compileField,
  fromCommandValue,
  type FieldContract,
  type ParamDeclaration,
} from './field-contract.js';
import { compileRules, type RuleOutcome } from './param-rules.js';

/** A command parameter plus its rendering hints (doc 07 §commands). */
export interface FieldDeclaration extends ParamDeclaration {
  title?: string;
  placeholder?: string;
  help?: string;
  default?: unknown;
  /** Masked input; excluded from audit params server-side (doc 09). */
  sensitive?: boolean;
  /** 1.34 (ADR-0055 D1): hidden while false; a hidden field is not shown, validated, sent or required. */
  visibleWhen?: string;
  /** 1.34: required while true (the server enforces it too). */
  requiredWhen?: string;
  /** 1.34: read-only while false; still validated and sent. */
  enabledWhen?: string;
}

/** A form's sections and columns (1.34, ADR-0055 D5). */
export interface FormLayout {
  readonly sections: readonly {
    readonly title?: string;
    /** 1..4; default 1. */
    readonly columns?: number;
    readonly fields: readonly string[];
  }[];
}

/** A reject or a timeout, raised to the notification panel as well as shown inline (T9, T10; ADR-0055 D8). */
export interface FormNotice {
  readonly severity: 'error' | 'warning';
  readonly title: string;
  readonly body: string;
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
  /** Sections and columns; absent: one column in declaration order. */
  layout?: FormLayout;
  /**
   * Where a reject or timeout is raised besides inline, and where the outcome of a command still in flight
   * when the form unmounts is reported (ADR-0055 D8). Absent: inline only.
   */
  notify?: (notice: FormNotice) => void;
  /**
   * Values loaded from a row (ADR-0055 D7): until the user edits a field, the form sends, validates and
   * evaluates rules over exactly this wire value, so a timestamp's sub-millisecond digits survive.
   */
  held?: Readonly<Record<string, CommandValue>>;
  /** Fields the user may not change (a row's identity, ADR-0055 D7). */
  readOnly?: ReadonlySet<string>;
  /** When set, submit is disabled and this is shown (a deleted row, a stale binding). */
  blocked?: string;
  /** Shown above the submit button (a row-edit form's notices). */
  banner?: React.ReactNode;
  /** Every change of the values the form would send, and which fields the user has edited. */
  onWire?: (
    wire: Record<string, CommandValue>,
    edited: ReadonlySet<string>,
    /** The controls' own values (the whole store), which a host can carry across a remount as drafts. */
    values: Readonly<Record<string, unknown>>
  ) => void;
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

/**
 * What a timestamp control is handed: a prefilled or loaded value arrives in epoch MILLIS (a number, or a digit
 * string past 2^53 from {@link fromCommandValue}), and the picker takes only a dayjs.
 */
function pickerValue(value: unknown): { value: Dayjs | undefined } {
  if (typeof value === 'number' || (typeof value === 'string' && /^-?\d+$/.test(value))) {
    return { value: dayjs(Number(value)) };
  }
  return { value: dayjs.isDayjs(value) ? value : undefined };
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
  required,
  error,
}: {
  declaration: FieldDeclaration;
  disabled: boolean;
  /** The effective requiredness (a `requiredWhen` included, ADR-0055 D1). */
  required: boolean;
  /** An exhausted rule budget, or a locked list's own error (ADR-0055 D1/D3), shown on the field. */
  error?: string;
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
      required={required}
      {...(error === undefined ? {} : { validateStatus: 'error' as const, help: error })}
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
                  {...(itemDeclaration.type === 'timestamp' ? { getValueProps: pickerValue } : {})}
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

/** Every param visible and enabled, nothing required by a rule: the outcome of a command with no rules. */
function allVisible(params: readonly FieldDeclaration[]): RuleOutcome {
  const ids = new Set(params.map((p) => p.id));
  return { visible: ids, required: new Set(), enabled: ids, errors: new Map() };
}

function isTerminal(state: CommandState): boolean {
  return state.phase === 'result' || state.phase === 'reject' || state.phase === 'timeout';
}

/** The notice a terminal reject or timeout raises (T9/T10); none for any other state. */
function noticeFor(command: CommandDefinition, state: CommandState): FormNotice | undefined {
  if (state.phase === 'reject') {
    const fields = state.fieldErrors.map((e) => `${e.field}: ${e.message}`).join('; ');
    return {
      severity: 'error',
      title: `${command.title ?? command.id} rejected`,
      body: fields === '' ? state.message : `${state.message} (${fields})`,
    };
  }
  if (state.phase === 'timeout') {
    return {
      severity: 'warning',
      title: `${command.title ?? command.id}: no response`,
      body: `${command.unknownOutcomeGuidance ?? 'The outcome is unknown.'} This command is not retried automatically.`,
    };
  }
  return undefined;
}

/**
 * The sections a form renders: the declared layout's, then any param it leaves out in an untitled trailing
 * section, so nothing is unreachable (ADR-0055 D10); without a layout, one section of every param.
 */
function sectionsOf(
  params: readonly FieldDeclaration[],
  layout: FormLayout | undefined
): { title?: string; columns: number; fields: FieldDeclaration[] }[] {
  const byId = new Map(params.map((p) => [p.id, p]));
  if (layout === undefined) {
    return [{ columns: 1, fields: [...params] }];
  }
  const placed = new Set<string>();
  const out = layout.sections.map((section) => ({
    title: section.title,
    columns: section.columns ?? 1,
    fields: section.fields.flatMap((id) => {
      const p = byId.get(id);
      if (p === undefined || placed.has(id)) {
        return [];
      }
      placed.add(id);
      return [p];
    }),
  }));
  const rest = params.filter((p) => !placed.has(p.id));
  return rest.length > 0 ? [...out, { columns: 1, fields: rest }] : out;
}

/**
 * Generates an AntD form from a command's parameter metadata, validates with the shared field contract
 * (so it can't drift from the server), submits through the {@link CommandTracker}, and renders the full
 * lifecycle inline (forms.md): sent (disabled + loading), acked (processing), result (success),
 * reject (field_errors mapped onto fields; unmatched + the top message in a form-level Alert), and
 * timeout (the metadata guidance, with explicit no-auto-retry wording).
 *
 * From 1.34 (ADR-0055) a param's rules decide, on every change, which fields are shown, required and
 * editable; the form sends only what is visible. A reject or timeout is also raised through `notify`,
 * and a command still in flight when the form unmounts is handed to it rather than dropped.
 */
export function CommandForm(props: CommandFormProps): React.ReactElement {
  const {
    command,
    tracker,
    initialValues,
    onSuccess = 'keep',
    onResult,
    onClose,
    layout,
    notify,
    held,
    readOnly,
    blocked,
    banner,
    onWire,
  } = props;
  const [form] = Form.useForm();
  const [state, setState] = useState<CommandState | undefined>(undefined);

  // The contract each field validates its value with when absent counts as fine: what "would send" reads
  // (an invalid value is absent, ADR-0055 D2). Requiredness is the rules' to decide, per change.
  const lenient = useMemo<Map<string, FieldContract>>(
    () => new Map(command.params.map((p) => [p.id, compileField({ ...p, required: false })])),
    [command.params]
  );
  const rules = useMemo(() => compileRules(command.params), [command.params]);

  // The current command's onChange disposer + a synchronous guard against a double-submit before state
  // updates. On unmount a command still in flight is handed to `notify` (D8) instead of being dropped.
  const unsubscribe = useRef<(() => void) | null>(null);
  const handleRef = useRef<CommandHandle | null>(null);
  const submitting = useRef(false);
  const notifyRef = useRef(notify);
  const commandRef = useRef(command);
  useEffect(() => {
    notifyRef.current = notify;
    commandRef.current = command;
  });
  useEffect(
    () => () => {
      unsubscribe.current?.();
      const handle = handleRef.current;
      const raise = notifyRef.current;
      if (submitting.current && handle !== null && raise !== undefined) {
        const cmd = commandRef.current;
        // onChange fires at once with the current state, so the disposer may be needed before it is returned.
        const sub: { off?: () => void; done: boolean } = { done: false };
        sub.off = handle.onChange((next) => {
          if (!isTerminal(next) || sub.done) {
            return;
          }
          sub.done = true;
          const notice = noticeFor(cmd, next);
          if (notice !== undefined) {
            raise(notice);
          }
          sub.off?.();
        });
        if (sub.done) {
          sub.off();
        }
      }
    },
    []
  );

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

  // The fields the user has edited: until then a held (loaded) value is the field's value (ADR-0055 D7).
  const [edited, setEdited] = useState<ReadonlySet<string>>(() => new Set());

  const wireOf = (
    values: Record<string, unknown>,
    editedNow: ReadonlySet<string>
  ): Record<string, CommandValue> => {
    const wire: Record<string, CommandValue> = {};
    for (const declaration of command.params) {
      const kept = held?.[declaration.id];
      if (kept !== undefined && !editedNow.has(declaration.id)) {
        wire[declaration.id] = kept;
        continue;
      }
      const contract = lenient.get(declaration.id);
      const value = toContractValue(declaration, values[declaration.id]);
      if (contract !== undefined && contract.validate(value) === undefined) {
        const out = contract.toWire(value);
        if (out !== undefined) {
          wire[declaration.id] = out;
        }
      }
    }
    return wire;
  };

  const evaluate = (wire: Record<string, CommandValue>): RuleOutcome =>
    rules.any ? rules.evaluate(wire) : allVisible(command.params);

  // The values the form would send and what the rules decide over them, re-decided on every change.
  const [decided, setDecided] = useState(() => {
    const wire = wireOf(mergedInitialValues, edited);
    return { wire, outcome: evaluate(wire), rules, held };
  });
  // A metadata update (O8 readoption) or a reload can change the rules or the held values under a mounted
  // form: re-decide during render, the derived-state pattern, rather than one render late from an effect.
  if (decided.rules !== rules || decided.held !== held) {
    const wire = wireOf(
      { ...mergedInitialValues, ...(form.getFieldsValue(true) as Record<string, unknown>) },
      edited
    );
    setDecided({ wire, outcome: evaluate(wire), rules, held });
  }
  const outcome = decided.outcome;
  // A live update that adds a param with a default (O8) re-decides from the initial values above, but the
  // mounted form's store has never seen the new field: seed it, so the control, the rules and the submit read
  // the same value. Form API only, never React state, so it causes no extra render loop.
  useEffect(() => {
    const store = form.getFieldsValue(true) as Record<string, unknown>;
    const missing = Object.fromEntries(
      Object.entries(mergedInitialValues).filter(
        ([id, value]) => value !== undefined && !Object.hasOwn(store, id)
      )
    );
    if (Object.keys(missing).length > 0) {
      form.setFieldsValue(missing);
    }
  }, [form, mergedInitialValues]);
  const onWireRef = useRef(onWire);
  useEffect(() => {
    onWireRef.current = onWire;
  });
  useEffect(() => {
    onWireRef.current?.(decided.wire, edited, form.getFieldsValue(true) as Record<string, unknown>);
  }, [decided, edited, form]);

  // Each field's contract with the requiredness the rules decided (a declared `required` means "while visible").
  const contracts = useMemo<Map<string, FieldContract>>(
    () =>
      new Map(
        command.params.map((p) => [
          p.id,
          compileField({ ...p, required: p.required === true || outcome.required.has(p.id) }),
        ])
      ),
    [command.params, outcome.required]
  );

  /** The value a field is validated with: its held value until edited, else the control's. */
  const valueFor = (declaration: FieldDeclaration, controlValue: unknown): unknown => {
    const kept = held?.[declaration.id];
    return kept !== undefined && !edited.has(declaration.id)
      ? fromCommandValue(kept)
      : toContractValue(declaration, controlValue);
  };

  const inFlight = state?.phase === 'sent' || state?.phase === 'acked';

  const rejectAlert =
    state?.phase === 'reject'
      ? alertFor(
          'error',
          state.message,
          state.fieldErrors.filter((e) => !contracts.has(e.field))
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
    if (blocked !== undefined) {
      return; // a block that landed during async validation (a deleted row, a stale binding) still holds
    }
    // The whole store, not `values` (the fields mounted now): a hidden field's value stays in the store, and
    // a rule reading it before it is hidden must see it, or a field that depends on it reads it as absent.
    const wire = wireOf(
      { ...values, ...(form.getFieldsValue(true) as Record<string, unknown>) },
      edited
    );
    const ruled = evaluate(wire);
    if (ruled.errors.size > 0) {
      return; // an exhausted budget rejects (ADR-0055 D3); the fields already say so
    }
    submitting.current = true;
    const params: Record<string, CommandValue> = {};
    for (const [id, value] of Object.entries(wire)) {
      if (ruled.visible.has(id)) {
        params[id] = value; // a hidden field is never sent (D1)
      }
    }
    unsubscribe.current?.(); // drop any prior command's subscription before tracking this one
    const handle = tracker.submit(command.id, params, { timeoutMs: command.timeoutMs });
    handleRef.current = handle;
    unsubscribe.current = handle.onChange((next) => {
      setState(next);
      if (isTerminal(next)) {
        submitting.current = false; // re-armed for a deliberate resubmit
        const notice = noticeFor(command, next);
        if (notice !== undefined) {
          notify?.(notice);
        }
      }
      if (next.phase === 'result') {
        onResult?.(next.payload);
        if (onSuccess === 'reset') {
          // The fields reset; the outcome stays on screen ("Done.") so the user can tell it worked.
          const none = new Set<string>();
          setEdited(none);
          form.resetFields();
          const reset = wireOf(form.getFieldsValue(true) as Record<string, unknown>, none);
          setDecided({ wire: reset, outcome: evaluate(reset), rules, held });
        } else if (onSuccess === 'close') {
          onClose?.();
        }
      } else if (next.phase === 'reject') {
        const matched = next.fieldErrors.filter((e) => contracts.has(e.field));
        form.setFields(matched.map((e) => ({ name: e.field, errors: [e.message] })));
      }
    });
  };

  const onValuesChange = (changed: Record<string, unknown>, all: Record<string, unknown>): void => {
    const next = new Set(edited);
    for (const id of Object.keys(changed)) {
      next.add(id);
    }
    setEdited(next);
    // The whole store: `all` holds only the mounted fields, so a hidden field's kept value would read as
    // absent and a field that depends on it would stay hidden when it reappears.
    const wire = wireOf(
      { ...all, ...(form.getFieldsValue(true) as Record<string, unknown>) },
      next
    );
    setDecided({ wire, outcome: evaluate(wire), rules, held });
  };

  const fieldItem = (declaration: FieldDeclaration): React.ReactNode => {
    const disabled =
      inFlight || !outcome.enabled.has(declaration.id) || readOnly?.has(declaration.id) === true;
    const budget = outcome.errors.get(declaration.id);
    /**
     * The error a field shows without a validation trigger: an exhausted budget, or the contract's own
     * error on a READ-ONLY field (ADR-0055 D1). The user cannot change one, so its validator never fires and
     * the disabled submit would otherwise be the only sign; it says why.
     */
    const readOnlyError = (
      d: FieldDeclaration,
      locked: boolean,
      exhausted: string | undefined
    ): { validateStatus?: 'error'; help?: string } => {
      if (exhausted !== undefined) {
        return { validateStatus: 'error', help: exhausted };
      }
      if (!locked) {
        return {};
      }
      // The store, falling back to the initial values: on the first render <Form> (a child) has not yet
      // filled its store from them, so a store read alone would call a valid default "is required". A field
      // the user cleared has its key, holding undefined, so it is still validated as cleared.
      const store = form.getFieldsValue(true) as Record<string, unknown>;
      const value = Object.hasOwn(store, d.id) ? store[d.id] : mergedInitialValues[d.id];
      const message = contracts.get(d.id)?.validate(valueFor(d, value));
      return message === undefined ? {} : { validateStatus: 'error', help: message };
    };
    if (declaration.type === 'list') {
      return (
        <ListField
          key={declaration.id}
          declaration={declaration}
          disabled={disabled}
          required={contracts.get(declaration.id)?.required === true}
          {...(() => {
            const shown = readOnlyError(declaration, disabled && !inFlight, budget).help;
            return shown === undefined ? {} : { error: shown };
          })()}
        />
      );
    }
    return (
      <Form.Item
        key={declaration.id}
        name={declaration.id}
        label={declaration.title ?? declaration.id}
        tooltip={declaration.help}
        valuePropName={declaration.type === 'bool' ? 'checked' : 'value'}
        {...(declaration.type === 'timestamp' ? { getValueProps: pickerValue } : {})}
        required={contracts.get(declaration.id)?.required}
        {...readOnlyError(declaration, disabled && !inFlight, budget)}
        rules={[
          {
            validator: (_rule, value: unknown) => {
              const error = contracts.get(declaration.id)?.validate(valueFor(declaration, value));
              return error ? Promise.reject(new Error(error)) : Promise.resolve();
            },
          },
        ]}
      >
        {control(declaration, disabled)}
      </Form.Item>
    );
  };

  return (
    <Form
      form={form}
      layout="vertical"
      initialValues={mergedInitialValues}
      onFinish={submit}
      onValuesChange={onValuesChange}
      aria-label={command.title ?? command.id}
    >
      {sectionsOf(command.params, layout).map((section, i) => {
        const shown = section.fields.filter((p) => outcome.visible.has(p.id));
        if (shown.length === 0) {
          return null;
        }
        const span = Math.floor(24 / Math.min(Math.max(section.columns, 1), 4));
        return (
          <section key={`${String(i)}:${section.title ?? ''}`} data-form-section={i}>
            {section.title === undefined ? null : (
              <h4 className="sc-form-section-title">{section.title}</h4>
            )}
            <Row gutter={16}>
              {shown.map((p) => (
                // A hidden field leaves no gap: only shown fields take a cell; a list spans the row.
                <Col key={p.id} span={p.type === 'list' ? 24 : span}>
                  {fieldItem(p)}
                </Col>
              ))}
            </Row>
          </section>
        );
      })}

      {banner}
      {blocked === undefined ? null : <Alert type="warning" title={blocked} showIcon />}
      {state?.phase === 'acked' ? (
        <Alert type="info" title="Accepted — processing…" showIcon />
      ) : null}
      {rejectAlert}
      {timeoutAlert}
      {state?.phase === 'result' ? <Alert type="success" title="Done." showIcon /> : null}

      <Form.Item shouldUpdate>
        {() => {
          // Disabled while any shown field fails the same contract that validates it (forms.md T4), or a
          // rule's budget is exhausted (ADR-0055 D3).
          const current = form.getFieldsValue() as Record<string, unknown>;
          const invalid =
            outcome.errors.size > 0 ||
            command.params.some(
              (declaration) =>
                outcome.visible.has(declaration.id) &&
                contracts
                  .get(declaration.id)
                  ?.validate(valueFor(declaration, current[declaration.id])) !== undefined
            );
          return (
            <Button
              type="primary"
              htmlType="submit"
              loading={inFlight}
              disabled={inFlight || invalid || blocked !== undefined}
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
