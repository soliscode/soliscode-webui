/**
 * The view-toolbar surface (ADR-0019 Phase B, B3): renders a view's scoped actions above its content.
 * Low-rate React chrome — it re-renders on a **selection-set** change (via the per-view
 * {@link SelectionStore}, never on a data flush) and on a `chrome.view-toolbar.labelStyle` change, and
 * evaluates each action's `enabledWhen`/`visibleWhen` guards + `selection` requirement (fail-closed) to
 * decide what shows and what's enabled. The affordances render through the shared {@link LabeledAction}.
 */
import type { LabelStyle } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';
import { useSetting, type SettingsService } from '@soliscode/settings';
import { useCallback, useMemo, useSyncExternalStore, type ReactElement } from 'react';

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
import type { SelectionStore } from './selection-store.js';

export type { ScopedAction };

export interface ActionToolbarProps {
  /** The view's inherited-union actions, tagged with their declaring scope (`resolveWithScope({view})`). */
  actions: ScopedAction[];
  appId: string;
  panelId: string;
  /**
   * Rendered INSIDE the panel header rather than as its own strip (#158) — a one-view panel.
   *
   * Only chrome changes: the same actions, the same selection subscription, the same scope. The
   * caller decides, because only it knows how many views the panel has.
   */
  folded?: boolean;
  viewId: string;
  /** Whether this view's data can be re-read from its source (ADR-0035 slice 4d). */
  viewRefreshable?: boolean;
  /** Whether this view can answer a server-side search (#223) — gates the Search control. */
  viewSearchable?: boolean;
  viewColumnsChoosable?: boolean;
  /** Whether a refresh this view asked for is still in flight (slice 4d). */
  viewRefreshing?: boolean;
  /** The view's selection snapshot store — the toolbar re-renders + re-evaluates guards on a set change. */
  selectionStore: SelectionStore;
  settingsService: SettingsService;
  /** Invoke an action against the toolbar's live context (the shell routes openPanel/builtin/command). */
  /** `choice` is a DROPDOWN's picked value (ADR-0029 §3); absent for every other control. */
  invoke: (action: ActionModel, ctx: ExprContext, choice?: string) => void;
  /**
   * What a BOUND toggle (`state.table`, ADR-0029 §2) needs to observe and act. Omitted by a caller
   * with no connection or command runtime; such a toggle then renders unknown-and-unavailable, which
   * is what that surface honestly is — not a control that guesses.
   */
  bound?: BoundToggleRuntime;
  /** What a dropdown declaring `optionsFromServer` needs to ask (ADR-0029 §7, #152). */
}

const TOOLBAR_STYLE = {
  display: 'flex',
  gap: '6px',
  alignItems: 'center',
  flex: 'none',
  padding: '4px 8px',
  borderBottom: '1px solid var(--sc-color-border)',
} as const;

/**
 * The same strip FOLDED into the panel header (#158): no chrome of its own.
 *
 * A strip inside a strip would draw its own bottom border across the middle of the header row and
 * pad itself away from the controls beside it. Folded, the header owns the row and this contributes
 * only its controls — which is the whole point of one bar instead of two.
 */
const FOLDED_TOOLBAR_STYLE = {
  display: 'contents',
} as const;

export function ActionToolbar({
  actions,
  appId,
  panelId,
  viewId,
  viewRefreshable,
  viewSearchable,
  viewColumnsChoosable,
  viewRefreshing,
  selectionStore,
  settingsService,
  bound,
  invoke,
  folded,
}: ActionToolbarProps): ReactElement | null {
  // Stable subscribe/snapshot wrappers (keyed on the store) so useSyncExternalStore doesn't re-subscribe
  // each render, and so the store methods aren't passed unbound.
  const subscribe = useCallback((cb: () => void) => selectionStore.subscribe(cb), [selectionStore]);
  const getSnapshot = useCallback(() => selectionStore.snapshot(), [selectionStore]);
  const selection = useSyncExternalStore(subscribe, getSnapshot);
  // The LEAF context (ADR-0028 §5), not just the app: a view-scope settings toggle writes at view
  // scope, and an accessor without the keys would silently skip it. Harmless for `labelStyle`, whose
  // declaration carries no panel/view scope, so the cascade never looks there.
  const accessor = useMemo(
    () => settingsService.accessor({ appId, panelId, viewId }),
    [settingsService, appId, panelId, viewId]
  );
  useSettingsRefresh(settingsService);
  // A dropdown's resolved values live in the loader and are read during render, so a reply has to
  // bring this surface back — otherwise the request lands and the list keeps showing the declared
  // enum, which is the defect #152 exists to fix, one level up.
  const labelStyle =
    useSetting<LabelStyle | undefined>(accessor, 'chrome.view-toolbar.labelStyle') ?? 'both';
  // The user's pin list for this container decides which members render inline (ADR-0029 §6). At
  // =<1.8 the list is empty and `splitToolbar` falls through to the declared `primary` split.
  // Deliberately NOT memoized. `useSettingsRefresh` above re-renders this surface on every committed
  // settings mutation, but a `useMemo` keyed on [service, accessor] would return its cached list every
  // time — neither dep changes when a pin is written, so the strip would keep rendering the list it
  // captured at mount. A pin edit that persists and never appears is the exact failure this slice is
  // about, and only the e2e could see it: the unit tests mount fresh.
  const pins = effectivePins(settingsService, accessor, 'view-toolbar');

  const ctx = useMemo(
    () =>
      buildScopeContext({
        appId,
        panelId,
        viewId,
        selection,
        viewRefreshable,
        viewRefreshing,
        viewSearchable,
        viewColumnsChoosable,
      }),
    [
      appId,
      panelId,
      viewId,
      selection,
      viewRefreshable,
      viewRefreshing,
      viewSearchable,
      viewColumnsChoosable,
    ]
  );

  // Members first, then the inline/overflow split — shared with the panel header so the two surfaces
  // cannot drift (ADR-0019 #70; ADR-0029 §6 makes the split the user's pin list at 1.9).
  const members: ToolbarMember[] = [];
  for (const scoped of actions) {
    const slot = toolbarSlot(scoped, 'view');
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

  if (inline.length === 0 && overflow.length === 0) {
    return null; // no visible toolbar actions → no strip
  }
  return (
    <DropdownSurfaceProvider
      surface={{
        container: 'view-toolbar',
        instance: `${panelId}/${viewId}`,
        selectionKeys: () => selection.keys,
      }}
    >
      <div
        className="sc-view-toolbar"
        data-view-toolbar={`${panelId}/${viewId}`}
        style={folded === true ? FOLDED_TOOLBAR_STYLE : TOOLBAR_STYLE}
      >
        {inline}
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
                renderMenuControl: (
                  action: ActionModel,
                  enabled: boolean,
                  dismissMenu: () => void
                ) => (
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
          triggerName="view-toolbar-overflow"
          // The overflow is the SAME surface as the strip beside it — an action that falls into it
          // does not stop being a bound toggle, and without this one rendered unavailable purely for
          // having been pushed off the end.
          {...(bound === undefined ? {} : { bound })}
          invoke={(action, choice) => {
            invoke(action, ctx, choice);
          }}
        />
      </div>
    </DropdownSurfaceProvider>
  );
}
