/**
 * The panel tab renderer (direct panel links ADR-0031; tab anatomy #118): the link indicator, Dockview's
 * default tab body (title + drag; its close hidden), then the icon-only **pop-out button** and a
 * locally-rendered **close button** — pop-out sits immediately left of close. Pop-out moves the
 * panel to a NEW window in the user's gesture; moving to an EXISTING window is the cross-window
 * tab drag (#119 tracks the accessible non-drag surface). Link state is owned by the host
 * (framework-owned panel state, persisted in the Workspace) and reached through
 * {@link LinkIndicatorContext} so this package stays free of the connection/bus (doc 12).
 *
 * a11y (Q5): the link indicator is not interactive and carries no colour — it names what the panel
 * follows, in its accessible name as well as its tooltip, and is simply absent when the panel
 * follows nothing (the controls themselves live in the panel header as framework actions, where
 * they are keyboard reachable and pinnable). Every icon-only button carries a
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

/**
 * What a tab shows about a panel's links (ADR-0031).
 *
 * There is no palette any more, and therefore no colour: a link names the panel it comes FROM, so the
 * cue has to say *what* this panel follows rather than which group it belongs to. The host supplies
 * the source titles; this package renders them and never touches the bus (doc 12).
 */
export interface PanelLinkIndicator {
  /** Titles of the panels this one follows, in link order. Empty ⇒ no indicator is drawn. */
  sourcesOf(panelId: string): readonly string[];
  /** Observe link changes (a link, an unlink, a restore, a move). Returns an unsubscribe. */
  subscribe(cb: (panelId: string) => void): () => void;
}

/** Provided by {@link LayoutHost} from its `linkIndicator` prop; undefined ⇒ no indicator rendered. */
export const LinkIndicatorContext = createContext<PanelLinkIndicator | undefined>(undefined);

/**
 * The host's cross-window move surface (layout-manager.md §Cross-window move v1 + §Multi-window
 * v2 slice 3), provided to the tabs via context like {@link LinkIndicatorContext} so this package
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

/**
 * The link indicator: present when a panel follows something, absent when it does not.
 *
 * It replaces the coloured channel dot (#120), and the difference is not cosmetic. A colour was a
 * group IDENTITY the user had to decode — remember which panels wear red — whereas a direct link has
 * a subject, so the cue can simply name it. That also removes the colour-only-cue problem the dot
 * needed a glyph to work around: the affordance here is presence plus text.
 *
 * Deliberately NOT interactive. The controls live in the panel header as framework actions
 * (`chrome.link-panel` / `chrome.unlink-panel`), where they are keyboard reachable and pinnable; a
 * second interactive surface inside a draggable tab would be a third way to do the same thing.
 */
function LinkIndicator({ sources }: { sources: readonly string[] }): ReactElement | null {
  if (sources.length === 0) {
    return null;
  }
  const label = `Follows ${sources.join(', ')}`;
  return (
    <span
      className="sc-link-indicator"
      data-link-sources={String(sources.length)}
      title={label}
      // The title is a hover affordance and invisible to assistive tech, so the accessible name is
      // carried explicitly — the same pairing #160 landed for the settings rows.
      aria-label={label}
      role="img"
      style={{
        display: 'inline-flex',
        alignItems: 'center',
        justifyContent: 'center',
        width: '20px',
        height: '20px',
        flex: 'none',
        // Longhand, NOT the `font:` shorthand: the shorthand would reset the family that the
        // document root establishes (#225) back to the UA serif. The 700 is load-bearing — it is
        // what a careless split drops silently. `@soliscode/layout` has no dependency on
        // `@soliscode/theme`, so this inherits rather than reading the constant.
        fontWeight: 700,
        fontSize: '10px',
        lineHeight: 1,
        color: 'var(--sc-color-text-secondary, #8c8c8c)',
      }}
    >
      {/* U+1F517 is a colour emoji on some platforms; the chain-less glyph keeps it monochrome. */}
      <span aria-hidden="true">⚯</span>
      {sources.length > 1 ? (
        <span aria-hidden="true" style={{ marginLeft: '1px' }}>
          {sources.length}
        </span>
      ) : null}
    </span>
  );
}

/**
 * Dockview tab component: the default tab (title/close/drag) preceded by the link control when the host
 * provides a {@link PanelLinkIndicator}. Registered as `defaultTabComponent` on the dock tree.
 */
export function PanelTab(props: IDockviewPanelHeaderProps): ReactElement {
  const indicator = useContext(LinkIndicatorContext);
  const moveTargets = useContext(MoveControlContext);
  const panelId = props.api.id;
  const [sources, setSources] = useState<readonly string[]>(
    () => indicator?.sourcesOf(panelId) ?? []
  );
  useEffect(() => {
    if (!indicator) {
      return undefined;
    }
    // The initializer already read the current sources at mount (they are restored before panels
    // mount); this tracks later changes — a link, an unlink, a restore, a cross-window move.
    return indicator.subscribe((id) => {
      if (id === panelId) {
        setSources(indicator.sourcesOf(panelId));
      }
    });
  }, [indicator, panelId]);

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
      // The panel this tab stands for. `data-sc-panel` is on the panel's CONTENT container, which a
      // tab is not inside — so without this, pick mode (ADR-0031 slice 5) could not resolve a click
      // on a tab, and a tab is both the most natural "that one" gesture and the ONLY way to indicate
      // a panel that is a background tab of its group.
      data-sc-panel-tab={panelId}
      // height 100% so the row fills the density-sized strip (#134) — dockview's React adapter
      // wraps this in a `.dv-react-part` that carries an inline height:100%, so the percentage
      // chain resolves against `.dv-tab`'s stretched cross size. Gap follows density; the controls
      // themselves never do (compact removes whitespace, it does not zoom out).
      style={{
        display: 'flex',
        alignItems: 'center',
        height: '100%',
        gap: 'var(--sc-dock-tab-gap, 4px)',
      }}
      // Middle-click closes the panel — parity with dockview's default tab, whose own
      // middle-click path is disabled by `hideClose` (#118).
      onPointerUp={(e) => {
        if (e.button === 1) {
          props.api.close();
        }
      }}
    >
      <LinkIndicator sources={sources} />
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
