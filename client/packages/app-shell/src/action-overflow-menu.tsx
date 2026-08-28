/**
 * The shared toolbar overflow menu (ADR-0019, #70): a kebab (⋯) trigger that toggles a themed popover of a
 * surface's overflow-slot actions, each rendered through {@link LabeledAction}. Used by BOTH the panel
 * header and the view toolbar (via the shared {@link toolbarSlot} predicate) so the two surfaces can't drift.
 *
 * The popover is rendered through a body portal + `position: fixed` anchored to the trigger, so a panel's
 * `overflow: hidden` content box can't clip it. `createPortal` keeps the React tree intact, so AntD theming
 * from the app-shell's ConfigProvider still applies even though the DOM node hangs off `document.body`.
 *
 * At =<1.8 it is a plain vertical button list — deliberately NOT `role="menu"` (matching the row menu, which avoids
 * the menuitem + roving-arrow semantics we don't implement) — so the trigger advertises
 * `aria-expanded`/`aria-controls`, not `aria-haspopup="menu"`. Dismisses on outside mousedown (the trigger
 * and popup both count as "inside", so a trigger click toggles rather than close-then-reopen), Escape, and
 * after an invoke.
 */
import { resolveIcon, type LabelStyle } from '@soliscode/components';
import type { SettingsService } from '@soliscode/settings';
import { Button, Tooltip } from 'antd';
import { useEffect, useId, useRef, useState, type ReactElement } from 'react';
import { createPortal } from 'react-dom';

import { ActionControl, type BoundToggleRuntime } from './action-control.js';
import { MenuNodes } from './menu-nodes.js';
import { claimEscape } from './escape-layers.js';
import { DropdownSurfaceNested } from './dropdown-options.js';
import type { MenuNode } from './menu-model.js';
import type { ReactNode } from 'react';
import type { ActionModel } from './interpreter.js';

/** A visible overflow action + whether its guard leaves it enabled (a disabled item still shows, greyed). */
export interface OverflowItem {
  action: ActionModel;
  enabled: boolean;
}

export interface ActionOverflowMenuProps {
  /** The surface's overflow-slot actions (already visibility-filtered + guard-evaluated). */
  items: OverflowItem[];
  /**
   * The RESOLVED MENU for this surface (ADR-0029 §5), from 1.9 only.
   *
   * Present, it replaces the flat list: the overflow stops being a button strip in a popup and becomes
   * the surface's menu, nested and grouped. Absent (=<1.8) the flat rendering is unchanged, byte for
   * byte — the whole version gate for this surface is one optional prop rather than a branch threaded
   * through the popup mechanics.
   */
  menu?: readonly MenuNode[];
  /**
   * Every MEMBER of the surface, with its guard result — not just the overflow half.
   *
   * The menu holds members the strip also renders inline, so resolving `enabled` from `items` alone
   * defaulted every pinned member to enabled, and gating the popup on `items.length` hid the whole
   * menu whenever the user had pinned everything.
   */
  menuMembers?: readonly OverflowItem[];
  /**
   * Render a control a menu item cannot be — a toggle (see `MenuNodes.renderControl`).
   *
   * `dismiss` is handed back because the control is rendered by the SURFACE and activated inside this
   * popup: `MenuNodes` closes the host for the items it draws itself, and a control it delegates has
   * to be given the same ability or it acts and leaves the menu open over itself.
   */
  renderMenuControl?: (action: ActionModel, enabled: boolean, dismiss: () => void) => ReactNode;
  /** A dropdown's server-resolved values, for the submenu this menu renders (ADR-0029 §7, #152). */

  labelStyle: LabelStyle;
  /** Invoke the chosen action; the surface binds its own context before passing this in. */
  /** `choice` is a DROPDOWN's picked value (ADR-0029 §3); absent for every other control. */
  invoke: (action: ActionModel, choice?: string) => void;
  /** What a BOUND toggle (ADR-0029 §2) needs; omitted, one renders unknown-and-unavailable. */
  bound?: BoundToggleRuntime;
  /** `data-action` id for the kebab trigger (tests/e2e). */
  triggerName?: string;
  /**
   * What a settings-backed toggle in the overflow needs to read its state (see `presentAction`). The
   * hosting surface supplies it — the overflow is shared by the panel header and the view toolbar,
   * which carry different contexts — and `presentAction` narrows it to each action's write scope.
   */
  settings?: { service: SettingsService; appId: string; ctx: Record<string, unknown> };
}

const POPUP_STYLE = {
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

const MORE_ICON = resolveIcon('more');

export function ActionOverflowMenu({
  items,
  menu,
  menuMembers,
  renderMenuControl,
  labelStyle,
  invoke,
  triggerName = 'overflow-menu',
  settings,
  bound,
}: ActionOverflowMenuProps): ReactElement | null {
  const [open, setOpen] = useState(false);
  const [pos, setPos] = useState<{ left: number; top: number } | null>(null);
  const triggerRef = useRef<HTMLSpanElement>(null);
  const popupRef = useRef<HTMLDivElement>(null);
  const popupId = useId();

  // If the overflow set empties while open, drop `open` NOW (React's "adjust state during render" pattern —
  // cheaper than an effect, no extra commit) — otherwise the document listeners below would linger bound
  // and the popover could spring back open at a stale position when items reappear (Codex). Guarded on
  // `open` so it can't loop.
  // What this surface has to show: the MENU at 1.9, the overflow half below it. Three gates used to
  // ask `items.length` and only one of them learned about the menu, so pinning every member emptied
  // `items`, left `menu` full, and the whole surface menu vanished.
  const hasContent = menu !== undefined ? menu.length > 0 : items.length > 0;
  if (open && !hasContent) {
    setOpen(false);
  }

  // The popover is "showing" only when open AND there is something to show.
  const showing = open && hasContent;

  // Dismiss on an outside mousedown or Escape — bound only while showing. The trigger and the popup both
  // count as "inside", so a click on the kebab toggles it closed via onClick rather than being dismissed
  // here and then reopened.
  useEffect(() => {
    if (!showing) {
      return;
    }
    const onDown = (event: MouseEvent): void => {
      const target = event.target as Node;
      if (
        triggerRef.current?.contains(target) === true ||
        popupRef.current?.contains(target) === true
      ) {
        return;
      }
      setOpen(false);
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape' && !claimEscape()) {
        setOpen(false);
      }
    };
    document.addEventListener('mousedown', onDown, true);
    document.addEventListener('keydown', onKey, true);
    return () => {
      document.removeEventListener('mousedown', onDown, true);
      document.removeEventListener('keydown', onKey, true);
    };
  }, [showing]);

  if (!hasContent) {
    return null; // nothing to show → no kebab
  }

  const toggle = (): void => {
    if (open) {
      setOpen(false);
      return;
    }
    const box = triggerRef.current?.getBoundingClientRect();
    if (box) {
      setPos({ left: box.left, top: box.bottom + 2 }); // fixed-anchored just below the kebab
    }
    setOpen(true);
  };

  return (
    <>
      <span ref={triggerRef} style={{ display: 'inline-flex' }}>
        <Tooltip title="More actions">
          <Button
            size="small"
            icon={MORE_ICON}
            aria-label="More actions"
            aria-expanded={showing}
            aria-controls={showing ? popupId : undefined}
            data-action={triggerName}
            onClick={toggle}
          />
        </Tooltip>
      </span>
      {showing &&
        pos !== null &&
        createPortal(
          // A NESTED surface: the menu copy of an action is a different live control from the
          // strip copy beside it, so it gets its own container suffix. Sharing one would make
          // opening either supersede the other's request and read the other's latch.
          <DropdownSurfaceNested suffix="menu">
            <div
              ref={popupRef}
              id={popupId}
              className="sc-action-overflow"
              data-action-overflow
              style={{ ...POPUP_STYLE, left: pos.left, top: pos.top }}
            >
              {menu !== undefined ? (
                <MenuNodes
                  nodes={menu}
                  enabledOf={(action) =>
                    (menuMembers ?? items).find((i) => i.action.id === action.id)?.enabled ?? true
                  }
                  {...(renderMenuControl === undefined
                    ? {}
                    : {
                        renderControl: (action: ActionModel, enabled: boolean) =>
                          renderMenuControl(action, enabled, () => {
                            setOpen(false);
                          }),
                      })}
                  invoke={(action, choice) => {
                    invoke(action, choice);
                  }}
                  onDone={() => {
                    setOpen(false);
                  }}
                />
              ) : (
                items.map(({ action, enabled }) => (
                  <ActionControl
                    key={action.id}
                    name={action.id}
                    size="small"
                    labelStyle={labelStyle}
                    data={{ 'data-overflow-item': '' }}
                    action={action}
                    ctx={settings?.ctx ?? {}}
                    enabled={enabled}
                    {...(settings === undefined ? {} : { settings })}
                    {...(bound === undefined ? {} : { bound })}
                    onInvoke={() => {
                      invoke(action);
                    }}
                    onSelect={(value) => {
                      invoke(action, value);
                    }}
                    // See `ActionControl.afterInvoke`: a bound toggle replaces `onInvoke`, so a
                    // dismissal folded into it stops happening for that one control type.
                    afterInvoke={() => {
                      setOpen(false);
                    }}
                  />
                ))
              )}
            </div>
          </DropdownSurfaceNested>,
          document.body
        )}
    </>
  );
}
