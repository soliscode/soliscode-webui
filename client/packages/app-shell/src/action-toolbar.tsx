/**
 * The view-toolbar surface (ADR-0019 Phase B, B3): renders a view's scoped actions above its content.
 * Low-rate React chrome — it re-renders on a **selection-set** change (via the per-view
 * {@link SelectionStore}, never on a data flush) and on a `chrome.view-toolbar.labelStyle` change, and
 * evaluates each action's `enabledWhen`/`visibleWhen` guards + `selection` requirement (fail-closed) to
 * decide what shows and what's enabled. The affordances render through the shared {@link LabeledAction}.
 */
import { LabeledAction, type LabelStyle } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';
import { useSetting, type SettingsService } from '@soliscode/settings';
import { useCallback, useMemo, useSyncExternalStore, type ReactElement } from 'react';

import { buildScopeContext, evaluateAction } from './action-context.js';
import type { ActionModel, ActionScope } from './interpreter.js';
import type { SelectionStore } from './selection-store.js';

/** A resolved action tagged with the scope it was declared at (from `ActionRegistry.resolveWithScope`). */
export interface ScopedAction {
  action: ActionModel;
  scope: ActionScope['kind'];
}

export interface ActionToolbarProps {
  /** The view's inherited-union actions, tagged with their declaring scope (`resolveWithScope({view})`). */
  actions: ScopedAction[];
  appId: string;
  panelId: string;
  viewId: string;
  /** The view's selection snapshot store — the toolbar re-renders + re-evaluates guards on a set change. */
  selectionStore: SelectionStore;
  settingsService: SettingsService;
  /** Invoke an action against the toolbar's live context (the shell routes openPanel/builtin/command). */
  invoke: (action: ActionModel, ctx: ExprContext) => void;
}

/** Placements that belong to some OTHER surface (a menu path, a row/context menu, the overflow). */
const NON_TOOLBAR_PLACEMENTS = new Set(['menu', 'context', 'row-inline', 'overflow']);

/**
 * Whether an action shows in the view toolbar: a menu-path action never does; a **view-scope** action
 * shows unless explicitly placed elsewhere; an **inherited** panel/global action shows ONLY when it opts
 * in with `placement: "toolbar"` (so a global menu action doesn't leak into every view toolbar).
 */
function showsInToolbar({ action, scope }: ScopedAction): boolean {
  const placement = action.placement;
  if (placement !== undefined && NON_TOOLBAR_PLACEMENTS.has(placement)) {
    return false;
  }
  if (action.menuLocation !== undefined) {
    return false; // destined for a menu path, not the toolbar
  }
  return scope === 'view'
    ? placement === undefined || placement === 'toolbar'
    : placement === 'toolbar';
}

const TOOLBAR_STYLE = {
  display: 'flex',
  gap: '6px',
  alignItems: 'center',
  flex: 'none',
  padding: '4px 8px',
  borderBottom: '1px solid var(--sc-color-border)',
} as const;

export function ActionToolbar({
  actions,
  appId,
  panelId,
  viewId,
  selectionStore,
  settingsService,
  invoke,
}: ActionToolbarProps): ReactElement | null {
  // Stable subscribe/snapshot wrappers (keyed on the store) so useSyncExternalStore doesn't re-subscribe
  // each render, and so the store methods aren't passed unbound.
  const subscribe = useCallback((cb: () => void) => selectionStore.subscribe(cb), [selectionStore]);
  const getSnapshot = useCallback(() => selectionStore.snapshot(), [selectionStore]);
  const selection = useSyncExternalStore(subscribe, getSnapshot);
  const accessor = useMemo(() => settingsService.accessor({ appId }), [settingsService, appId]);
  const labelStyle =
    useSetting<LabelStyle | undefined>(accessor, 'chrome.view-toolbar.labelStyle') ?? 'both';

  const ctx = useMemo(
    () => buildScopeContext({ appId, panelId, viewId, selection }),
    [appId, panelId, viewId, selection]
  );

  const rendered = actions.filter(showsInToolbar).flatMap(({ action }) => {
    const { visible, enabled } = evaluateAction(action, ctx);
    if (!visible) {
      return [];
    }
    return [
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
      />,
    ];
  });

  if (rendered.length === 0) {
    return null; // no visible toolbar actions → no strip
  }
  return (
    <div
      className="sc-view-toolbar"
      data-view-toolbar={`${panelId}/${viewId}`}
      style={TOOLBAR_STYLE}
    >
      {rendered}
    </div>
  );
}
