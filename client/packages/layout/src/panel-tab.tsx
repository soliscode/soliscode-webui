/**
 * The panel tab renderer (panel linking ADR-0016; tab anatomy #118): the link control, Dockview's
 * default tab body (title + drag; its close hidden), then the icon-only **pop-out button** and a
 * locally-rendered **close button** — pop-out sits immediately left of close. Pop-out moves the
 * panel to a NEW window in the user's gesture; moving to an EXISTING window is the cross-window
 * tab drag (#119 tracks the accessible non-drag surface). Link membership is owned by the host
 * (framework-owned panel state, persisted in the Workspace) and reached through
 * {@link LinkControlContext} so this package stays free of the connection/bus (doc 12).
 *
 * a11y (Q5): the link control is a native `<select>` (keyboard + screen-reader native); colour is
 * never the only cue — a text label accompanies the swatch, and every icon-only button carries a
 * title-qualified `aria-label` (a 6-tab strip must not read as six identical "Close" buttons; the
 * name captures the mount-time title — acceptable, titles are static today). Middle-click close is
 * reimplemented on the tab wrapper (dockview's own path is disabled by `hideClose`).
 *
 * Deliberate departure from dockview chrome (#118 review): dockview hover-reveals its close button
 * on inactive tabs; these buttons are ALWAYS visible (pop-out discoverability, and chart.spec's
 * teardown depends on always-visible closers) and have no hover feedback (inline styles).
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

  // Interactive chrome inside a draggable tab: preventDefault on pointerdown blocks the HTML5
  // drag source on .dv-tab (the dominant mouse path — dockview's own close-button treatment);
  // stopPropagation halts dockview-core's pointer listeners. The mousedown stop is belt-and-braces
  // for pointer-event-less paths.
  const chromeGuard = {
    onPointerDown: (e: { stopPropagation: () => void; preventDefault: () => void }): void => {
      e.stopPropagation();
      e.preventDefault();
    },
    onMouseDown: (e: { stopPropagation: () => void }): void => {
      e.stopPropagation();
    },
  };
  const buttonStyle = {
    display: 'inline-flex',
    alignItems: 'center',
    justifyContent: 'center',
    font: 'inherit',
    fontSize: '12px',
    lineHeight: 1,
    width: '20px',
    height: '20px',
    padding: 0,
    background: 'transparent',
    border: 'none',
    borderRadius: '2px',
    color: 'var(--sc-color-text-secondary, #555)',
    cursor: 'pointer',
    flex: 'none',
  } as const;

  return (
    <div
      className="sc-panel-tab"
      style={{ display: 'flex', alignItems: 'center', gap: '4px' }}
      // Middle-click closes the panel — parity with dockview's default tab, whose own
      // middle-click path is disabled by `hideClose` (#118).
      onPointerUp={(e) => {
        if (e.button === 1) {
          props.api.close();
        }
      }}
    >
      {membership ? (
        <LinkControl
          channels={membership.channels}
          channel={channel}
          onChange={(ch) => {
            membership.set(panelId, ch);
          }}
        />
      ) : null}
      <DockviewDefaultTab {...props} hideClose />
      {moveTargets ? (
        <button
          type="button"
          className="sc-popout-button"
          aria-label={`Open ${props.api.title ?? panelId} in new window`}
          title="Open in new window"
          data-testid={`popout-${panelId}`}
          {...chromeGuard}
          onClick={() => {
            // Runs in the user's gesture: the new-window path's window.open stays popup-safe.
            // Moving to an EXISTING window is the cross-window tab drag (#119 tracks the
            // accessible non-drag surface).
            moveTargets.moveToNewWindow(panelId);
          }}
          style={buttonStyle}
        >
          <span aria-hidden="true">↗</span>
        </button>
      ) : null}
      <button
        type="button"
        className="sc-tab-close"
        aria-label={`Close ${props.api.title ?? panelId}`}
        title="Close"
        data-testid={`close-${panelId}`}
        {...chromeGuard}
        onClick={() => {
          props.api.close();
        }}
        style={buttonStyle}
      >
        <span aria-hidden="true">✕</span>
      </button>
    </div>
  );
}
