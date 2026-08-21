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

import { readPins } from './pin-policy.js';

const warned = new Set<string>();
function warnOnce(id: string, reason: string): void {
  if (!warned.has(id)) {
    warned.add(id);
    console.warn(`[topbar-pins] skipping pinned id "${id}": ${reason}`);
  }
}

export function TopbarPins({
  service,
  appId,
  declarations,
  actions,
  labelStyle,
  settingsLoaded,
  onCommit,
}: {
  service: SettingsService;
  appId: string;
  declarations: SettingDeclaration[];
  /** Handlers for framework action items (ADR-0023) — e.g. `chrome.themes` opens its dialog. */
  actions: Record<string, () => void>;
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
      {pins.map((id) => {
        const decl = declarations.find((d) => d.id === id);
        if (decl === undefined) {
          warnOnce(id, 'no such setting in this app');
          return null;
        }
        if (decl.ui?.hidden === true) {
          warnOnce(id, 'hidden settings are not pinnable');
          return null;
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
        if (!widgetSupportsCompact(decl) || !decl.scopes.includes('global')) {
          warnOnce(id, 'no compact rendition or no global scope');
          return null;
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
      })}
    </div>
  );
}
