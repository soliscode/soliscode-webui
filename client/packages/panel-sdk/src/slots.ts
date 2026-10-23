/**
 * Slot access over decoded rows (ADR-0045 D4): the shell applies the application's `bind`, so pack code
 * reads `row.num('close')`, never a column name.
 */
import type { PanelRow } from '@soliscode/connection';

import type { SlotRow, SlotValue } from './contract.js';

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
    const column = bind[slot];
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
