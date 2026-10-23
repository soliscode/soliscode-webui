/**
 * Slot access over decoded rows (ADR-0045 D4): the shell applies the application's `bind`, so pack code
 * reads `row.num('close')`, never a column name.
 */
import type { PanelRow } from '@soliscode/connection';

import type { SlotRow, SlotValue } from './contract.js';

/**
 * `record[key]` only when it is the record's OWN property. Slot, bind and config objects come from JSON
 * whose keys an author controls, and a plain lookup would answer `toString` or `constructor` from the
 * prototype (#273 review): every lookup by a declared or bound name goes through this.
 */
export function own<T>(record: Readonly<Record<string, T>>, key: string): T | undefined {
  return Object.hasOwn(record, key) ? record[key] : undefined;
}

/** A finite number from a decoded value: a decimal arrives as a numeric string. Booleans are not numbers. */
export function toNumber(raw: unknown): number | undefined {
  if (typeof raw === 'number') {
    return Number.isFinite(raw) ? raw : undefined;
  }
  if (typeof raw === 'string' && raw.trim() !== '') {
    const n = Number(raw);
    return Number.isFinite(n) ? n : undefined;
  }
  return undefined;
}

/** A row read through `bind` (slot → column). */
export function slotRow(row: PanelRow, bind: Readonly<Record<string, string>>): SlotRow {
  const get = (slot: string): SlotValue | undefined => {
    const column = own(bind, slot);
    return column === undefined ? undefined : row.fields[column];
  };
  return {
    key: row.key,
    get,
    num: (slot) => toNumber(get(slot)),
    time: (slot) => {
      const micros = toNumber(get(slot));
      return micros === undefined ? undefined : new Date(micros / 1000);
    },
  };
}
