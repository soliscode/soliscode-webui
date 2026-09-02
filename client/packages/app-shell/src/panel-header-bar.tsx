/**
 * The panel-header surface (ADR-0019 Phase B, B3c): renders a panel's scoped actions as a strip at the
 * top of the panel's content, above its view layout.
 *
 * Placement note (ADR-0019 2026-07-20 amendment): this is a panel-level *content* toolbar, not chrome
 * inside the Dockview tab. A Dockview tab is cramped and drag-sensitive, and a group's header actions are
 * the wrong granularity (one group hosts N tabbed panels) — rendering here also keeps `@soliscode/layout`
 * free of the action registry. The container id stays `panel-header` (`chrome.panel-header.labelStyle`).
 *
 * Unlike the view toolbar this does NOT subscribe to a selection store: a panel-scope action's context is
 * `{ app, panel }` only (the ADR scope table gives panel actions "the panel"), and a panel may host several
 * views through a split, so there is no single selection to read. A guard that reaches for `selection.*`
 * therefore fails closed (hidden/disabled), as does a `selection` requirement declared at panel scope.
 */
import { useCallback } from 'react';
import { Button, Popover } from 'antd';
import { builtinIcon, type LabelStyle } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';
import {
  PanelSettings,
  useSetting,
  visiblePanelSettings,
  type SettingDeclaration,
  type SettingsService,
} from '@soliscode/settings';
import { useMemo, type ReactElement } from 'react';

import { buildScopeContext, evaluateAction } from './action-context.js';
import { ActionOverflowMenu, type OverflowItem } from './action-overflow-menu.js';
import { ActionControl, type BoundToggleRuntime } from './action-control.js';
import { toolbarSlot, type ScopedAction } from './action-placement.js';
import { splitToolbar, type ToolbarMember } from './pin-resolve.js';
import { buildMenu } from './menu-model.js';
import { DropdownSurfaceProvider } from './dropdown-options.js';
import { effectivePins } from './pin-policy.js';
import { useSettingsRefresh } from './action-presentation.js';
import type { ActionModel } from './interpreter.js';
import { panelSettingApplies } from './view-settings.js';

/** Shared empty set — a fresh one per render would be pure allocation for a constant. */
const EMPTY_VIEW_TYPES: ReadonlySet<string> = new Set();

export interface PanelHeaderBarProps {
  /** The panel's inherited-union actions, tagged with their declaring scope (`resolveWithScope({panel})`). */
  actions: ScopedAction[];
  appId: string;
  panelId: string;
  /**
   * The view types this panel is MOUNTED from (ADR-0028 §5) — the applicability filter for its
   * panel-scoped settings. Omitted means "no view types known", which offers only the framework's own
   * `chrome.panel-header.*`: the safe end, since offering a setting no view reads is the bug this
   * filter exists to prevent.
   */
  hostedViewTypes?: ReadonlySet<string>;
  settingsService: SettingsService;
  /** Invoke an action against the header's context (the shell routes openPanel/builtin/command). */
  /** `choice` is a DROPDOWN's picked value (ADR-0029 §3); absent for every other control. */
  invoke: (action: ActionModel, ctx: ExprContext, choice?: string) => void;
  /**
   * What a BOUND toggle (`state.table`, ADR-0029 §2) needs to observe and act. Omitted by a caller
   * with no connection or command runtime; such a toggle then renders unknown-and-unavailable, which
   * is what that surface honestly is — not a control that guesses.
   */
  bound?: BoundToggleRuntime;
  /** What a dropdown declaring `optionsFromServer` needs to ask (ADR-0029 §7, #152). */
  /**
   * Audit hook for panel-scope settings edits (`setting.changed` / `setting.reset`), as the settings
   * dialog has. Without it a panel-scope edit is the only settings change that leaves no ACTION_LOG
   * trail — the row emits the event, and dropping it here would silently lose it.
   */
  onSettingAction?: (action: string, detail: Record<string, unknown>) => void;
  /**
   * The single view's toolbar, folded into this bar (#158).
   *
   * A DOM element rather than a React child: the toolbar is mounted imperatively by the shell (its
   * own portal, its own selection subscription), and the header only lends it a position in the row.
   * That keeps ONE toolbar implementation — the alternative, re-rendering view actions here, would
   * be a second copy of the enablement, dropdown-surface and bound-toggle wiring, which is how the
   * two would drift.
   */
  foldedToolbarHost?: HTMLElement;
}

const HEADER_STYLE = {
  display: 'flex',
  gap: '6px',
  alignItems: 'center',
  flex: 'none',
  padding: '4px 8px',
  borderBottom: '1px solid var(--sc-color-border)',
} as const;

/**
 * Lends a position in the header row to an imperatively-mounted element.
 *
 * Appends rather than replaces, and never clears on unmount: the host belongs to `mountPanel`, which
 * outlives this render and disposes the toolbar itself. A cleanup that removed it would tear down a
 * live toolbar every time the header repainted for an unrelated reason.
 */
function FoldedSlot({ host }: { host: HTMLElement }): ReactElement {
  const anchor = useCallback(
    (el: HTMLDivElement | null) => {
      if (el && host.parentElement !== el) {
        el.appendChild(host);
      }
    },
    [host]
  );
  return <div ref={anchor} style={{ display: 'contents' }} />;
}

export function PanelHeaderBar({
  actions,
  appId,
  panelId,
  hostedViewTypes,
  settingsService,
  bound,
  invoke,
  onSettingAction,
  foldedToolbarHost,
}: PanelHeaderBarProps): ReactElement | null {
  // ADR-0028: bound to the PANEL, not just the app. Without `panelId` the cascade skips panel scope
  // entirely, so every panel override would resolve to nothing — the same defect as #145's app-scope
  // bug, and equally silent.
  const accessor = useMemo(
    () => settingsService.accessor({ appId, panelId }),
    [settingsService, appId, panelId]
  );
  const labelStyle =
    useSetting<LabelStyle | undefined>(accessor, 'chrome.panel-header.labelStyle') ?? 'both';

  const ctx = useMemo(() => buildScopeContext({ appId, panelId }), [appId, panelId]);
  useSettingsRefresh(settingsService);
  // A dropdown's resolved values live in the loader and are read during render, so a reply has to
  // bring this surface back — otherwise the request lands and the list keeps showing the declared
  // enum, which is the defect #152 exists to fix, one level up.
  // The user's pin list for this container decides which members render inline (ADR-0029 §6). At
  // =<1.8 the list is empty and `splitToolbar` falls through to the declared `primary` split.
  // Deliberately NOT memoized. `useSettingsRefresh` above re-renders this surface on every committed
  // settings mutation, but a `useMemo` keyed on [service, accessor] would return its cached list every
  // time — neither dep changes when a pin is written, so the strip would keep rendering the list it
  // captured at mount. A pin edit that persists and never appears is the exact failure this slice is
  // about, and only the e2e could see it: the unit tests mount fresh.
  const pins = effectivePins(settingsService, accessor, 'panel-header');

  // Members first, then the inline/overflow split — shared with the view toolbar so the two surfaces
  // cannot drift (ADR-0019 #70; ADR-0029 §6 makes the split the user's pin list at 1.9). A non-visible
  // action drops from both.
  const members: ToolbarMember[] = [];
  for (const scoped of actions) {
    const slot = toolbarSlot(scoped, 'panel');
    if (slot === 'hidden') {
      continue;
    }
    const { visible, enabled } = evaluateAction(scoped.action, ctx);
    if (visible) {
      members.push({ scoped, enabled, slot });
    }
  }
  const split = splitToolbar(members, pins);
  // From 1.9 the overflow IS this surface's menu (ADR-0029 §5): nested by `menuLocation`, grouped by
  // `menuGroup`, and holding every MEMBER — own-scope plus inherited actions that opted in through
  // `toolbars`, which is why it is built from `members` and not from the overflow half of the split.
  // Reading it as "own-scope only" would delete §6's inherited opt-in from the other direction.
  const menu = members.some((m) => m.scoped.action.pinModel === true)
    ? buildMenu(members.map((m) => m.scoped))
    : undefined;
  const inline: ReactElement[] = [];
  const overflow: OverflowItem[] = [];
  for (const { scoped, enabled } of split.overflow) {
    overflow.push({ action: scoped.action, enabled });
  }
  for (const { scoped, enabled } of split.inline) {
    const { action } = scoped;
    inline.push(
      <ActionControl
        key={action.id}
        name={action.id}
        size="small"
        labelStyle={labelStyle}
        action={action}
        ctx={ctx}
        enabled={enabled}
        settings={{ service: settingsService, appId, ctx }}
        {...(bound === undefined ? {} : { bound })}
        onInvoke={() => {
          invoke(action, ctx);
        }}
        onSelect={(value) => {
          invoke(action, ctx, value);
        }}
      />
    );
  }

  // The panel settings gear (ADR-0028 / #146): the same `settings` icon the topbar builtin uses, so
  // the two read as one control at two scopes — this one bound to THIS panel.
  //
  // Hidden when the app declares no visible panel-scoped settings, per ADR-0027: a control that opens
  // an empty popover is worse than no control. In practice the framework's own
  // `chrome.panel-header.labelStyle` is panel-scopeable, so it is present for every app that renders
  // a header at all.
  //
  // Filtered to what THIS panel can consume: a panel-scoped declaration is app-wide, so an app that
  // declares `grid.*` would otherwise offer grid settings on its chart and gauge panels too.
  const applies = (decl: SettingDeclaration): boolean =>
    panelSettingApplies(decl.id, hostedViewTypes ?? EMPTY_VIEW_TYPES);
  const panelSettings = visiblePanelSettings(settingsService, applies);
  const settingsGear =
    panelSettings.length === 0 ? null : (
      <Popover
        trigger="click"
        placement="bottomRight"
        content={
          <PanelSettings
            service={settingsService}
            appId={appId}
            panelId={panelId}
            applies={applies}
            onAction={onSettingAction}
          />
        }
      >
        <Button
          type="text"
          size="small"
          data-panel-settings-trigger={panelId}
          aria-label="Panel settings"
          icon={builtinIcon('settings')}
        />
      </Popover>
    );

  const surfaceMenu = (
    <ActionOverflowMenu
      settings={{ service: settingsService, appId, ctx }}
      items={overflow}
      {...(menu === undefined
        ? {}
        : {
            menu,
            // Every member, not just the overflow half: the menu holds what the strip renders
            // inline too, so `enabled` and the toggle controls must resolve across all of them.
            menuMembers: members.map(({ scoped, enabled }) => ({
              action: scoped.action,
              enabled,
            })),
            renderMenuControl: (action: ActionModel, enabled: boolean, dismissMenu: () => void) => (
              <ActionControl
                name={action.id}
                size="small"
                labelStyle={labelStyle}
                action={action}
                ctx={ctx}
                enabled={enabled}
                settings={{ service: settingsService, appId, ctx }}
                {...(bound === undefined ? {} : { bound })}
                onInvoke={() => {
                  invoke(action, ctx);
                }}
                // The menu must close on EVERY activation path. `MenuNodes` dismisses its host for
                // items it renders itself; a toggle is rendered here instead, so the dismissal has
                // to come with it — the row menu and the bar pass this and these two did not, which
                // left the popup open over a control that had already acted.
                afterInvoke={dismissMenu}
                onSelect={(value) => {
                  invoke(action, ctx, value);
                }}
              />
            ),
          })}
      labelStyle={labelStyle}
      triggerName="panel-header-overflow"
      // The overflow is the SAME surface as the strip beside it — an action that falls into it
      // does not stop being a bound toggle, and without this one rendered unavailable purely for
      // having been pushed off the end.
      {...(bound === undefined ? {} : { bound })}
      invoke={(action, choice) => {
        invoke(action, ctx, choice);
      }}
    />
  );

  // A panel may have settings and no actions; the strip still has to render, or the gear has nowhere
  // to live. Before ADR-0028 "no visible actions" was the whole emptiness test.
  //
  // A FOLDED toolbar counts as content too (#158). Without this clause a one-view panel that
  // declares view actions but no panel actions and no visible panel settings would render no bar at
  // all — folding would have removed the only toolbar it had, which is a worse outcome than the two
  // stacked strips the fold exists to fix. The slot may itself turn out empty (every view action
  // hidden by its guard); an empty flex row is the cost of not duplicating the toolbar's own
  // visibility rules here, and duplicating them is how the two would disagree.
  if (
    inline.length === 0 &&
    overflow.length === 0 &&
    settingsGear === null &&
    foldedToolbarHost === undefined
  ) {
    return null; // nothing to put in the strip
  }
  return (
    <DropdownSurfaceProvider
      surface={{ container: 'panel-header', instance: panelId, selectionKeys: () => [] }}
    >
      {/*
        Laid out like the SHELL TOPBAR (app-shell.tsx): menu left, a spacer, then the pinned
        actions, then the settings gear LAST. The two surfaces read as one control at two scopes,
        so they should not be arranged differently — the gear used to sit mid-row, between the
        actions and the overflow, which made it look like just another action.

        DOM order IS visual order here (the gap is a spacer, not `row-reverse` or `order`), so the
        tab sequence follows the eye and the gear is last to reach as well as last to see.
      */}
      <div className="sc-panel-header" data-panel-header={panelId} style={HEADER_STYLE}>
        {surfaceMenu}
        <div style={{ marginLeft: 'auto' }} />
        {inline}
        {foldedToolbarHost === undefined ? null : <FoldedSlot host={foldedToolbarHost} />}
        {settingsGear}
      </div>
    </DropdownSurfaceProvider>
  );
}
