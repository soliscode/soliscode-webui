/**
 * The shell chrome: the menu bar built from the metadata menus + global actions. Pure React (low
 * rate) — it renders structure and dispatches an action; the panel that opens hosts the data plane
 * outside React (doc 05). Every affordance renders through the {@link LabeledAction} primitive per
 * the menu bar's label-style, and menu items keep their `data-panel` / `data-builtin` hooks so the
 * host's wiring stays addressable in tests and by panel-linking. The panel catalog moved into the
 * catalog dialog (ADR-0022 slice 3; catalog-dialog.tsx).
 */
import { type LabelStyle } from '@soliscode/components';
import type { SettingsService } from '@soliscode/settings';
import { useMemo, type ReactElement } from 'react';

import { evaluateAction } from './action-context.js';
import { ActionControl, type BoundToggleRuntime } from './action-control.js';
import { useSettingsRefresh } from './action-presentation.js';
import type { ActionModel, ActionRegistry, ActionTarget, MenuModel } from './interpreter.js';
import { buildMenuBar } from './menu-bar-model.js';
import { MenuBarMenus } from './menu-bar.js';
import { DropdownSurfaceProvider } from './dropdown-options.js';

export interface MenuBarProps {
  menus: MenuModel[];
  /** The global action catalog; menu items resolve their lowered action through it (ADR-0019). */
  actions: ActionRegistry;
  /** Metadata-declared global `actions[]` (not lowered from a menu) — rendered as a trailing group. */
  globalActions: ActionModel[];
  /** The menu bar's effective label-style (`chrome.menubar.labelStyle`: user setting → app default → framework). */
  labelStyle: LabelStyle;
  /** Invoke an action against the app/global context (openPanel/builtin, or a command modal, ADR-0019 B5a). */
  /** `choice` is a DROPDOWN's picked value (ADR-0029 §3); absent for every other control. */
  invoke: (action: ActionModel, choice?: string) => void;
  /** What a BOUND toggle (ADR-0029 §2) needs; omitted, one renders unknown-and-unavailable. */
  bound?: BoundToggleRuntime;
  /** What a dropdown declaring `optionsFromServer` needs to ask (ADR-0029 §7, #152). */
  /**
   * The settings service + app id, so a global settings-backed toggle in the menu reflects its state
   * (ADR-0029 §2). Without them such a toggle would still *write* on click — `invokeAction` owns that —
   * and render permanently off, which is the half-working control this slice exists to prevent.
   *
   * The service rather than a ready-made accessor, matching the panel header and the view toolbar: the
   * surface owns both its scope binding and its re-render subscription, so the two cannot disagree.
   */
  settingsService?: SettingsService;
  appId?: string;
}

// No borderBottom of its own (the topbar draws the strip's rule — a nav-local border rendered a
// second, shorter line inside it); minWidth 0 + hidden overflow let the right cluster win the
// space fight instead of pushing Settings off the edge (#110).
const MENU_BAR_STYLE = {
  display: 'flex',
  gap: '16px',
  alignItems: 'center',
  padding: '4px 12px',
  // Size and leading only: the FAMILY comes from the document root, which the ThemeEngine sets
  // (#225). A `font:` shorthand here would reset it back to the UA serif.
  fontSize: '13px',
  lineHeight: 1.5,
  minWidth: 0,
  overflow: 'hidden',
} as const;

/** The test/panel-linking hook a lowered menu item carries, mirroring its target (`data-panel`/`data-builtin`). */
function itemData(target: ActionTarget): Record<string, string> {
  if (target.kind === 'openPanel') {
    return { 'data-panel': target.panel };
  }
  // Menu items now lower only to builtin targets (ADR-0022); the openPanel arm stays for
  // menuLocation-placed global actions that target a panel (ADR-0019), which render here too.
  return target.kind === 'builtin' ? { 'data-builtin': target.action } : {};
}

/** Render one action through the shared control, invoking it (against the app context) on click. */
function renderAction(
  action: ActionModel,
  labelStyle: LabelStyle,
  invoke: (action: ActionModel, choice?: string) => void,
  settings: { service: SettingsService; appId: string; ctx: Record<string, unknown> } | undefined,
  bound: BoundToggleRuntime | undefined,
  enabled: boolean
): ReactElement {
  return (
    <ActionControl
      key={action.id}
      name={action.id}
      size="small"
      labelStyle={labelStyle}
      data={itemData(action.target)}
      action={action}
      // The menu bar carries only the app context — no selection, no row. A bound toggle here keys
      // off a literal or an id; one that reads `selection`/`row` resolves no subjects and renders
      // unknown, which is the honest answer for a surface that has neither.
      ctx={settings?.ctx ?? {}}
      // BOTH halves of the guard, not just `visible`. This was hard-coded `enabled`, so an action
      // whose `enabledWhen` fails in an app-only context rendered as a live control here while every
      // other surface disabled it — half a rule applied is how a control comes to lie about itself.
      enabled={enabled}
      {...(settings === undefined ? {} : { settings })}
      {...(bound === undefined ? {} : { bound })}
      onInvoke={() => {
        invoke(action);
      }}
      onSelect={(value) => {
        invoke(action, value);
      }}
    />
  );
}

export function MenuBar({
  menus,
  actions,
  globalActions,
  labelStyle,
  invoke,
  settingsService,
  appId,
  bound,
}: MenuBarProps): ReactElement | null {
  // The menu bar's context is the app — no panel, no view — so every toggle here resolves to `app`
  // scope, which is exactly what `settingScopeForAction('global')` gives them.
  const settings = useMemo(
    () =>
      settingsService && appId !== undefined
        ? { service: settingsService, appId, ctx: {} }
        : undefined,
    [settingsService, appId]
  );
  useSettingsRefresh(settingsService);
  // A guard decides whether an affordance is SHOWN, on this surface as on every other (ADR-0019).
  // The bar rendered every global action regardless, which nothing noticed while every guard here
  // was about data — and became visible the moment the framework emitted an action guarded on
  // having a PANEL (`chrome.move-to-window`, #119): the menu bar drew a "move this panel" control
  // with no panel to move, which would refuse the pick it invited.
  //
  // The bar's context IS the app — no panel, no view, no selection — so this is the same evaluation
  // every other surface performs against its own context, not a new rule.
  const visible = useMemo(
    () =>
      globalActions.flatMap((action) => {
        const { visible: shown, enabled } = evaluateAction(action, { app: { id: appId ?? '' } });
        return shown ? [{ action, enabled }] : [];
      }),
    [globalActions, appId]
  );
  // Nothing to render (an app with no menus and no global actions, e.g. the demo after #110):
  // omit the nav entirely rather than leaving an empty padded landmark in the topbar.
  if (menus.length === 0 && visible.length === 0) {
    return null;
  }
  // From 1.9 the bar is a real menu bar (ADR-0029 §5): `menuLocation` finally places things, `menus[]`
  // and authored actions merge into one vocabulary, and a dropdown is a dropdown. Below 1.9 the flat
  // strip below renders exactly as it did — this whole surface's version gate is one branch.
  // Off the SCHEMA, not off the visible set: `pinModel` is the 1.9 marker, and every registered
  // action carries it at 1.9 — including the framework's own, which is registered in every app. Read
  // from `visible` this branch would flip with a GUARD: a 1.9 app whose global actions are all
  // guarded (on a selection, say) would fall back to the =<1.8 flat strip and lose `menuLocation`
  // nesting for its `menus[]`, on a document that never changed.
  if (globalActions.some((a) => a.pinModel === true)) {
    return (
      <MenuBarMenus
        entries={buildMenuBar(
          menus,
          (id) => actions.get(id),
          visible.map(({ action }) => ({ action, scope: 'global' as const }))
        )}
        labelStyle={labelStyle}
        invoke={invoke}
        {...(settings === undefined ? {} : { settings })}
        {...(bound === undefined ? {} : { bound })}
      />
    );
  }
  return (
    // The =<1.8 flat strip renders `ActionControl`s too, and a legacy dropdown declaring
    // `optionsFromServer` is as entitled to ask as a 1.9 one. Every surface that draws a control
    // declares itself — that is the whole point of the context, and this was the last one that did not.
    <DropdownSurfaceProvider
      surface={{ container: 'menubar', instance: appId ?? 'app', selectionKeys: () => [] }}
    >
      <nav className="sc-menubar" aria-label="Application menu" style={MENU_BAR_STYLE}>
        {menus.map((menu) => (
          <div
            key={menu.id}
            className="sc-menu"
            data-menu={menu.id}
            style={{ display: 'flex', gap: '8px', alignItems: 'center' }}
          >
            <span className="sc-menu-title" style={{ fontWeight: 600 }}>
              {menu.title}
            </span>
            {menu.items.map((item, index) => {
              // A separator is a layout entry with no action — render a vertical rule so menu order/grouping
              // survive the lowering (the index keys it: repeats aren't rejected by metadata).
              if (item.actionId === undefined) {
                if (item.type === 'separator') {
                  return (
                    <span
                      key={`sep.${String(index)}`}
                      className="sc-menu-sep"
                      role="separator"
                      aria-orientation="vertical"
                      style={{
                        alignSelf: 'stretch',
                        borderLeft: '1px solid var(--sc-color-border)',
                      }}
                    />
                  );
                }
                return null; // unknown item type — render nothing
              }
              const action = actions.get(item.actionId);
              return action
                ? renderAction(
                    action,
                    labelStyle,
                    invoke,
                    settings,
                    bound,
                    evaluateAction(action, { app: { id: appId ?? '' } }).enabled
                  )
                : null;
            })}
          </div>
        ))}
        {visible.length > 0 && (
          <div className="sc-menu" data-menu="__actions__" style={{ display: 'flex', gap: '8px' }}>
            {visible.map(({ action, enabled }) =>
              renderAction(action, labelStyle, invoke, settings, bound, enabled)
            )}
          </div>
        )}
      </nav>
    </DropdownSurfaceProvider>
  );
}
