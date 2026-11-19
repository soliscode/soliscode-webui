/**
 * The per-panel host a view-mounter receives at mount time (doc 05). It carries the panel's persisted
 * view state synchronously — so a panel restores sort/filter/expansion BEFORE it opens its
 * subscription, not via a corrective update after — and a `setViewState` to persist changes, which the
 * shell debounces into a workspace autosave. It also carries the panel's {@link PanelSelection} — the
 * panel-linking contract (ADR-0016) a view uses to report user selection and receive link-origin
 * selection.
 */
import type { FormNotice } from '@soliscode/components';
import type { SettingsAccessor } from '@soliscode/settings';

import type { RefreshResult } from '@soliscode/connection';
import type { ViewModel } from './interpreter.js';
import type { KeptPort } from './link-coordinator.js';
import { createPanelLinkOverlay, type PanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection, type PanelSelection } from './panel-selection.js';

/** The result of asking a mounted view to re-adopt a changed definition in place (O8, ADR-0021). */
export type ViewAdoptResult = 'adopted' | 'needs-reload';

/**
 * What a view mounter returns: its disposer, plus an optional {@link MountedView.readopt} the shell
 * calls on an **additive** metadata update to adopt the new {@link ViewModel} into the already-mounted
 * view in place (O8) — a new column, chart series, or command parameter — without a remount. A view
 * that can't adopt a given change in place returns `'needs-reload'`, and the shell badges its panel.
 */
export interface MountedView {
  dispose: () => void;
  readopt?: (view: ViewModel) => ViewAdoptResult;
  /**
   * The panel was badged for reload: it keeps running this definition, which no longer matches the
   * current one (O8). A row-editing form then refuses to submit until reloaded (ADR-0055 D9).
   */
  stale?: () => void;
  /**
   * Re-read this view's data from its source, now (ADR-0035 slice 4d) — resolving when the answer
   * arrives, so the control that asked can stop on an event rather than a guess.
   *
   * The VIEW exposes it, not the shell, because the view already holds its subscription: handing sub
   * ids up to the shell would invent a second place that can get them wrong. Absent on a view with
   * nothing to re-read, which is how the framework action knows not to offer itself.
   */
  refresh?: () => Promise<RefreshResult>;
  /**
   * Open (and focus) this view's server-side search, now (#223).
   *
   * Exposed by the VIEW for the same reason as {@link refresh}: it owns the grid and the search state.
   * **Absent on a view that cannot search**, which is how the framework's Search control knows not to
   * offer itself — and unlike `view.refreshable`, that cannot be derived from the model: whether a
   * `searchable` column is TEXT needs the schema, which only arrives with SUBSCRIBED. So presence of
   * this function is the signal, and the control appears once the view knows it can answer. A beat
   * late is better than present-and-inert.
   */
  openSearch?: () => void;
  /**
   * Open this view's column chooser, now (#230).
   *
   * Exposed by the VIEW like {@link openSearch}, because the grid is the thing that has a column
   * model. Unlike `openSearch`, presence here is NOT the visibility signal: whether a view HAS
   * columns to choose is "is it a table", which the model answers (`viewIsTable`), so the control is
   * right from the first paint. Every table view registers this unconditionally — including one
   * whose columns are all hidden, which is precisely the state only this control can get out of.
   */
  openColumns?: () => void;
}

/** A view-mounter's handle to its panel's persisted state + selection + link overlay. */
export interface PanelHost {
  /** This panel's persisted view state, available synchronously at mount (undefined when none). */
  readonly initialViewState: unknown;
  /** Persist this panel's view state; the shell schedules a debounced workspace autosave. */
  setViewState(state: unknown): void;
  /** The panel's selection hub (panel linking, ADR-0016): report user selection / receive link selection. */
  readonly selection: PanelSelection;
  /** The panel's link-overlay sink (ADR-0016): receive non-persistent link filter overlays. */
  readonly link: PanelLinkOverlay;
  /**
   * Ask the shell to reload (remount → re-subscribe) this whole panel through its existing reload
   * machinery — the same path as the reload badge (O8) and a METADATA_UPDATE-driven reload, so a
   * self-requested reload dedupes with those to one remount. A mounted view calls this when its live
   * stream is torn down under it and only a fresh subscription recovers it — e.g. a terminal STALE
   * SUBSCRIBE_REJECT, the table's output schema changed (#45).
   */
  requestReload(): void;
  /**
   * Ask the shell to close this whole panel (a form's `onSuccess: close`, ADR-0055 D6). Absent where the
   * shell cannot close one (a test host); a form then keeps its values.
   */
  requestClose?(): void;
  /**
   * Raise a notification (a form's reject or timeout, ADR-0055 D8). Absent where there is no notification
   * panel (a test host).
   */
  notify?(notice: FormNotice): void;
  /**
   * This view's effective settings, bound to `{ appId, panelId, viewId }` (ADR-0028 §5).
   *
   * The seam a mounted view needs to consume a panel-scope setting — before it existed, the only
   * consumed panel setting was one the SHELL resolved for its own chrome, and a declaration a view
   * could not read was a control that appeared to work and changed nothing.
   *
   * The FULL leaf context, not just the panel: a host is built per view, so binding only the panel
   * would make `view` scope permanently unreachable from the one place that could consume it.
   *
   * Watches installed through this MUST be released in {@link MountedView.dispose} — the service
   * outlives every panel that subscribes to it.
   */
  readonly settings: SettingsAccessor;
  /**
   * Where this view's kept link values live (ADR-0050 D4): what a `keep` rule goes on showing when
   * the panel's links are cut. Framework state, not view state — the view never touches it; the shell
   * hands it to the view's link wiring. Absent where the shell keeps nothing (a test host).
   */
  readonly linkKept?: KeptPort;
}

/**
 * Build a {@link PanelHost} backed by the shell's view-state map: `initialViewState` reads the panel's
 * entry, `setViewState` writes it and notifies (the shell debounces the save), and a fresh
 * {@link PanelSelection} is created per panel. `reload` routes {@link PanelHost.requestReload} to the
 * shell's panel-reload machinery (the caller closes over the owning panel id).
 */
export function createPanelHost(
  viewKey: string,
  viewState: Map<string, unknown>,
  onChange: () => void,
  reload: () => void,
  /** This view's settings accessor, already bound to `{ appId, panelId, viewId }` (ADR-0028 §5). */
  settings: SettingsAccessor,
  /** This view's kept link values (ADR-0050 D4). */
  linkKept?: KeptPort,
  /** Closing the panel and raising a notification, for a form (ADR-0055 D6/D8). */
  forms?: { close: () => void; notify: (notice: FormNotice) => void }
): PanelHost {
  return {
    initialViewState: viewState.get(viewKey),
    setViewState(state: unknown): void {
      viewState.set(viewKey, state);
      onChange();
    },
    selection: createPanelSelection(),
    link: createPanelLinkOverlay(),
    settings,
    requestReload: reload,
    ...(linkKept !== undefined ? { linkKept } : {}),
    ...(forms === undefined ? {} : { requestClose: forms.close, notify: forms.notify }),
  };
}
