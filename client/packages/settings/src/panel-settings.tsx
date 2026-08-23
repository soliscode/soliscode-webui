/**
 * The panel settings surface (settings-framework.md §Surfaces (2), ADR-0028 / #146).
 *
 * The declarations whose `scopes` include `panel`, bound to one panel's context — the panel-scoped
 * counterpart of {@link SettingsDialog}, and the only way to reach a panel-scope setting.
 *
 * It renders the dialog's own {@link SettingRow}, deliberately: reset-to-inherited, the source badge
 * and inline error surfacing all live there, and a popover built on `SettingsForm` instead would have
 * offered no way to clear an override at all (that form resets only when a widget emits `null`, which
 * an enum `Select` never does).
 *
 * This is the modal/popover CONTENT; the host supplies the trigger and the popover chrome.
 */
import { Empty, Typography } from 'antd';
import { useEffect, useMemo, useReducer, type ReactElement } from 'react';

import { SettingRow } from './settings-dialog.js';
import type { SettingsService } from './settings-service.js';
import type { SettingDeclaration } from './types.js';

export interface PanelSettingsProps {
  service: SettingsService;
  appId: string;
  panelId: string;
  /**
   * Applicability filter (ADR-0028 §5): keep only declarations THIS panel can actually consume.
   *
   * Injected rather than decided here: which ids a panel consumes depends on the view types it hosts,
   * which is app-shell knowledge. Omitted means "every visible panel-scope declaration", which is what
   * a host with no view model (the settings package's own tests) wants.
   */
  applies?: (decl: SettingDeclaration) => boolean;
  /** Audit hook, as the dialog's — `setting.changed` / `setting.reset`. */
  onAction?: (action: string, detail: Record<string, unknown>) => void;
}

/**
 * The visible panel-scope declarations for one panel — the predicate the header uses to decide on the
 * gear, and the list the popover renders. The two MUST come from this one function: a trigger that
 * opens an empty popover is the same defect as a popover with no trigger.
 */
export function visiblePanelSettings(
  service: SettingsService,
  applies?: (decl: SettingDeclaration) => boolean
): SettingDeclaration[] {
  return service
    .declarations('panel')
    .filter((d) => d.ui?.hidden !== true)
    .filter((d) => applies?.(d) ?? true);
}

export function PanelSettings({
  service,
  appId,
  panelId,
  applies,
  onAction,
}: PanelSettingsProps): ReactElement {
  const ctx = useMemo(() => ({ appId, panelId }), [appId, panelId]);
  const decls = visiblePanelSettings(service, applies);

  // The row's contract (see SettingRow): re-render on ANY committed mutation, not just ones that
  // change an effective value, or the source badge and Reset go stale the moment they are used.
  const [, refreshAll] = useReducer((n: number) => n + 1, 0);
  useEffect(() => service.onChange(refreshAll), [service]);

  return (
    <div data-panel-settings={panelId} style={{ minWidth: 320, maxWidth: 420 }}>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
        Applies to this panel only.
      </Typography.Text>
      <div style={{ marginTop: 8 }}>
        {decls.length === 0 ? (
          // Reachable only if a declaration disappears while the popover is open — the trigger is
          // hidden when there are none (ADR-0027: a control that opens nothing is worse than none).
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="No settings for this panel" />
        ) : (
          decls.map((decl) => (
            <SettingRow
              key={decl.id}
              decl={decl}
              service={service}
              scope="panel"
              ctx={ctx}
              onAction={onAction}
            />
          ))
        )}
      </div>
    </div>
  );
}
