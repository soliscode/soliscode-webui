import { Alert, Button, Space, Tabs, Tag, Typography } from 'antd';
import { useEffect, useMemo, useReducer, useState, type ReactElement, type ReactNode } from 'react';

import type { SettingsService } from './settings-service.js';
import type { Scope, SettingDeclaration, SettingsContext } from './types.js';
import { useSetting } from './use-setting.js';
import { renderWidget } from './widgets.js';

export interface SettingsDialogProps {
  service: SettingsService;
  /** The current app id — supplies the App tab's scope key. */
  appId: string;
  /**
   * Audit hook: the app shell maps these to ACTION_LOG (doc 10 §User-action audit). The value of a
   * {@code sensitive} declaration is redacted here, never sent (features/settings.md T12).
   */
  onAction?: (action: string, detail: Record<string, unknown>) => void;
  /**
   * Handlers for framework-emitted `action` items (ADR-0023): an action row renders a button
   * invoking its handler; an id with no handler renders disabled (console warning at render).
   */
  actions?: Record<string, () => void>;
  /**
   * Topbar pinning (ADR-0023), supplied by the shell; absent, no pin toggles render (the
   * settings package stays host-agnostic). `toggle` writes at the given scope with the
   * copy-on-write + scope-aware-prune rules — all policy lives host-side.
   */
  pinning?: {
    pinnable: (id: string) => boolean;
    /** Membership in the list the given TAB edits (global tab → the global list, ADR-0023). */
    isPinned: (id: string, scope: Scope) => boolean;
    toggle: (id: string, scope: Scope) => void;
  };
  /**
   * The per-container pin editor (ADR-0029 §6), rendered at the top of each scope tab.
   *
   * A RENDER SLOT rather than a component this package owns, because a pin list holds `action:` entries
   * and resolving those needs the action registry — which lives in the shell. ADR-0023 fences
   * `SettingDeclaration` `type: "action"` to framework-emitted items, so app actions must not be
   * modelled as settings rows just to make them renderable here.
   */
  pinEditor?: (scope: Scope) => ReactNode;
}

/**
 * One declaration as a row: label, help, source badge, widget, Reset and (optionally) a pin toggle.
 *
 * Exported since ADR-0028 so the panel settings popover renders the SAME row rather than a second,
 * thinner one. It carries a contract with it: the row reads `source` and `hasOverride` fresh on every
 * render and relies on its PARENT subscribing to `service.onChange` to re-render on mutations that do
 * not change this row's effective value. A host that skips that subscription gets a stale source badge
 * and a Reset button that does not enable.
 */
/**
 * The global settings dialog (settings-framework.md §Surfaces): tabs per scope — **Global** and the
 * current **App** — each rendering the declarations overridable at that scope, with the effective value +
 * the scope it came from, a "reset to inherited" affordance when this scope holds an override, and inline
 * surfacing of a persistence rejection. Panel/view-scope settings are edited from the panel header menu,
 * not here. This is the modal CONTENT (like {@code ThemeEditor}); the app shell wraps it in a Modal.
 */
interface ScopeTab {
  key: string;
  label: string;
  scope: Scope;
  ctx: SettingsContext;
}

export function SettingsDialog({
  service,
  appId,
  onAction,
  actions,
  pinning,
  pinEditor,
}: SettingsDialogProps): ReactElement {
  const tabs = useMemo<ScopeTab[]>(
    () => [
      { key: 'global', label: 'Global', scope: 'global', ctx: {} },
      { key: 'app', label: `App: ${appId}`, scope: 'app', ctx: { appId } },
    ],
    [appId]
  );
  // Re-render every row on ANY committed mutation (not just effective-value changes) so source badges +
  // reset-enabled state stay fresh even when a change leaves a row's effective value unchanged or comes
  // from another row/window (settings-framework.md live propagation).
  const [, refreshAll] = useReducer((n: number) => n + 1, 0);
  useEffect(() => service.onChange(refreshAll), [service]);
  return (
    <div data-settings-dialog="">
      <Tabs
        items={tabs.map((tab) => {
          // Hidden declarations (e.g. the framework's theme.color/theme.density, surfaced by the theme
          // switcher instead) persist + cascade like any setting but are not shown as dialog rows.
          const decls = service.declarations(tab.scope).filter((d) => d.ui?.hidden !== true);
          // Group rows by ui.group in first-appearance order (ADR-0022 made grouping real: the
          // framework emits "Chrome"/"Dialogs" groups); ungrouped rows render first, unlabeled.
          const groups = new Map<string, typeof decls>();
          for (const decl of decls) {
            const group = decl.ui?.group ?? '';
            const list = groups.get(group);
            if (list) {
              list.push(decl);
            } else {
              groups.set(group, [decl]);
            }
          }
          const ordered = [...groups.entries()].sort((a, b) =>
            a[0] === '' ? -1 : b[0] === '' ? 1 : 0
          );
          return {
            key: tab.key,
            label: tab.label,
            children: (
              <div>
                {pinEditor?.(tab.scope)}
                {decls.length === 0 ? (
                  <Typography.Text type="secondary">
                    No configurable settings at this scope.
                  </Typography.Text>
                ) : (
                  <div>
                    {ordered.map(([group, members]) => (
                      <div key={group || '(ungrouped)'} data-settings-group={group}>
                        {group !== '' && (
                          <Typography.Title level={5} style={{ marginTop: 12 }}>
                            {group}
                          </Typography.Title>
                        )}
                        {members.map((decl) =>
                          decl.type === 'action' ? (
                            <ActionRow
                              key={decl.id}
                              decl={decl}
                              handler={actions?.[decl.id]}
                              pinning={pinning}
                              scope={tab.scope}
                            />
                          ) : (
                            <SettingRow
                              key={decl.id}
                              service={service}
                              decl={decl}
                              scope={tab.scope}
                              ctx={tab.ctx}
                              onAction={onAction}
                              pinning={pinning}
                            />
                          )
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            ),
          };
        })}
      />
    </div>
  );
}

export function SettingRow({
  service,
  decl,
  scope,
  ctx,
  onAction,
  pinning,
}: {
  service: SettingsService;
  decl: SettingDeclaration;
  scope: Scope;
  ctx: SettingsContext;
  onAction?: (action: string, detail: Record<string, unknown>) => void;
  pinning?: SettingsDialogProps['pinning'];
}): ReactElement {
  const accessor = useMemo(() => service.accessor(ctx), [service, ctx]);
  const value = useSetting<unknown>(accessor, decl.id);
  const [error, setError] = useState<string | null>(null);

  // Read fresh each render — the dialog-wide onChange subscription re-renders on every mutation, so these
  // (source badge, reset-enabled) stay correct even when an edit leaves this row's effective value unchanged.
  const { source } = service.effective(decl.id, ctx);
  const overridden = service.hasOverride(decl.id, scope, ctx);

  const run = (op: Promise<void>, audit: () => void): void => {
    setError(null);
    void op.then(audit, (err: unknown) => {
      setError(err instanceof Error ? err.message : 'failed to save setting');
    });
  };

  const commit = (next: unknown): void => {
    if (next === null || next === undefined) {
      run(accessor.reset(decl.id, scope), () =>
        onAction?.('setting.reset', { id: decl.id, scope })
      );
    } else {
      run(accessor.set(decl.id, next, scope), () =>
        onAction?.('setting.change', {
          id: decl.id,
          scope,
          value: decl.sensitive === true ? '[redacted]' : next,
        })
      );
    }
  };

  const resetInherited = (): void => {
    run(accessor.reset(decl.id, scope), () => onAction?.('setting.reset', { id: decl.id, scope }));
  };

  return (
    <div data-setting-row={decl.id} style={{ marginBottom: 12 }}>
      <Space style={{ width: '100%', justifyContent: 'space-between' }} align="start">
        <Space orientation="vertical" size={0}>
          <Typography.Text>{decl.title}</Typography.Text>
          {decl.ui?.help !== undefined ? (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {decl.ui.help}
            </Typography.Text>
          ) : null}
          <SourceTag source={source} scope={scope} />
        </Space>
        <Space>
          {renderWidget(decl, value, commit, (next) => accessor.validates(decl.id, next))}
          <Button size="small" disabled={!overridden} data-reset={decl.id} onClick={resetInherited}>
            Reset
          </Button>
          <PinToggle id={decl.id} scope={scope} pinning={pinning} />
        </Space>
      </Space>
      {error !== null ? (
        <Alert type="error" showIcon title={error} style={{ marginTop: 4 }} />
      ) : null}
    </div>
  );
}

/**
 * A framework `action` item's row (ADR-0023): a plain button invoking the host-supplied handler.
 * No value, no scope/source/reset — scope on an action declaration governs tab placement only.
 */
function ActionRow({
  decl,
  handler,
  pinning,
  scope,
}: {
  decl: SettingDeclaration;
  handler: (() => void) | undefined;
  pinning?: SettingsDialogProps['pinning'];
  scope: Scope;
}): ReactElement {
  if (handler === undefined) {
    console.warn(`[settings] action item "${decl.id}" has no registered handler`);
  }
  return (
    <div data-setting-row={decl.id} style={{ marginBottom: 12 }}>
      <Space style={{ width: '100%', justifyContent: 'space-between' }} align="start">
        <Space orientation="vertical" size={0}>
          <Typography.Text>{decl.title}</Typography.Text>
          {decl.ui?.help !== undefined ? (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {decl.ui.help}
            </Typography.Text>
          ) : null}
        </Space>
        <Space>
          <Button
            size="small"
            disabled={handler === undefined}
            data-action={decl.id}
            onClick={handler}
          >
            {decl.title}…
          </Button>
          <PinToggle id={decl.id} scope={scope} pinning={pinning} />
        </Space>
      </Space>
    </div>
  );
}

/**
 * The topbar pin affordance (ADR-0023 §4): renders only when the shell supplied `pinning` and
 * the item is pinnable; writes route through the shell's toggle (copy-on-write + prune policy).
 */
function PinToggle({
  id,
  scope,
  pinning,
}: {
  id: string;
  scope: Scope;
  pinning?: SettingsDialogProps['pinning'];
}): ReactElement | null {
  if (pinning === undefined || !pinning.pinnable(id)) {
    return null;
  }
  const pinned = pinning.isPinned(id, scope);
  return (
    <Button
      size="small"
      type={pinned ? 'primary' : 'default'}
      aria-pressed={pinned}
      aria-label={pinned ? 'Unpin from the top bar' : 'Pin to the top bar'}
      title={pinned ? 'Unpin from the top bar' : 'Pin to the top bar'}
      data-pin={id}
      onClick={() => {
        pinning.toggle(id, scope);
      }}
    >
      {pinned ? 'Unpin' : 'Pin'}
    </Button>
  );
}

/** The scope a setting's effective value comes from: this scope, an inherited broader one, or the default. */
function SourceTag({ source, scope }: { source: Scope | 'default'; scope: Scope }): ReactElement {
  if (source === scope) {
    return (
      <Tag color="blue" data-source={source}>
        set here
      </Tag>
    );
  }
  if (source === 'default') {
    return <Tag data-source="default">default</Tag>;
  }
  return <Tag data-source={source}>inherited from {source}</Tag>;
}
