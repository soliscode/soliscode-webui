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
import { Button, Popover } from 'antd';
import { LabeledAction, resolveIcon, type LabelStyle } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';
import {
  PanelSettings,
  useSetting,
  visiblePanelSettings,
  type SettingsService,
} from '@soliscode/settings';
import { useMemo, type ReactElement } from 'react';

import { buildScopeContext, evaluateAction } from './action-context.js';
import { ActionOverflowMenu, type OverflowItem } from './action-overflow-menu.js';
import { toolbarSlot, type ScopedAction } from './action-placement.js';
import type { ActionModel } from './interpreter.js';

export interface PanelHeaderBarProps {
  /** The panel's inherited-union actions, tagged with their declaring scope (`resolveWithScope({panel})`). */
  actions: ScopedAction[];
  appId: string;
  panelId: string;
  settingsService: SettingsService;
  /** Invoke an action against the header's context (the shell routes openPanel/builtin/command). */
  invoke: (action: ActionModel, ctx: ExprContext) => void;
  /**
   * Audit hook for panel-scope settings edits (`setting.changed` / `setting.reset`), as the settings
   * dialog has. Without it a panel-scope edit is the only settings change that leaves no ACTION_LOG
   * trail — the row emits the event, and dropping it here would silently lose it.
   */
  onSettingAction?: (action: string, detail: Record<string, unknown>) => void;
}

const HEADER_STYLE = {
  display: 'flex',
  gap: '6px',
  alignItems: 'center',
  flex: 'none',
  padding: '4px 8px',
  borderBottom: '1px solid var(--sc-color-border)',
} as const;

export function PanelHeaderBar({
  actions,
  appId,
  panelId,
  settingsService,
  invoke,
  onSettingAction,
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

  // Split the visible panel actions by slot: `primary`/`placement:"toolbar"` render as inline buttons, the
  // rest fall to the overflow menu (ADR-0019, #70). A non-visible action drops from both.
  const inline: ReactElement[] = [];
  const overflow: OverflowItem[] = [];
  for (const scoped of actions) {
    const slot = toolbarSlot(scoped, 'panel');
    if (slot === 'hidden') {
      continue;
    }
    const { action } = scoped;
    const { visible, enabled } = evaluateAction(action, ctx);
    if (!visible) {
      continue;
    }
    if (slot === 'inline') {
      inline.push(
        <LabeledAction
          key={action.id}
          name={action.id}
          size="small"
          labelStyle={labelStyle}
          action={{
            label: action.label,
            icon: action.icon,
            description: action.description,
            disabled: !enabled,
            onInvoke: () => {
              invoke(action, ctx);
            },
          }}
        />
      );
    } else {
      overflow.push({ action, enabled });
    }
  }

  // The panel settings gear (ADR-0028 / #146): the same `settings` icon the topbar builtin uses, so
  // the two read as one control at two scopes — this one bound to THIS panel.
  //
  // Hidden when the app declares no visible panel-scoped settings, per ADR-0027: a control that opens
  // an empty popover is worse than no control. In practice the framework's own
  // `chrome.panel-header.labelStyle` is panel-scopeable, so it is present for every app that renders
  // a header at all.
  const panelSettings = visiblePanelSettings(settingsService);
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
            onAction={onSettingAction}
          />
        }
      >
        <Button
          type="text"
          size="small"
          data-panel-settings-trigger={panelId}
          aria-label="Panel settings"
          icon={resolveIcon('settings')}
        />
      </Popover>
    );

  // A panel may have settings and no actions; the strip still has to render, or the gear has nowhere
  // to live. Before ADR-0028 "no visible actions" was the whole emptiness test.
  if (inline.length === 0 && overflow.length === 0 && settingsGear === null) {
    return null; // nothing to put in the strip
  }
  return (
    <div className="sc-panel-header" data-panel-header={panelId} style={HEADER_STYLE}>
      {inline}
      {settingsGear}
      <ActionOverflowMenu
        items={overflow}
        labelStyle={labelStyle}
        triggerName="panel-header-overflow"
        invoke={(action) => {
          invoke(action, ctx);
        }}
      />
    </div>
  );
}
