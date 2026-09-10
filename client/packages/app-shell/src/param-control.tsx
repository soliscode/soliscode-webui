/**
 * A view parameter's control (ADR-0033 §2, metadataVersion 1.12): the dropdown that sets a `record`
 * view's param directly.
 *
 * It renders the param's CURRENT value and writes that same slot — it does not hold a value of its
 * own. That is the whole design: an incoming `parameter` reaction moves this control because there is
 * one piece of state, not because anything keeps two of them in step. A control with its own value
 * is the shape that produced #145 and #143, and here its symptom would be visible — a dropdown
 * showing one process while the record below it shows another.
 */
import { Select } from 'antd';
import type { ReactElement } from 'react';

/** One choice, as the option feed resolved it. */
export interface ParamChoice {
  value: string;
  label: string;
  /**
   * True when this entry is the CURRENT value injected because the fetched list lacks it — see
   * {@link ParamControlProps.choices}. Rendered visibly rather than silently, so "not in the current
   * top N" is something the reader can see rather than a mystery about a list that seems wrong.
   */
  injected?: boolean;
}

export interface ParamControlProps {
  label: string;
  /**
   * The options, already including the current value: a bounded list (`limit`) need not contain what
   * a link just delivered, and a control rendering nothing while the record renders a process is the
   * two-state symptom in the one place ADR-0033 promised it could not appear.
   */
  choices: readonly ParamChoice[];
  /** The param's current value, or undefined when it has none yet. */
  value: string | undefined;
  /** True while the option feed has not answered yet. */
  busy: boolean;
  /** Set when the list was cut short by `limit`, for the note under the options. */
  truncatedAt?: number;
  /**
   * Set when the choice subscription was REFUSED. An empty list that never resolves looks exactly
   * like a working control with nothing in it, so the refusal is shown rather than left as a
   * permanent spinner.
   */
  refused?: string;
  onPick: (value: string) => void;
}

export function ParamControl({
  label,
  choices,
  value,
  busy,
  truncatedAt,
  refused,
  onPick,
}: ParamControlProps): ReactElement {
  const options = choices.map((choice) => ({
    value: choice.value,
    // The injected entry says so in its label rather than through styling alone: a dropdown is read
    // as a list of what is available, and "the thing you are looking at is not in that list" is a
    // fact about the list, not a decoration.
    label: choice.injected === true ? `${choice.label} (not in the list)` : choice.label,
  }));
  return (
    <span
      data-param-control={label}
      style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}
    >
      <span style={{ fontSize: 11, color: 'var(--sc-color-text-muted)' }}>{label}</span>
      <Select
        size="small"
        aria-label={label}
        // `null`, never `undefined`: antd treats an undefined `value` as UNCONTROLLED, so re-issuing
        // the same choice fires no `onChange` and the control silently stops working. That cost #173
        // a debugging session across every action dropdown in the shell.
        value={value ?? null}
        options={options}
        loading={busy && refused === undefined}
        status={refused === undefined ? undefined : 'error'}
        title={refused}
        // Search by LABEL: a user picking a process knows its name, not its pid, and the default
        // filters on `value`. The nested form, because the flat `optionFilterProp` is deprecated.
        showSearch={{ optionFilterProp: 'label' }}
        popupMatchSelectWidth={false}
        placeholder="Select…"
        style={{ minWidth: 160 }}
        onChange={(next: string) => {
          onPick(next);
        }}
      />
      {refused === undefined ? null : (
        <span data-param-refused="" style={{ fontSize: 11, color: 'var(--sc-color-text-muted)' }}>
          list unavailable
        </span>
      )}
      {truncatedAt === undefined ? null : (
        <span
          data-param-truncated=""
          style={{ fontSize: 11, color: 'var(--sc-color-text-muted)' }}
          title={`Showing the first ${String(truncatedAt)} by the declared order`}
        >
          first {truncatedAt}
        </span>
      )}
    </span>
  );
}
