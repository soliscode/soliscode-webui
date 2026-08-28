/**
 * The topbar pin strip (ADR-0023 §6): renders the effective `chrome.topbar.pins` — each id
 * through the setting-widget registry's COMPACT variant, actions as `LabeledAction`s. The strip
 * reads AND writes the GLOBAL value explicitly (what it shows is always what it controls; a
 * shadowing app override is the Settings dialog's territory). Unknown / unpinnable / hidden ids
 * are skipped with one console warning each — never an error state (publish validation only
 * guarantees reference existence). Value widgets are disabled until persisted settings load
 * (#89: a pre-load pick would be overwritten by the load).
 */
import { useEffect, useMemo, useReducer, type ReactElement } from 'react';
import { LabeledAction, type LabelStyle } from '@soliscode/components';
import {
  renderWidget,
  widgetSupportsCompact,
  type SettingDeclaration,
  type SettingsService,
} from '@soliscode/settings';

import { capSurface, readPins } from './pin-policy.js';
import {
  ACTION_PIN_PREFIX,
  containerInScope,
  type ActionModel,
  type ActionRegistry,
} from './interpreter.js';
import { ActionControl, type BoundToggleRuntime } from './action-control.js';
import { dropdownDepsFor, type DropdownOptionsRuntime } from './dropdown-options.js';

const warned = new Set<string>();
function warnOnce(id: string, reason: string): void {
  if (!warned.has(id)) {
    warned.add(id);
    console.warn(`[topbar-pins] skipping pinned id "${id}": ${reason}`);
  }
}

/**
 * Whether an entry can be drawn in the topbar at all — the filter the cap is applied AFTER.
 *
 * The `action:` arm checks **pinnability**, not merely existence. A DOCUMENT can no longer declare one
 * (publish rejects that from 1.9), but a user's STORED list carries them, and it outlives the metadata
 * that justified it: a republish can retire an action's `toolbars.topbar`, or re-scope it below the top
 * bar, and the stored entry would otherwise still render — and INVOKE — with app-only context. This is
 * the mirroring client drop, and it is what keeps a =<1.8 or pre-1.9-validator document honest too.
 */
function renderable(
  id: string,
  declarations: SettingDeclaration[],
  actions: Record<string, () => void>,
  actionRegistry: ActionRegistry
): boolean {
  const declared = declarations.find((d) => d.id === id);
  // A DECLARED setting wins over the `action:` prefix, whatever its spelling. Below 1.9 the prefix is
  // not reserved, so `action:mine` can be a perfectly ordinary boolean setting — and entering the
  // action arm for it would silently stop rendering a pin that worked before this slice. At 1.9 no
  // such declaration can exist, so the branch is unreachable there rather than merely unlikely.
  if (declared === undefined && id.startsWith(ACTION_PIN_PREFIX)) {
    const found = actionRegistry.getScoped(id.slice(ACTION_PIN_PREFIX.length));
    if (found === undefined) {
      warnOnce(id, 'no such action in this app');
      return false;
    }
    if (found.action.toolbars?.topbar === undefined) {
      warnOnce(id, 'action does not declare `toolbars.topbar`');
      return false;
    }
    if (!containerInScope('topbar', found.scope.kind)) {
      warnOnce(id, 'action is declared below the top bar and cannot surface there');
      return false;
    }
    return true;
  }
  const decl = declared;
  if (decl === undefined) {
    warnOnce(id, 'no such setting in this app');
    return false;
  }
  if (decl.ui?.hidden === true) {
    warnOnce(id, 'hidden settings are not pinnable');
    return false;
  }
  if (decl.type === 'action') {
    if (actions[decl.id] === undefined) {
      warnOnce(id, 'action item has no registered handler');
      return false;
    }
    return true; // an action item has no value widget, so the compact rule below does not apply
  }
  // The fourth check, and the one that stayed behind when the other three moved here: publish
  // guarantees global scope but NOT a compact rendition, so a `string` or `int` setting can be
  // legitimately pinned and draw nothing. Left inline it sat AFTER the cap, consuming one of the
  // 32 slots to render an empty span — which is precisely what "the cap bounds what this strip
  // DRAWS" says it must not do.
  if (!widgetSupportsCompact(decl) || !decl.scopes.includes('global')) {
    warnOnce(id, 'no compact rendition or no global scope');
    return false;
  }
  return true;
}

export function TopbarPins({
  service,
  appId,
  declarations,
  actions,
  actionRegistry,
  invokeAction,
  bound,
  dropdownOptions,
  labelStyle,
  settingsLoaded,
  onCommit,
}: {
  service: SettingsService;
  appId: string;
  declarations: SettingDeclaration[];
  /** Handlers for framework action items (ADR-0023) — e.g. `chrome.themes` opens its dialog. */
  actions: Record<string, () => void>;
  /**
   * The action catalog, for `action:`-prefixed entries (ADR-0029 §6). Without it the strip resolves
   * every entry as a settings id, and an action pinned to the topbar publishes, appears in the emitted
   * default, is offered by the pin editor — and silently renders nothing.
   */
  actionRegistry: ActionRegistry;
  /** Invoke a pinned action against the app context, as the menu bar does for a global action. */
  invokeAction: (action: ActionModel, choice?: string) => void;
  /** What a bound toggle needs, when a pinned action is one (ADR-0029 §2). */
  bound?: BoundToggleRuntime;
  /**
   * What a pinned DROPDOWN needs to ask the server for its values (ADR-0029 §7, #152).
   *
   * The topbar strip is the fifth surface that renders an `ActionControl`, and the one still unwired
   * after the other four were fixed — a global dropdown pinned here went on rendering its declared
   * enum. Every surface that draws a control has to be able to ask, or the feature is "wired" in
   * exactly the sense this issue exists to disprove.
   */
  dropdownOptions?: DropdownOptionsRuntime;
  labelStyle: LabelStyle;
  settingsLoaded: boolean;
  /** Audit hook for a pinned value commit (the shell maps it to ACTION_LOG like a dialog row). */
  onCommit?: (id: string, value: unknown) => void;
}): ReactElement {
  // The pin LIST resolves through the app-scoped cascade (an app-scope list may shadow global);
  // pinned VALUES read/write global explicitly (ADR-0023 §3).
  const appAccessor = useMemo(() => service.accessor({ appId }), [service, appId]);
  const globalAccessor = useMemo(() => service.accessor({}), [service]);
  // Re-render on ANY committed mutation: the pin list itself, a pinned value, a cross-window sync.
  const [, refresh] = useReducer((n: number) => n + 1, 0);
  useEffect(() => service.onChange(refresh), [service]);

  const pinsDecl = declarations.find((d) => d.id === 'chrome.topbar.pins');
  const defaultList = ((): string[] => {
    try {
      const parsed: unknown = JSON.parse(
        typeof pinsDecl?.default === 'string' ? pinsDecl.default : '[]'
      );
      return Array.isArray(parsed) ? (parsed as string[]) : [];
    } catch {
      return [];
    }
  })();
  const pins = readPins(appAccessor, defaultList);

  return (
    <div
      className="sc-topbar-pins"
      data-topbar-pins=""
      style={{ display: 'flex', alignItems: 'center', gap: 12 }}
    >
      {/* The cap is applied AFTER resolution, not before: capping the raw list would let 32 stale or
          unrenderable entries consume the whole allowance and hide every valid entry behind them.
          What the cap bounds is what this strip DRAWS. */}
      {capSurface(pins.filter((id) => renderable(id, declarations, actions, actionRegistry))).map(
        (id) => {
          // Same ordering as `renderable`: a declared setting wins over the `action:` prefix, which is
          // only reserved from 1.9.
          if (
            declarations.find((d) => d.id === id) === undefined &&
            id.startsWith(ACTION_PIN_PREFIX)
          ) {
            const found = actionRegistry.getScoped(id.slice(ACTION_PIN_PREFIX.length));
            if (found === undefined) {
              return null; // already reported by `renderable`
            }
            return (
              <ActionControl
                key={id}
                name={found.action.id}
                size="small"
                labelStyle={labelStyle}
                action={found.action}
                // The topbar carries only the app context — no selection, no row — exactly as the menu
                // bar does, so a guard reading `selection`/`row` fails closed rather than guessing.
                ctx={{ app: { id: appId } }}
                options={dropdownDepsFor(dropdownOptions, found.action, {
                  container: 'topbar',
                  instance: appId,
                })}
                enabled
                settings={{ service, appId, ctx: { app: { id: appId } } }}
                {...(bound === undefined ? {} : { bound })}
                onInvoke={() => {
                  invokeAction(found.action);
                }}
                onSelect={(value) => {
                  invokeAction(found.action, value);
                }}
              />
            );
          }
          const decl = declarations.find((d) => d.id === id);
          if (decl === undefined || decl.ui?.hidden === true) {
            return null; // already reported by `renderable`
          }
          if (decl.type === 'action') {
            const handler = actions[id];
            if (handler === undefined) {
              warnOnce(id, 'action item has no registered handler');
              return null;
            }
            return (
              <LabeledAction
                key={id}
                name={id}
                size="small"
                labelStyle={labelStyle}
                action={{
                  label: decl.title,
                  icon: decl.ui?.icon !== undefined ? decl.ui.icon : undefined,
                  description: decl.ui?.help,
                  onInvoke: handler,
                }}
              />
            );
          }
          return (
            <span
              key={id}
              data-pinned-setting={id}
              style={settingsLoaded ? undefined : { pointerEvents: 'none', opacity: 0.6 }}
            >
              {renderWidget(
                decl,
                globalAccessor.get(id),
                (next) => {
                  if (settingsLoaded && next !== null && next !== undefined) {
                    // Audit AFTER persistence succeeds (the dialog-row rule): a rejected save
                    // rolls back locally and must leave no "changed" audit event.
                    globalAccessor.set(id, next, 'global').then(
                      () => {
                        onCommit?.(id, decl.sensitive === true ? '[redacted]' : next);
                      },
                      () => undefined
                    );
                  }
                },
                (next) => globalAccessor.validates(id, next),
                'compact'
              )}
            </span>
          );
        }
      )}
    </div>
  );
}
