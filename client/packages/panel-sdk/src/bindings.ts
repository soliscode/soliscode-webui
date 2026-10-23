/**
 * Whether a view's `bind` can work against its pack view type, and against the table's live columns
 * (ADR-0045 D8, #273). Publish refuses all of this for a document it can check; this is the client's
 * check for what only runtime can see (a plugin's actual columns, a schema that moved) and for a document
 * that reached the client anyway. The answer is a problem shown IN the panel, never a blank one.
 */
import type { PanelProblem } from './contract.js';
import type { ColumnType, ViewTypeDeclaration } from './declaration.js';
import { own } from './slots.js';

/**
 * The first problem with `bind`, or undefined.
 *
 * @param columns the live schema (column → type), or undefined before SUBSCRIBED: then only the
 *                declaration-side rules (unknown slot, required slot unbound) are checked
 */
export function bindingProblem(
  viewType: ViewTypeDeclaration,
  bind: Readonly<Record<string, string>>,
  columns?: ReadonlyMap<string, ColumnType>
): PanelProblem | undefined {
  for (const slot of Object.keys(bind)) {
    if (own(viewType.slots, slot) === undefined) {
      return {
        title: `'${slot}' is not a slot of ${viewType.title}.`,
        detail: `Its slots are: ${Object.keys(viewType.slots).join(', ')}.`,
      };
    }
  }
  for (const [name, slot] of Object.entries(viewType.slots)) {
    if (slot.required && own(bind, name) === undefined) {
      return { title: `${viewType.title} needs its '${name}' slot bound to a column.` };
    }
  }
  if (columns === undefined) {
    return undefined;
  }
  for (const [name, column] of Object.entries(bind)) {
    const accepted = own(viewType.slots, name)?.types ?? [];
    const type = columns.get(column);
    if (type === undefined) {
      return {
        title: `The '${name}' slot is bound to '${column}', which the table does not have.`,
      };
    }
    if (!accepted.includes(type)) {
      return {
        title: `The '${name}' slot needs ${accepted.join(' or ')}, but '${column}' is ${type}.`,
      };
    }
  }
  return undefined;
}
