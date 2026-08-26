/**
 * The per-container pin editor (ADR-0029 §6): one ordered list per toolbar container, holding two kinds
 * of entry — bare settings ids (ADR-0023) and `action:`-prefixed scope-qualified action ids.
 *
 * It is its own component rather than a settings row because ADR-0023 fences `SettingDeclaration`
 * `type: "action"` to framework-emitted items: modelling an app action as a setting purely to make it
 * renderable here would reintroduce the second action mechanism that fence exists to prevent.
 *
 * There is no cascade behaviour only the generic `SettingRow` gets right — it delegates all of that to
 * `SettingsService`, and the pin list already bypasses the generic widget path. But five NON-cascade
 * behaviours are attached to that row, and each is re-supplied here deliberately rather than lost:
 * the source badge, reset disabled unless this scope holds an override, inline surfacing of a rejected
 * persist, the parent's `service.onChange` subscription (which `SettingRow` documents as a host
 * contract), and the audit hook.
 */
import { Alert, Button, Space, Tag, Typography } from 'antd';
import { useReducer, useState, type ReactElement } from 'react';
import type { Scope, SettingDeclaration, SettingsService } from '@soliscode/settings';

import {
  ACTION_PIN_PREFIX,
  TOOLBAR_CONTAINERS,
  containerInScope,
  type ActionRegistry,
  type ToolbarContainer,
} from './interpreter.js';
import {
  effectivePins,
  movePin,
  PIN_SCOPES,
  pinsSettingId,
  resetPins,
  togglePin,
  type PinWriteContext,
} from './pin-policy.js';

const CONTAINER_TITLES: Record<ToolbarContainer, string> = {
  topbar: 'Top bar',
  'panel-header': 'Panel header',
  'view-toolbar': 'View toolbar',
};

/** A resolved entry: what to call it, and whether it still resolves at all. */
interface ResolvedEntry {
  id: string;
  label: string;
  missing: boolean;
}

/**
 * Resolve one entry through ITS OWN namespace. A bare id is a settings declaration; an `action:` id is
 * an exact scope-qualified lookup in the action registry — never a bare-name lookup, which could bind
 * the entry to a different action of the same name declared at a nearer scope.
 */
function resolveEntry(
  id: string,
  declarations: SettingDeclaration[],
  actions: ActionRegistry
): ResolvedEntry {
  if (id.startsWith(ACTION_PIN_PREFIX)) {
    const found = actions.getScoped(id.slice(ACTION_PIN_PREFIX.length));
    return {
      id,
      label: found?.action.label ?? found?.action.id ?? id,
      missing: found === undefined,
    };
  }
  const decl = declarations.find((d) => d.id === id);
  return { id, label: decl?.title ?? id, missing: decl === undefined };
}

export interface PinEditorProps {
  service: SettingsService;
  actions: ActionRegistry;
  appId: string;
  /** The Settings tab being edited — the scope every write here lands at. */
  scope: Scope;
  /** Audit hook, as the dialog's rows use — `setting.change` / `setting.reset`. */
  onAction?: (action: string, detail: Record<string, unknown>) => void;
  /**
   * Whether a BARE settings id is pinnable in the topbar — the shell's own `pinnable`, injected rather
   * than re-derived. A second copy here started out as "is it a declared setting", which is weaker than
   * the strip's rule (not hidden, compact-renderable, global-scoped) and so preserved on write exactly
   * the entries the strip then skips. Two implementations of one rule drift; this one has one.
   */
  settingPinnable: (id: string) => boolean;
}

/** Every container editable at `scope` (ADR-0029 §6 makes the two action-only lists app-scope only). */
export function PinEditor({
  service,
  actions,
  appId,
  scope,
  onAction,
  settingPinnable,
}: PinEditorProps): ReactElement | null {
  const containers = TOOLBAR_CONTAINERS.filter((c) => PIN_SCOPES[c].includes(scope));
  if (containers.length === 0) {
    return null;
  }
  return (
    <div data-pin-editor={scope}>
      {containers.map((container) => (
        <ContainerPins
          key={container}
          container={container}
          service={service}
          actions={actions}
          appId={appId}
          scope={scope}
          settingPinnable={settingPinnable}
          {...(onAction === undefined ? {} : { onAction })}
        />
      ))}
    </div>
  );
}

function ContainerPins({
  container,
  service,
  actions,
  appId,
  scope,
  onAction,
  settingPinnable,
}: PinEditorProps & { container: ToolbarContainer }): ReactElement {
  // The dialog subscribes to `service.onChange` for its rows; this component owns state the dialog
  // cannot see (which entry moved), so it re-renders itself on its own writes too.
  const [, refresh] = useReducer((n: number) => n + 1, 0);
  const [error, setError] = useState<string | null>(null);

  const accessor = service.accessor(scope === 'global' ? {} : { appId });
  const settingId = pinsSettingId(container);
  const declarations = service.declarations();
  const pins = effectivePins(service, accessor, container);

  /** Pinnable in THIS container anywhere in this app — instance-agnostic, as the write path requires. */
  const pinnableHere = (id: string): boolean => {
    if (!id.startsWith(ACTION_PIN_PREFIX)) {
      // Settings items are pinnable in the topbar only: that is the surface ADR-0023 built the compact
      // rendition for, so a bare id in another container's list is not renderable anywhere.
      return container === 'topbar' && settingPinnable(id);
    }
    const found = actions.getScoped(id.slice(ACTION_PIN_PREFIX.length));
    return (
      found !== undefined &&
      found.action.toolbars?.[container] !== undefined &&
      containerInScope(container, found.scope.kind)
    );
  };

  const ctx: PinWriteContext = {
    accessor,
    container,
    defaultList: pins,
    pinnableHere,
    frameworkIds: [],
  };

  // A rejected persist must be SEEN. The topbar's existing toggle discards its promise, which is
  // survivable for one click and is not a pattern to inherit into an editor that reorders a list.
  const run = (label: string, work: Promise<void>, detail: Record<string, unknown>): void => {
    work.then(
      () => {
        setError(null);
        onAction?.(label, { id: settingId, ...detail });
        refresh();
      },
      (reason: unknown) => {
        setError(reason instanceof Error ? reason.message : String(reason));
        refresh();
      }
    );
  };

  const source = service.effective(settingId, scope === 'global' ? {} : { appId }).source;
  const overridden = service.hasOverride(settingId, scope, scope === 'global' ? {} : { appId });
  const offered = actions
    .all()
    .filter(
      ({ scope: declaredAt, action }) =>
        action.scopedId !== undefined &&
        action.toolbars?.[container] !== undefined &&
        containerInScope(container, declaredAt.kind) &&
        !pins.includes(`${ACTION_PIN_PREFIX}${action.scopedId}`)
    );

  const entries = pins.map((id) => resolveEntry(id, declarations, actions));
  return (
    <div data-pin-container={container} style={{ marginBottom: 16 }}>
      <Space align="center">
        <Typography.Title level={5} style={{ margin: 0 }}>
          {CONTAINER_TITLES[container]} pins
        </Typography.Title>
        <Tag>{source === 'default' ? 'default' : `set at ${source}`}</Tag>
        <Button
          size="small"
          // Reset to INHERITED, not to the app default: clearing an App-scope override with a global
          // one present falls back to the user's GLOBAL list, and only then to the emitted default.
          // Disabled without an override so it cannot be pressed to no effect.
          disabled={!overridden}
          onClick={() => {
            run('setting.reset', resetPins(scope, ctx), {});
          }}
        >
          Reset to inherited
        </Button>
      </Space>
      {error !== null && <Alert type="error" showIcon title={error} style={{ marginTop: 8 }} />}
      <ol data-pin-list={container} style={{ margin: '8px 0', paddingLeft: 20 }}>
        {entries.map((entry, index) => (
          <li key={entry.id} data-pin-entry={entry.id}>
            <Space size="small">
              <span style={{ opacity: entry.missing ? 0.5 : 1 }}>
                {entry.label}
                {entry.missing && ' (not available here)'}
              </span>
              {/* Reordering is keyboard-operable: real buttons, not a drag handle. A drag-only
                  reorder is the "it renders" bar this ADR declines. */}
              <Button
                size="small"
                aria-label={`Move ${entry.label} up`}
                disabled={index === 0}
                onClick={() => {
                  run('setting.change', movePin(entry.id, -1, scope, ctx), { move: 'up' });
                }}
              >
                ↑
              </Button>
              <Button
                size="small"
                aria-label={`Move ${entry.label} down`}
                disabled={index === entries.length - 1}
                onClick={() => {
                  run('setting.change', movePin(entry.id, 1, scope, ctx), { move: 'down' });
                }}
              >
                ↓
              </Button>
              <Button
                size="small"
                aria-label={`Unpin ${entry.label}`}
                onClick={() => {
                  run('setting.change', togglePin(entry.id, scope, ctx), { pinned: false });
                }}
              >
                Unpin
              </Button>
            </Space>
          </li>
        ))}
      </ol>
      {offered.length > 0 && (
        <Space wrap size="small" data-pin-offered={container}>
          <Typography.Text type="secondary">Available:</Typography.Text>
          {offered.map(({ action }) => (
            <Button
              key={action.scopedId}
              size="small"
              onClick={() => {
                run(
                  'setting.change',
                  togglePin(`${ACTION_PIN_PREFIX}${String(action.scopedId)}`, scope, ctx),
                  { pinned: true }
                );
              }}
            >
              + {action.label}
            </Button>
          ))}
        </Space>
      )}
    </div>
  );
}
