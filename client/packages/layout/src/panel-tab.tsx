/**
 * The panel tab renderer (panel linking, ADR-0016): Dockview's default tab (title + close + drag,
 * unchanged) plus a per-panel **link control** — an accessible colored-channel picker. Choosing a
 * colour joins that link channel; choosing Unlinked leaves. Membership itself is owned by the host
 * (framework-owned panel state, persisted in the Workspace) and reached through {@link LinkControlContext}
 * so this package stays free of the connection/bus (doc 12) — the host wires the picker to `linkBus`.
 *
 * a11y (Q5): the control is a native `<select>` (keyboard + screen-reader native); colour is never the
 * only cue — a text label accompanies the swatch, and the select carries an `aria-label`.
 */
import { DockviewDefaultTab, type IDockviewPanelHeaderProps } from 'dockview';
import { createContext, useContext, useEffect, useState, type ReactElement } from 'react';

/** The unlinked sentinel channel (matches the bus's CHANNEL_NONE); the default for every panel. */
export const CHANNEL_NONE = 'none';

/** A selectable link channel: a stable id, a human label (a11y), and an identity colour (swatch). */
export interface ChannelOption {
  id: string;
  label: string;
  color: string;
}

/**
 * The framework default channel palette (ADR-0016: ~6 colours + Unlinked), overridable at app scope.
 * Colours are fixed channel *identities* (like Bloomberg A/B/C), not theme tokens.
 */
export const DEFAULT_CHANNELS: ChannelOption[] = [
  { id: CHANNEL_NONE, label: 'Unlinked', color: 'transparent' },
  { id: 'red', label: 'Red', color: '#e5484d' },
  { id: 'orange', label: 'Orange', color: '#f76b15' },
  { id: 'yellow', label: 'Yellow', color: '#ffc53d' },
  { id: 'green', label: 'Green', color: '#30a46c' },
  { id: 'blue', label: 'Blue', color: '#0091ff' },
  { id: 'purple', label: 'Purple', color: '#8e4ec6' },
];

/**
 * The host's link-membership accessor, provided to the tabs via context. The host (app-shell) implements
 * it over the connection's `linkBus` + the Workspace's framework-owned panel state; `@soliscode/layout`
 * only reads/writes through this interface, never the bus directly.
 */
export interface LinkMembership {
  /** The channel palette to offer in the picker (includes the Unlinked option). */
  readonly channels: ChannelOption[];
  /** The panel's current channel id ({@link CHANNEL_NONE} when unlinked). */
  get(panelId: string): string;
  /** Join the panel to a channel (or {@link CHANNEL_NONE} to unlink); persists + (un)joins the bus. */
  set(panelId: string, channel: string): void;
  /** Observe membership changes (e.g. on restore / cross-window). Returns an unsubscribe. */
  subscribe(cb: (panelId: string, channel: string) => void): () => void;
}

/** Provided by {@link LayoutHost} from its `linkMembership` prop; undefined ⇒ no link control rendered. */
export const LinkControlContext = createContext<LinkMembership | undefined>(undefined);

/**
 * The host's cross-window move surface (layout-manager.md §Cross-window move v1 + §Multi-window
 * v2 slice 3), provided to the tabs via context like {@link LinkControlContext} so this package
 * stays free of the connection/registry. undefined ⇒ no move control rendered.
 */
export interface MoveTargets {
  /** Live windows able to adopt a panel right now (registry-fed); may be empty. */
  targets(): { windowId: string; label: string }[];
  /** Observe target-set changes (windows opening/closing). Returns an unsubscribe. */
  subscribe(cb: () => void): () => void;
  /** Move to a NEW window. MUST run in the user's gesture (popup-safe `window.open`). */
  moveToNewWindow(panelId: string): void;
  /** Move to a live existing window (direct adoption over the host's point-to-point seam). */
  moveToWindow(panelId: string, targetWindowId: string): void;
}

export const MoveControlContext = createContext<MoveTargets | undefined>(undefined);

/** The colored-channel picker shown in a panel tab. */
function LinkControl({
  channels,
  channel,
  onChange,
}: {
  channels: ChannelOption[];
  channel: string;
  onChange: (channel: string) => void;
}): ReactElement {
  const current = channels.find((c) => c.id === channel) ?? channels[0];
  const stop = (e: { stopPropagation: () => void }): void => {
    e.stopPropagation(); // interactive chrome inside a draggable tab: don't start a tab drag
  };
  return (
    <span
      className="sc-link-control"
      style={{ display: 'inline-flex', alignItems: 'center', gap: '3px' }}
    >
      <span
        aria-hidden="true"
        className="sc-link-dot"
        style={{
          width: '8px',
          height: '8px',
          borderRadius: '50%',
          background: current?.color ?? 'transparent',
          border: '1px solid var(--sc-color-border, #d9d9d9)',
          flex: 'none',
        }}
      />
      <select
        className="sc-link-select"
        aria-label={`Link channel: ${current?.label ?? 'Unlinked'}`}
        value={channel}
        onChange={(e) => {
          onChange(e.target.value);
        }}
        // Interactive chrome inside a draggable tab: keep pointer events on the select from starting a
        // tab drag (the dropdown still opens — only propagation is stopped, not the default action).
        onPointerDown={stop}
        onMouseDown={stop}
        style={{
          font: 'inherit',
          fontSize: '11px',
          background: 'transparent',
          border: 'none',
          color: 'var(--sc-color-text-secondary, #555)',
          cursor: 'pointer',
        }}
      >
        {channels.map((c) => (
          <option key={c.id} value={c.id}>
            {c.label}
          </option>
        ))}
      </select>
    </span>
  );
}

/**
 * Dockview tab component: the default tab (title/close/drag) preceded by the link control when the host
 * provides a {@link LinkMembership}. Registered as `defaultTabComponent` on the dock tree.
 */
export function PanelTab(props: IDockviewPanelHeaderProps): ReactElement {
  const membership = useContext(LinkControlContext);
  const moveTargets = useContext(MoveControlContext);
  const panelId = props.api.id;
  // The live move-target list, kept current via the host's subscription (windows open/close).
  const [moveTargetOptions, setMoveTargetOptions] = useState<{ windowId: string; label: string }[]>(
    () => moveTargets?.targets() ?? []
  );
  useEffect(() => {
    if (!moveTargets) {
      return undefined;
    }
    return moveTargets.subscribe(() => {
      setMoveTargetOptions(moveTargets.targets());
    });
  }, [moveTargets]);
  const [channel, setChannel] = useState<string>(() => membership?.get(panelId) ?? CHANNEL_NONE);
  useEffect(() => {
    if (!membership) {
      return undefined;
    }
    // The useState initializer already read the current channel at mount (membership is seeded before
    // panels mount on restore); here we only track future changes (the picker / a restore / a move).
    return membership.subscribe((id, ch) => {
      if (id === panelId) {
        setChannel(ch);
      }
    });
  }, [membership, panelId]);

  return (
    <div className="sc-panel-tab" style={{ display: 'flex', alignItems: 'center', gap: '4px' }}>
      {membership ? (
        <LinkControl
          channels={membership.channels}
          channel={channel}
          onChange={(ch) => {
            membership.set(panelId, ch);
          }}
        />
      ) : null}
      {moveTargets ? (
        <select
          className="sc-move-window"
          aria-label="Move panel to window"
          title="Move to window"
          data-testid={`move-window-${panelId}`}
          value=""
          // Interactive chrome inside a draggable tab: don't start a tab drag (same as LinkControl).
          onPointerDown={(e) => {
            e.stopPropagation();
          }}
          onMouseDown={(e) => {
            e.stopPropagation();
          }}
          onChange={(e) => {
            // Runs in the user's gesture: the new-window path's window.open stays popup-safe.
            const value = e.target.value;
            if (value === 'new') {
              moveTargets.moveToNewWindow(panelId);
            } else if (value !== '') {
              moveTargets.moveToWindow(panelId, value);
            }
          }}
          style={{
            font: 'inherit',
            fontSize: '11px',
            background: 'transparent',
            border: 'none',
            color: 'var(--sc-color-text-secondary, #555)',
            cursor: 'pointer',
            width: '2.4em',
          }}
        >
          <option value="">↗</option>
          <option value="new">New window</option>
          {moveTargetOptions.map((target) => (
            <option key={target.windowId} value={target.windowId}>
              {target.label}
            </option>
          ))}
        </select>
      ) : null}
      <DockviewDefaultTab {...props} />
    </div>
  );
}
