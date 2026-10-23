/**
 * Which panel-scoped settings a panel can actually **consume** (ADR-0028 §5, #147).
 *
 * A panel-scoped declaration is app-wide: declare `grid.flashDurationMs` in an app document and every
 * panel's settings popover would offer it — including chart, gauge and pie panels, none of which read
 * it. That is precisely the "a control that appears to work and changes nothing" failure #146/#147 set
 * out to remove, reintroduced one row per panel. So the popover shows a declaration only where the
 * panel hosts a view type that reads it.
 *
 * The mapping lives here rather than in the view modules so the header can ask the question without
 * importing `table-view` (and with it the whole grid) into the React chrome.
 */
import { panelViews, type PanelModel } from './interpreter.js';
import { firstPartyPacks, type PackRegistry } from './packs.js';

/** Row flash highlight duration, read by the table view (`SolisGrid.flashDurationMs`). */
export const SETTING_FLASH_DURATION_MS = 'grid.flashDurationMs';

/**
 * Coerce a stored `grid.flashDurationMs` to a usable duration, or `undefined` for "use the built-in".
 *
 * These two ids are **app-declared**, not framework-emitted — an app may declare `grid.flashDurationMs`
 * as a `string` and the service will happily store and resolve `'fast'`, which reaches
 * `setTimeout(…, 'fast')` as a 0 ms flash. `SettingsAccessor.get<T>` is an assertion, not a check, so
 * the view has to do the checking. Non-finite values are rejected for the same reason (`NaN` is also a
 * 0 ms timeout); `0` is kept, because "disable the flash" is a meaningful setting.
 */
export function asFlashDuration(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : undefined;
}

/**
 * View type → the panel-scoped setting ids a view of that type reads.
 *
 * Keyed by `ViewModel.type`, which is exactly what `mountViewContent` switches on, so a view type that
 * starts consuming a setting is one entry away — and one that consumes none simply isn't listed.
 */
export const CONSUMED_BY_VIEW_TYPE: ReadonlyMap<string, readonly string[]> = new Map([
  ['table', [SETTING_FLASH_DURATION_MS]],
]);

/**
 * Framework panel-chrome settings, which apply to ANY panel that renders a header — the shell consumes
 * them there itself, so they need no view to opt in. Matched by prefix rather than by id so a second
 * `chrome.panel-header.*` setting doesn't have to be remembered here to keep working.
 */
const PANEL_CHROME_PREFIX = 'chrome.panel-header.';

/**
 * The view types a panel hosts, from the {@link PanelModel} it was **mounted from**.
 *
 * Deliberately not the latest model: a breaking metadata update badges a panel while it keeps running
 * its existing view tree, so filtering against the new model would hide the grid settings from a table
 * still on screen — or offer settings for a view that has not been mounted yet. The set moves on a
 * successful remount, which is when the panel really does host different views.
 */
export function hostedViewTypes(panel: PanelModel): ReadonlySet<string> {
  return new Set(panelViews(panel).map((view) => view.type));
}

/**
 * The setting ids a view of `type` reads: a core type's from {@link CONSUMED_BY_VIEW_TYPE} (pinned to the
 * server's list by `metadata/vectors/view-types/consumed-settings.json`), a pack type's from its pack's
 * declaration (ADR-0045 D3, #273).
 */
export function consumedSettings(
  type: string,
  packs: PackRegistry = firstPartyPacks
): readonly string[] {
  return CONSUMED_BY_VIEW_TYPE.get(type) ?? packs.consumedSettings(type);
}

/** Whether a panel-scoped declaration applies to a panel hosting `types` (see the module comment). */
export function panelSettingApplies(
  id: string,
  types: ReadonlySet<string>,
  packs: PackRegistry = firstPartyPacks
): boolean {
  if (id.startsWith(PANEL_CHROME_PREFIX)) {
    return true;
  }
  for (const type of types) {
    if (consumedSettings(type, packs).includes(id)) {
      return true;
    }
  }
  return false;
}
