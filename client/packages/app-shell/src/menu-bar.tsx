/**
 * The app menu bar at metadataVersion 1.9+ (ADR-0029 §5, #148 slice 3).
 *
 * A top-level entry is either a **menu** — a button that opens a dropdown of `MenuNodes` — or a single
 * **action** rendered inline, which is what a one-segment `menuLocation` means and what every global
 * action did before this slice. Below 1.9 `MenuBar` renders its original flat strip instead; this
 * component is only reached from the 1.9 branch.
 */
import { useEffect, useRef, useState, type ReactElement } from 'react';
import type { LabelStyle } from '@soliscode/components';
import type { SettingsService } from '@soliscode/settings';

import { ActionControl, type BoundToggleRuntime } from './action-control.js';
import type { ActionModel } from './interpreter.js';
import type { BarEntry } from './menu-bar-model.js';
import { MenuNodes } from './menu-nodes.js';
import { claimEscape } from './escape-layers.js';
import { DropdownSurfaceNested, DropdownSurfaceProvider } from './dropdown-options.js';

const BAR_STYLE = {
  display: 'flex',
  alignItems: 'center',
  gap: '4px',
} as const;

const DROPDOWN_STYLE = {
  position: 'absolute',
  top: '100%',
  left: 0,
  minWidth: '180px',
  padding: '4px 0',
  background: 'var(--sc-color-surface)',
  border: '1px solid var(--sc-color-border)',
  borderRadius: '4px',
  boxShadow: '0 4px 16px rgba(0,0,0,0.18)',
  zIndex: 20,
} as const;

export interface MenuBarMenusProps {
  entries: readonly BarEntry[];
  labelStyle: LabelStyle;
  invoke: (action: ActionModel, choice?: string) => void;
  settings?: { service: SettingsService; appId: string; ctx: Record<string, unknown> };
  bound?: BoundToggleRuntime;
  /** What a dropdown declaring `optionsFromServer` needs to ask (ADR-0029 §7, #152). */
}

export function MenuBarMenus({
  entries,
  labelStyle,
  invoke,
  settings,
  bound,
}: MenuBarMenusProps): ReactElement {
  const [openId, setOpenId] = useState<string | null>(null);
  const navRef = useRef<HTMLElement | null>(null);

  // Dismiss on an outside mousedown or Escape, the same contract the other two menu surfaces use —
  // bound only while a dropdown is open so the bar costs nothing when it is closed.
  useEffect(() => {
    if (openId === null) {
      return;
    }
    const onDown = (e: MouseEvent): void => {
      if (!(e.target instanceof Node) || navRef.current?.contains(e.target) !== true) {
        setOpenId(null);
      }
    };
    const onKey = (e: KeyboardEvent): void => {
      if (e.key === 'Escape' && !claimEscape()) {
        setOpenId(null);
      }
    };
    document.addEventListener('mousedown', onDown, true);
    document.addEventListener('keydown', onKey, true);
    return () => {
      document.removeEventListener('mousedown', onDown, true);
      document.removeEventListener('keydown', onKey, true);
    };
  }, [openId]);

  return (
    <DropdownSurfaceProvider
      surface={{ container: 'menubar', instance: 'app', selectionKeys: () => [] }}
    >
      <nav ref={navRef} className="sc-menubar" aria-label="Application menu" style={BAR_STYLE}>
        {entries.map((entry) => {
          if (entry.kind === 'action') {
            return (
              <ActionControl
                key={entry.action.id}
                name={entry.action.id}
                size="small"
                labelStyle={labelStyle}
                action={entry.action}
                ctx={settings?.ctx ?? {}}
                enabled
                {...(settings === undefined ? {} : { settings })}
                {...(bound === undefined ? {} : { bound })}
                onInvoke={() => {
                  invoke(entry.action);
                }}
                onSelect={(value) => {
                  invoke(entry.action, value);
                }}
              />
            );
          }
          const open = openId === entry.id;
          return (
            <div key={entry.id} style={{ position: 'relative' }} data-menu={entry.id}>
              <button
                type="button"
                className="sc-menu-title"
                aria-haspopup="menu"
                aria-expanded={open}
                data-menu-trigger={entry.title}
                style={{
                  background: 'none',
                  border: 'none',
                  font: 'inherit',
                  color: 'inherit',
                  padding: '4px 8px',
                  cursor: 'pointer',
                }}
                onClick={() => {
                  setOpenId(open ? null : entry.id);
                }}
              >
                {entry.title}
              </button>
              {open && (
                <div style={DROPDOWN_STYLE}>
                  {/* The bar's dropdown is the MENU copy of these actions — nested, so it cannot
                      share a surface key with anything the bar renders inline beside it. */}
                  <DropdownSurfaceNested suffix="menu">
                    <MenuNodes
                      nodes={entry.nodes}
                      // The bar carries only the app context — no selection, no row — so a guard reading
                      // `selection` fails closed rather than guessing, exactly as the flat strip did.
                      enabledOf={() => true}
                      renderControl={(action, enabled) => (
                        <ActionControl
                          name={action.id}
                          size="small"
                          labelStyle={labelStyle}
                          action={action}
                          ctx={settings?.ctx ?? {}}
                          enabled={enabled}
                          {...(settings === undefined ? {} : { settings })}
                          {...(bound === undefined ? {} : { bound })}
                          onInvoke={() => {
                            invoke(action);
                          }}
                          afterInvoke={() => {
                            setOpenId(null);
                          }}
                          onSelect={(value) => {
                            invoke(action, value);
                          }}
                        />
                      )}
                      invoke={(action, choice) => {
                        invoke(action, choice);
                      }}
                      onDone={() => {
                        setOpenId(null);
                      }}
                    />
                  </DropdownSurfaceNested>
                </div>
              )}
            </div>
          );
        })}
      </nav>
    </DropdownSurfaceProvider>
  );
}
