/**
 * The row action menu (ADR-0019 Phase B, B4b): a transient floating menu opened at the cursor on a grid
 * row right-click. It renders the row's scoped actions (evaluated against a point-in-time context — the
 * acted row + the current selection snapshot), placement-filtered to the context menu, through the shared
 * {@link LabeledAction} per `chrome.row.labelStyle`. Dismisses on outside-click / Escape / after invoke.
 *
 * The context is a SNAPSHOT captured when the menu opens (the menu is short-lived), so — unlike the view
 * toolbar — it doesn't subscribe to the selection store. The `onInvoke(action)` seam passes the whole
 * action (not just its target) so B5a can add `command`/`bind` invocation without changing this contract.
 */
import { LabeledAction, type LabelStyle } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';
import { useSetting, type SettingsService } from '@soliscode/settings';
import { useEffect, useMemo, useRef, type ReactElement } from 'react';

import { evaluateAction } from './action-context.js';
import type { ScopedAction } from './action-toolbar.js';
import type { TogglePendingStore } from './toggle-pending.js';
import { presentAction, settingsContextFrom, useSettingsRefresh } from './action-presentation.js';
import type { ActionModel } from './interpreter.js';

/** Placements that belong to some OTHER surface (a menu path, the toolbar, the overflow). */
const NON_MENU_PLACEMENTS = new Set(['menu', 'toolbar', 'overflow']);

/**
 * Whether an action shows in the row menu: a **row-scope** action shows unless placed elsewhere (its
 * default home, plus an explicit `context`; `row-inline` is a TEMPORARY fallback here until inline row
 * affordances land); an **inherited** view/panel/global action shows ONLY with explicit
 * `placement: "context"`, so a view-toolbar default doesn't leak into every row menu. `menuLocation` and
 * toolbar/menu/overflow never show.
 */
export function showsInRowMenu({ action, scope }: ScopedAction): boolean {
  const placement = action.placement;
  if (placement !== undefined && NON_MENU_PLACEMENTS.has(placement)) {
    return false;
  }
  if (action.menuLocation !== undefined) {
    return false;
  }
  return scope === 'row'
    ? placement === undefined || placement === 'context' || placement === 'row-inline'
    : placement === 'context';
}

export interface RowActionMenuProps {
  /** The acted row's inherited-union actions, tagged with scope (`resolveWithScope({row})`). */
  actions: ScopedAction[];
  /** The evaluation context captured at open (the acted `row` + the `selection` snapshot). */
  ctx: ExprContext;
  appId: string;
  x: number;
  y: number;
  settingsService: SettingsService;
  /**
   * The shell's data-backed toggle store (ADR-0029 §2). REQUIRED, not optional: without it this
   * surface falls back to the settings-toggle path and renders a data-backed toggle permanently off,
   * which is a half-configured surface rather than a missing feature. A caller that has no toggles
   * still passes one; it simply stays empty.
   */
  togglePending: TogglePendingStore;
  /** Invoke the chosen action against the menu's context (the shell routes openPanel/builtin/command). */
  onInvoke: (action: ActionModel, ctx: ExprContext) => void;
  onDismiss: () => void;
}

const MENU_STYLE = {
  position: 'fixed',
  display: 'flex',
  flexDirection: 'column',
  alignItems: 'stretch',
  gap: '2px',
  padding: '4px',
  background: 'var(--sc-color-bg-elevated, #fff)',
  border: '1px solid var(--sc-color-border, #ccc)',
  boxShadow: '0 2px 8px rgba(0,0,0,0.2)',
  zIndex: 1000,
} as const;

export function RowActionMenu({
  actions,
  ctx,
  appId,
  x,
  y,
  settingsService,
  togglePending,
  onInvoke,
  onDismiss,
}: RowActionMenuProps): ReactElement | null {
  const ref = useRef<HTMLDivElement>(null);
  // The LEAF context, not just the app: a row menu can host an INHERITED view- or panel-scope
  // settings toggle (`placement: "context"`), and an app-only accessor would render it from the wrong
  // scope while `invokeAction` wrote to the right one — the control would show one state and change
  // another. Found in MR review.
  const accessor = useMemo(
    () => settingsService.accessor(settingsContextFrom(appId, ctx)),
    [settingsService, appId, ctx]
  );
  useSettingsRefresh(settingsService);
  const labelStyle =
    useSetting<LabelStyle | undefined>(accessor, 'chrome.row.labelStyle') ?? 'both';

  // Dismiss on an outside mousedown or Escape (capture phase, so it beats other handlers).
  useEffect(() => {
    const onDown = (event: MouseEvent): void => {
      if (ref.current && !ref.current.contains(event.target as Node)) {
        onDismiss();
      }
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        onDismiss();
      }
    };
    document.addEventListener('mousedown', onDown, true);
    document.addEventListener('keydown', onKey, true);
    return () => {
      document.removeEventListener('mousedown', onDown, true);
      document.removeEventListener('keydown', onKey, true);
    };
  }, [onDismiss]);

  const items = actions.filter(showsInRowMenu).flatMap(({ action }) => {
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
        action={presentAction(action, {
          enabled,
          settings: { service: settingsService, appId, ctx },
          toggles: { ctx, pending: togglePending },
          onInvoke: () => {
            onInvoke(action, ctx);
            onDismiss();
          },
        })}
      />,
    ];
  });

  if (items.length === 0) {
    return null; // no visible row action → no menu (the native menu was already suppressed by the grid)
  }
  // A vertical list of native buttons (each a LabeledAction) — deliberately NOT role="menu", which would
  // require menuitem children + roving-arrow keyboard semantics we don't implement.
  return (
    <div ref={ref} className="sc-row-menu" data-row-menu style={{ ...MENU_STYLE, left: x, top: y }}>
      {items}
    </div>
  );
}
