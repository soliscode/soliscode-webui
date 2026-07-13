/**
 * Pure helpers for grid cell editing (grid.md editing flow): preflight an {@link EditBinding} against
 * the command catalog, and build the typed command params for a committed edit. Both are renderer- and
 * tracker-free so the policy is unit-testable; the table view wires them to the {@link CommandTracker}.
 *
 * Server business rules stay authoritative (forms.md T4); this only mirrors the per-param contract for
 * a fast client-side block + the exact wire coercion (int64/timestamp → bigint, decimal → string).
 */
import type { CommandValue } from '@soliscode/connection';

import type { CommandDefinition } from './command-form.js';
import { compileFields } from './field-contract.js';
import type { EditBinding } from './table-config.js';

/** Whether a binding is usable, and (when not) why — a misconfiguration the column chooser logs/marks. */
export interface EditPreflight {
  editable: boolean;
  error?: string;
}

/**
 * Validate a binding against its command: the command must exist; {@code valueParam} and every mapped
 * command param must be real params; and every REQUIRED command param must be covered (the valueParam
 * or a mapping) — an incomplete command is never knowingly submitted. Optional params may be omitted.
 */
export function preflightEditBinding(
  binding: EditBinding,
  command: CommandDefinition | undefined
): EditPreflight {
  if (!command) {
    return {
      editable: false,
      error: `editable column "${binding.column}": unknown command "${binding.command}"`,
    };
  }
  const params = new Map(command.params.map((param) => [param.id, param]));
  if (binding.valueParam === '' || !params.has(binding.valueParam)) {
    return {
      editable: false,
      error: `editable column "${binding.column}": valueParam "${binding.valueParam}" is not a param of "${command.id}"`,
    };
  }
  const covered = new Set<string>([binding.valueParam]);
  for (const commandParam of Object.keys(binding.params ?? {})) {
    const param = params.get(commandParam);
    if (!param) {
      return {
        editable: false,
        error: `editable column "${binding.column}": mapped param "${commandParam}" is not a param of "${command.id}"`,
      };
    }
    if (commandParam === binding.valueParam) {
      // A row mapping for the valueParam would overwrite the edited value — a conflicting binding.
      return {
        editable: false,
        error: `editable column "${binding.column}": param "${commandParam}" is both the valueParam and a row mapping`,
      };
    }
    if (param.type === 'timestamp') {
      // Row timestamp fields are already micros, but the field contract's toWire scales millis→micros;
      // mapping a timestamp param from a row field would double-scale, so it isn't supported here.
      return {
        editable: false,
        error: `editable column "${binding.column}": mapping a timestamp param ("${commandParam}") from a row field is not supported`,
      };
    }
    covered.add(commandParam);
  }
  for (const param of command.params) {
    if (param.required === true && !covered.has(param.id)) {
      return {
        editable: false,
        error: `editable column "${binding.column}": required param "${param.id}" of "${command.id}" is not mapped`,
      };
    }
  }
  return { editable: true };
}

/** A built, validated, wire-typed param set, or the first failing field + its message. */
export type EditParams =
  | { ok: true; params: Record<string, CommandValue> }
  | { ok: false; field: string; message: string };

/**
 * Build the command params for a committed edit: {@code valueParam} ← the edited text, each mapped
 * param ← the row field it references; every value is validated and {@code toWire}-coerced via the
 * command's contract. Returns the first validation failure (with the offending command param) instead.
 * A mapped row field that is absent is an error — no heuristic fallback to the row key.
 */
export function buildEditParams(
  binding: EditBinding,
  command: CommandDefinition,
  editedValue: string,
  rowFields: Record<string, unknown>
): EditParams {
  const contracts = compileFields(command.params);
  const params: Record<string, CommandValue> = {};

  const coerce = (
    commandParam: string,
    raw: unknown
  ): { wire: CommandValue } | { error: string } => {
    const contract = contracts.get(commandParam);
    if (!contract) {
      return { error: `no contract for "${commandParam}"` }; // preflight should prevent this
    }
    const message = contract.validate(raw);
    if (message !== undefined) {
      return { error: message };
    }
    const wire = contract.toWire(raw);
    if (wire === undefined) {
      return { error: 'invalid value' };
    }
    return { wire };
  };

  const valueResult = coerce(binding.valueParam, editedValue);
  if ('error' in valueResult) {
    return { ok: false, field: binding.valueParam, message: valueResult.error };
  }
  params[binding.valueParam] = valueResult.wire;

  for (const [commandParam, fieldRef] of Object.entries(binding.params ?? {})) {
    const raw = rowFields[fieldRef];
    if (raw === undefined) {
      return { ok: false, field: commandParam, message: `row has no field "${fieldRef}"` };
    }
    const result = coerce(commandParam, raw);
    if ('error' in result) {
      return { ok: false, field: commandParam, message: result.error };
    }
    params[commandParam] = result.wire;
  }
  return { ok: true, params };
}
