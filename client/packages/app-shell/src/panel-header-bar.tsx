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
import { LabeledAction, type LabelStyle } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';
import { useSetting, type SettingsService } from '@soliscode/settings';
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
}: PanelHeaderBarProps): ReactElement | null {
  const accessor = useMemo(() => settingsService.accessor({ appId }), [settingsService, appId]);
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

  if (inline.length === 0 && overflow.length === 0) {
    return null; // no visible panel actions → no strip
  }
  return (
    <div className="sc-panel-header" data-panel-header={panelId} style={HEADER_STYLE}>
      {inline}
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
