/**
 * AppShell: the metadata-driven composition root (doc 05 §Metadata-driven app shell). Given the
 * interpreted {@link AppModel} and a {@link ConnectionClient}, it renders the chrome — the menu bar
 * and view catalog — and opens views as Dockview panels through the {@link LayoutController}. Each
 * table view's panel hosts a vanilla SolisGrid wired to a live subscription; the high-rate data plane
 * never flows through React (doc 05). Opening a view that is already open focuses its panel.
 */
import {
  LayoutHost,
  type LayoutController,
  type MountForContent,
  type OpenPanelSpec,
  type PanelVisibility,
} from '@soliscode/layout';
import {
  CommandForm,
  type RowActionColumn,
  LabeledAction,
  createAntdToastNotifier,
  createAudioContextPlayer,
  createNotificationRuntime,
  claimEscape,
  isSafeAssetRef,
  pushEscapeLayer,
  type BuiltinIcon,
  type LabelStyle,
  type NotificationRuntime,
  type SoundPlayer,
  type ToastNotifier,
  type ChoiceOption,
  type FormNotice,
} from '@soliscode/components';
import {
  createFrameScheduler,
  createTelemetryCollector,
  type ConnectionClient,
  type FrameScheduler,
  type PanelRow,
  type RefreshResult,
} from '@soliscode/connection';
import { CommandTracker } from '@soliscode/data';
import type { ExprContext } from '@soliscode/expr';

import { injectBaseStyles } from './base-styles.js';
import { createActionParamsLoader, type ActionParamsLoader } from './action-params-loader.js';
import { resolveConfirmMessage } from './confirm-message.js';
import { submitAndReport } from './submit-invoke.js';
import {
  resolveParamsDefaults,
  subjectOf,
  type ParamsInvocation,
  type ParamsSubject,
} from './params-invocation.js';
import {
  createConnectionSettingsStore,
  createConnectionThemeStore,
  SettingsDialog,
  SettingsService,
  ThemeEditor,
  useSetting,
  widgetSupportsCompact,
} from '@soliscode/settings';
import { ThemeEngine } from '@soliscode/theme';
import { Button, ConfigProvider } from 'antd';
import {
  useCallback,
  useEffect,
  useMemo,
  useReducer,
  useRef,
  useState,
  useSyncExternalStore,
  type ReactElement,
} from 'react';

import { deriveAntdTheme } from './antd-theme.js';
import { mountChartView } from './chart-view.js';
import { MenuBar } from './chrome.js';
import { CATALOG_DRAG_TYPE, CatalogDialog } from './catalog-dialog.js';
import { DialogHost, type DialogService, type DialogWindowOpener } from './dialog-host.js';
import {
  DIALOG_WINDOW_POLL_MS,
  dialogDirectiveHash,
  dialogWindowName,
  parseDialogWindowPayload,
  readDialogDirective,
} from './dialog-window.js';
import { DialogWindowShell } from './dialog-window-shell.js';
import { mountFormView } from './form-view.js';
import { mountRowEditForm } from './row-edit-form.js';
import {
  interpret,
  LINK_PANEL_FROM_LIST_ACTION,
  MOVE_TO_WINDOW_ACTION,
  panelCatalog,
  isPackViewType,
  panelSettingDefaults,
  panelViews,
  type ActionModel,
  type ActionTarget,
  type AppModel,
  type IntentContext,
  type LayoutNode,
  type PanelModel,
  type ViewModel,
  type DialogPresentation,
  FRAMEWORK_PINNABLE_IDS,
  RECORD_VIEW_TYPE,
  viewEmitsPanelEvents,
} from './interpreter.js';
import { moveTargetOptions, NEW_WINDOW_VALUE, windowLabelFor } from './move-window-options.js';
import { ensureInstanceId, ensureInstanceIds, NOTIFICATIONS_PANEL_ID } from './panel-instance.js';
import { createIntentResolver, type IntentHandler } from './intent-resolver.js';
import { IntentDisambiguationModal } from './intent-disambiguation.js';
import { classifyPanelChange, changedViewIds } from './model-diff.js';
import { mountNotificationPanel } from './notification-view.js';
import type { MountPortal } from './portal-mount.js';
import { createPortalRegistry, type PortalEntry } from './portal-registry.js';
import {
  createPanelHost,
  type MountedView,
  type PanelHost,
  type ViewAdoptResult,
} from './panel-host.js';
import { mountTableView, type TableEditingServices } from './table-view.js';
import {
  ADOPT_READY_GIVE_UP_MS,
  ADOPT_READY_INTERVAL_MS,
  MOVE_TIMEOUT_MS,
  parseMovePayload,
  readRestoreDirective,
  readWindowDirectives,
  restoreDirectiveHash,
  windowDirectivesHash,
  type MoveCapture,
} from './window-move.js';
import {
  PICK_HEARTBEAT_MS,
  PICK_OVERLAY_TTL_MS,
  parsePickPayload,
  pickOverlayDecision,
  pickTargetAt,
} from './link-pick.js';
import { parseRegistryPayload, WindowMirror, type WindowFragment } from './window-registry.js';
import {
  DRAG_HEARTBEAT_MS,
  DRAG_OVERLAY_TTL_MS,
  DROP_FALLBACK_MS,
  DROP_GRACE_MS,
  overlayDecision,
  parseDragPayload,
} from './window-drag.js';
import { acquireSaverRole, claimWindowIdentity } from './window-locks.js';
import { createViewSelectionRegistry, type ViewSelectionRegistry } from './selection-store.js';
import { createViewStateRegistry, type ViewStateRegistry } from './view-state-store.js';
import { ViewStateIndicator } from './view-state-indicator.js';
import { ActionToolbar, type ScopedAction } from './action-toolbar.js';
import { toolbarSlot } from './action-placement.js';
import { PanelHeaderBar } from './panel-header-bar.js';
import { RowActionMenu, showsInRowMenu } from './row-action-menu.js';
import {
  buildScopeContext,
  evaluateAction,
  selectionCount,
  selectionRows,
} from './action-context.js';
import { collectArrayBulkValues, invokeBulkPerRow } from './bulk-invoke.js';
import { readThemePreference, writeThemePreference } from './theme-preference-cache.js';
import { pinnableIn, readPins, togglePin } from './pin-policy.js';
import { PinEditor } from './pin-editor.js';
import { DropdownOptionsProvider, panelOfSurface } from './dropdown-options.js';
import { registerThemeWidgets, ThemeEngineContext } from './theme-widgets.js';
import { TopbarPins } from './topbar-pins.js';
import {
  createLinkCoordinator,
  wireViewLinking,
  type LinkCoordinator,
  type KeptPort,
} from './link-coordinator.js';
import { createKeptPort, declaredKeepOf } from './link-kept.js';

import { inertReasonFor, linkCandidates } from './link-candidates.js';
import { panelConsumeTypes, panelEmitTypes } from './panel-link-types.js';
import {
  EVENT_LOG_VIEW_TYPE,
  mountEventLogView,
  mountsEventLog,
  withEventLog,
} from './event-log-view.js';
import { mountRecordView } from './record-view.js';
import { mountScopedTableView } from './scoped-table-view.js';
import type { ViewScope } from './view-scope.js';
import {
  coalesceReconcile,
  createPanelLinks,
  LINK_CUT_TTL_MS,
  parseLinkCut,
  parseLinkRelink,
  type LinkCut,
  type PanelLinks,
} from './panel-links.js';
import { panelSignature, withPanelScope } from './panel-settings-store.js';
import { toggleAccessor } from './action-presentation.js';
import { rowInlineColumn } from './row-inline-actions.js';
import type { BoundToggleRuntime } from './action-control.js';
import { submitChoice } from './choice-invoke.js';
import { TogglePendingStore } from './toggle-pending.js';

import { hostedViewTypes } from './view-settings.js';
import {
  liveMountKey,
  mountKeyOf,
  pendingReloadOf,
  type PackCommandServices,
} from './pack-commands.js';
import { mountPackView, renderProblem } from './pack-view.js';
import { PortalOutlet } from './portal-boundary.js';
import { followPackSettings, startPackIndex, windowPacks, withPackSettings } from './packs.js';
import { withCorePanels } from './core-view-types.js';
import {
  MAIN_WINDOW_KEY,
  parseWorkspace,
  serializeWorkspace,
  type PanelFramework,
  type ParsedWorkspace,
  type WorkspaceWindow,
} from './workspace-document.js';

/** The builtin notification panel id (notification-center.md); not part of metadata. */
/** The one framework dialog every command parameter form is presented through (ADR-0029 §9). */
const PARAMS_DIALOG_ID = 'dialog.sc-command-params';
/**
 * The confirm gate (ADR-0029 §9b). Framework-owned, so it takes the reserved `dialog.sc-*` prefix —
 * but deliberately **not** in `KNOWN_DIALOGS`: it emits no presentation setting and gets no "present
 * as" switcher, because a blocking question in front of a command is not a surface the user chooses
 * how to see. An id the host has no `presentationOptions` entry for resolves to `floating` and renders
 * no switcher (one option), which is exactly the intent.
 */
const CONFIRM_DIALOG_ID = 'dialog.sc-confirm-action';
/** How many captured keys a form lists before it summarises instead. */
const SUBJECT_KEY_LIMIT = 3;

/**
 * What this form will act on, stated rather than implied (ADR-0029 §9).
 *
 * A form outlives its selection and its owner panel by design, so "the grid's current selection" is
 * exactly what it is NOT. Naming the captured rows is what keeps that from being a trap: without it a
 * user returning to a form left open has no way to tell what it is pointed at, and the submit button
 * looks the same either way.
 */
/**
 * The parameter form's body, and the thing that notices it went away.
 *
 * The dialog can be closed by paths that never reach the shell: the host's own chrome button, Esc, a
 * drawer's mask, or another dialog displacing its slot. Those hide the surface and unmount this
 * content, and without the cleanup below the shell would still hold the snapshot AND a live defaults
 * request — so a reply landing afterwards could reopen a dialog the user had just closed. Unmount is
 * the one signal every close path shares. (A "present as" switch does NOT unmount: the host keeps a
 * persistent element and re-parents it, which is what preserves a half-typed form across a switch.)
 */
function ParamsDialogBody({
  invocation,
  close,
  onClosed,
  notify,
}: {
  invocation: ParamsInvocation;
  close: () => void;
  onClosed: (token: number) => void;
  /** Where a reject or timeout is raised, including one for a command still in flight at close (ADR-0055 D8). */
  notify?: (notice: FormNotice) => void;
}): ReactElement {
  const token = invocation.token;
  useEffect(
    () => () => {
      onClosed(token);
    },
    [onClosed, token]
  );
  return (
    <>
      <InvocationSubject subject={invocation.subject} />
      <CommandForm
        command={invocation.command}
        tracker={invocation.tracker}
        initialValues={invocation.initialValues}
        onSuccess="close"
        onClose={close}
        {...(notify === undefined ? {} : { notify })}
      />
    </>
  );
}

/**
 * The confirm body: a question, and the two answers.
 *
 * Cancel is the default focus and the outside-click outcome. A confirm exists because the command is
 * worth pausing over, so the accidental answer must be the one that does nothing — and like the
 * parameter form, ANY close path (chrome button, Esc, mask) has to reach `onDismiss`, or the prompt
 * would linger in state and a later `open()` would show a question about an invocation that is gone.
 */
function ConfirmDialogBody({
  prompt,
  close,
  onDismiss,
}: {
  prompt: { message: string; run: () => void };
  close: () => void;
  onDismiss: () => void;
}): ReactElement {
  // ALWAYS clears on unmount, whichever way the dialog went away — the two buttons included. An
  // earlier version skipped the cleanup after a button decision, which left the prompt and its
  // captured closure sitting in shell state until something else happened to clear them.
  useEffect(() => onDismiss, [onDismiss]);
  // One shot: `close()` unmounts this body, so a second click cannot normally land — but the command
  // is the thing being confirmed, and "normally" is not the standard for how many times it is sent.
  const fired = useRef(false);
  return (
    <div className="sc-confirm-action">
      <p className="sc-confirm-action-message">{prompt.message}</p>
      <div className="sc-confirm-action-actions">
        <Button onClick={close}>Cancel</Button>
        <Button
          type="primary"
          data-confirm-action="run"
          onClick={() => {
            if (fired.current) {
              return;
            }
            fired.current = true;
            close();
            prompt.run();
          }}
        >
          Confirm
        </Button>
      </div>
    </div>
  );
}

function InvocationSubject({ subject }: { subject: ParamsSubject }): ReactElement | null {
  if (subject.count === 0) {
    return null; // a global or menu action acts on no selection; claiming one would be worse than silence
  }
  const listed = subject.keys.slice(0, SUBJECT_KEY_LIMIT);
  const text =
    subject.keys.length === 0
      ? `Acting on ${String(subject.count)} selected ${subject.count === 1 ? 'row' : 'rows'}`
      : `Acting on ${listed.join(', ')}${subject.keys.length > listed.length ? ` and ${String(subject.keys.length - listed.length)} more` : ''}`;
  return (
    <div className="sc-invocation-subject" data-subject-count={subject.count}>
      {text}
    </div>
  );
}
/** The framework-provided notification panel, surfaced in the catalog alongside metadata panels. The
 *  shell intercepts its id in openWith/resolveMount to mount the notification view, so the layout below
 *  is only a placeholder used for the catalog title. */
const NOTIFICATIONS_PANEL: PanelModel = {
  id: NOTIFICATIONS_PANEL_ID,
  title: 'Notifications',
  layout: {
    kind: 'view',
    view: { id: 'view0', type: 'table', title: 'Notifications', columns: [], defaultSort: [] },
  },
  requiredRoles: [],
  intents: [],
};

/** The intent disambiguation picker's state (#69): the raised intent, its candidate handler panels, and the
 *  safe audit summary computed at raise time (never the full context payload). */
interface IntentModalState {
  intent: string;
  handlers: IntentHandler[];
  audit: { intent: string; contextType?: string; candidateCount: number };
}

export interface AppShellProps {
  model: AppModel;
  connection: ConnectionClient;
  /** Test seam: override the toast/sound backends. Production uses AntD + Web Audio. */
  notificationBackends?: { notifier: ToastNotifier; player: SoundPlayer };
  // The first-run panels and links and the event log were props here (defaultPanels, defaultLinks,
  // builtinEventLog). Since 1.24 they are the APPLICATION's metadata (`defaultWorkspace`,
  // `chrome.eventLog`; ADR-0049, #282): a served app needs no client code for them.
  /**
   * Where this window reads the installed panel packs (ADR-0045 D10, #275): `/packs/index.json` on the
   * page's own origin by default. `false` for an embedding with no `/packs` route: pack panels then say
   * the index is unavailable (no pack is compiled in, ADR-0046), and core panels render as always.
   */
  packIndex?: string | false;
}

/** The window's pack registry with the declared core types answered first (ADR-0052 D4). */
const corePanelRegistry = withCorePanels(windowPacks);

/**
 * True when a panel's layout tree contains a `chart` view. Such panels open keep-alive (stay mounted
 * while hidden) so the chart pauses painting instead of being torn down + re-subscribed on every tab
 * switch (charts.md visibility gating); grid/form panels keep the default unmount-on-hide.
 */
function panelHasChart(panel: PanelModel): boolean {
  const has = (node: LayoutNode): boolean =>
    node.kind === 'view'
      ? // A pack view keeps its history buffers the same way a chart does (#273).
        node.view.type === 'chart' ||
        isPackViewType(node.view.type) ||
        node.view.coreDeclared === true
      : node.children.some((child) => has(child.node));
  return has(panel.layout);
}

/** A framework entry without its link edges — used when the last one is pruned away. */
function omitSources(entry: PanelFramework): PanelFramework {
  const rest = { ...entry };
  delete rest.linkSources;
  return rest;
}

/**
 * The pickable surfaces of one kind, as rectangles the user can actually see (ADR-0031 slice 5).
 *
 * This is the whole correctness of the hit test, not a tidy-up, and it has two halves.
 *
 * **Hidden.** A linking panel is keep-mounted (`renderer: 'always'`), and dockview hides a
 * background one with `visibility: hidden` — which PRESERVES its layout box. So a hidden panel's
 * rect equals the rect of the panel in front of it, geometry cannot separate them, and the tie falls
 * to DOM order: panel OPEN order, unrelated to what is on screen. Without this filter, clicking the
 * middle of the panel you can see silently links the one behind it.
 *
 * `getComputedStyle(...).visibility` rather than `Element.checkVisibility`: the property is set on an
 * ANCESTOR and `visibility` inherits, so the computed value answers correctly — and unlike
 * `checkVisibility`, which shipped in Safari 17.4, it exists at this project's documented floor of
 * Safari 16.4 (doc 01 A4). There it would not degrade, it would THROW inside the click handler, and
 * every click in pick mode would do nothing.
 *
 * **Clipped.** `visibility` says nothing about a tab scrolled out of an overflowing strip: dockview's
 * overflow control adds a dropdown but leaves the tabs in the strip, clipped by
 * `.dv-tabs-container`'s `overflow`, still `visible` and still reporting their full off-strip rect.
 * Beside another group in a horizontal split, those rects land on the NEIGHBOUR's tab band and are
 * small enough to win the smallest-area rule — the same silently-wrong-link failure, one step
 * narrower. So every rect is intersected with its clipping ancestor, and an empty intersection is
 * not a candidate.
 */
function pickCandidates(
  selector: string,
  key: 'scPanel' | 'scPanelTab'
): { panelId: string; rect: { left: number; top: number; right: number; bottom: number } }[] {
  const out: {
    panelId: string;
    rect: { left: number; top: number; right: number; bottom: number };
  }[] = [];
  for (const element of document.querySelectorAll<HTMLElement>(selector)) {
    if (getComputedStyle(element).visibility !== 'visible') {
      continue;
    }
    const box = element.getBoundingClientRect();
    const clip = element.closest('.dv-tabs-container')?.getBoundingClientRect();
    const rect =
      clip === undefined
        ? box
        : {
            left: Math.max(box.left, clip.left),
            top: Math.max(box.top, clip.top),
            right: Math.min(box.right, clip.right),
            bottom: Math.min(box.bottom, clip.bottom),
          };
    if (rect.right <= rect.left || rect.bottom <= rect.top) {
      continue; // clipped away entirely — on screen in the DOM, not on screen to the user
    }
    out.push({ panelId: element.dataset[key] ?? '', rect });
  }
  return out;
}

/** One shared empty set, so "this panel is not in the model" allocates nothing per candidate row. */
const EMPTY_TYPES: ReadonlySet<string> = new Set<string>();

/**
 * True when a panel's layout tree contains a view with panel-linking. Such panels open keep-alive: a
 * linked panel must stay mounted while hidden so it can still **consume** context its source
 * broadcasts (and keep its bus membership) — otherwise the link would break whenever the panel isn't
 * the active tab. Conservative on purpose: an emit-only panel doesn't strictly need it (a hidden
 * panel can't be clicked), but keep-mounting any linkable panel is the simple, safe direction.
 */
function panelHasLinking(panel: PanelModel): boolean {
  const has = (node: LayoutNode): boolean =>
    node.kind === 'view'
      ? // A builtin CONSUMING view counts, and must: the event log is the one panel whose whole job
        // is to keep recording while it is not the panel you are looking at (ADR-0032 §5). It
        // declares no `linking` block, so reading only that would un-keep-mount exactly the panel
        // that needs it most.
        node.view.linking !== undefined || node.view.type === EVENT_LOG_VIEW_TYPE
      : node.children.some((child) => has(child.node));
  return has(panel.layout);
}

/** A per-panel reload badge the shell shows/hides (O8): the breaking-change affordance in panel chrome. */
interface BadgeControl {
  show: () => void;
  hide: () => void;
}

/**
 * Live re-adoption wiring (O8, ADR-0021) the shell threads into each mounted panel: mounted views
 * register a readopt keyed by `${panelId}/${viewId}`; each panel registers its reload
 * {@link BadgeControl}; and `onReload` closes + reopens a panel on the current definition.
 */
interface LiveAdopt {
  registerView: (viewKey: string, readopt: (view: ViewModel) => ViewAdoptResult) => () => void;
  /**
   * A mounted view's `refresh()`, keyed the same way (ADR-0035 slice 4d).
   *
   * The framework action dispatches through this rather than learning a `sub_id`: the view already
   * holds its subscription, and lifting ids into the shell would invent a second place that can get
   * them wrong. A view that registers none simply cannot be refreshed.
   */
  registerRefresh: (viewKey: string, refresh: () => Promise<RefreshResult>) => () => void;
  /**
   * Each mounted table view's `openSearch()`, for DISPATCH only (#223).
   *
   * Unlike {@link registerRefresh}, presence here is NOT what makes the control visible: visibility is
   * model-derived (`viewIsSearchable`) so the button is right from the first paint, and every table
   * view registers unconditionally. A view whose search turns out to be unrunnable says so itself.
   */
  registerSearch: (viewKey: string, openSearch: () => void) => () => void;
  /**
   * Each mounted table view's `openColumns()`, for DISPATCH only (#230).
   *
   * Like {@link registerSearch} this is not a visibility signal — `viewIsTable` answers that from the
   * model — so a registration never repaints a toolbar.
   */
  registerColumns: (viewKey: string, openColumns: () => void) => () => void;
  registerBadge: (panelId: string, badge: BadgeControl) => () => void;
  onReload: (panelId: string) => void;
}

/** Builds the panel's reload badge (O8): a hidden banner atop the panel content, shown on a breaking
 *  metadata change, whose Reload button reopens the panel on the current definition. */
function createReloadBadge(
  panelId: string,
  onReload: (panelId: string) => void
): {
  element: HTMLElement;
  control: BadgeControl;
} {
  const banner = document.createElement('div');
  banner.className = 'sc-panel-reload';
  banner.setAttribute('role', 'status');
  banner.style.cssText =
    'display:none;flex:none;align-items:center;justify-content:space-between;gap:8px;padding:4px 8px;' +
    'background:var(--sc-color-bg-elevated, #fff7e6);color:var(--sc-color-text, #613400);' +
    // font-size, not the `font:` shorthand: the shorthand resets font-family, and the family is
    // established once on the document root (#225).
    'border-bottom:1px solid var(--sc-color-warning, #ffd591);font-size:12px';
  const label = document.createElement('span');
  label.textContent = 'This panel’s definition changed.';
  const button = document.createElement('button');
  button.type = 'button';
  button.className = 'sc-panel-reload-button';
  button.textContent = 'Reload';
  button.style.cssText = 'cursor:pointer';
  button.addEventListener('click', () => {
    onReload(panelId);
  });
  banner.append(label, button);
  return {
    element: banner,
    control: {
      show: () => {
        banner.style.display = 'flex';
      },
      hide: () => {
        banner.style.display = 'none';
      },
    },
  };
}

/**
 * The live-model seam a view caption needs (#131): the leaf's CURRENT declared title, and a
 * registration on the shell's chrome-repaint set (the one the view toolbar beside it already uses,
 * fired on every model change). Deliberately NOT the `readopt` registry — that map is keyed per
 * leaf and overwrites by key, so registering here would replace the view's own readopt.
 */
interface CaptionSeam {
  /**
   * The leaf's CURRENT declared title, `undefined` when it declares none — and `null` when the
   * panel/view is absent from the live model (a breaking update the panel has not reloaded for),
   * where the caption HOLDS its last painted name: stripping the label off a still-running region
   * would leave it anonymous exactly when the user most needs it named.
   */
  titleOf: (panelId: string, viewId: string) => string | undefined | null;
  onModelChange: (repaint: () => void) => () => void;
}

/**
 * The one source of a region's name (#132, layout-manager.md §PanelHostProps): built once per leaf
 * and read by BOTH the framework caption and any view that draws the name itself, so the two
 * renderings cannot drift. `get()` is the RESOLVED name — multi-view-only, declared-only and
 * hold-last already applied — never a raw title lookup. `claim()` is taken by a view that is
 * ACTUALLY drawing the name; the caption hides only while a claim is held, so an errored or
 * placeholder view gets the visible band back instead of leaving its region anonymous.
 */
interface RegionLabelAccessor {
  get(): string | undefined;
  onChange(repaint: () => void): () => void;
  claim(): () => void;
}

/** Builds one leaf's accessor over the shell seam; `captioned` is "this panel shows >1 view". */
function createRegionLabel(
  panelId: string,
  viewId: string,
  captioned: boolean,
  seam: CaptionSeam
): RegionLabelAccessor & { readonly claimed: boolean } {
  let held: string | undefined;
  let claims = 0;
  const listeners = new Set<() => void>();
  const notify = (): void => {
    for (const listener of listeners) {
      listener();
    }
  };
  return {
    get: () => {
      if (!captioned) {
        return undefined; // a single-view panel is named by its tab (T15)
      }
      const current = seam.titleOf(panelId, viewId);
      if (current !== null) {
        held = current;
      }
      return held;
    },
    onChange: (repaint) => {
      listeners.add(repaint);
      const offModel = seam.onModelChange(repaint);
      return () => {
        listeners.delete(repaint);
        offModel();
      };
    },
    claim: () => {
      claims += 1;
      notify(); // the caption re-evaluates hidden mode off its existing subscription
      return () => {
        claims -= 1;
        notify();
      };
    },
    // Read by the caption only; not part of the view-facing contract.
    get claimed(): boolean {
      return claims > 0;
    },
  };
}

/** Leaf count of a layout subtree — the caption predicate is "this panel shows more than one view". */
/** The first leaf view in document order — with `countLeaves === 1`, the panel's only view. */
function firstLeafView(node: LayoutNode): ViewModel | undefined {
  if (node.kind === 'view') {
    return node.view;
  }
  for (const child of node.children) {
    const leaf = firstLeafView(child.node);
    if (leaf !== undefined) {
      return leaf;
    }
  }
  return undefined;
}

function countLeaves(node: LayoutNode): number {
  if (node.kind === 'view') {
    return 1;
  }
  let total = 0;
  for (const child of node.children) {
    total += countLeaves(child.node);
  }
  return total;
}

// Accessible-name-only (#132): out of flow so the leaf's flex column gets the full region, still
// in the accessibility tree (unlike display:none / visibility:hidden) so the region keeps its name.
const CAPTION_HIDDEN_STYLE =
  'position:absolute;width:1px;height:1px;margin:-1px;padding:0;' +
  'overflow:hidden;clip-path:inset(50%);white-space:nowrap';

// Token-driven with literal fallbacks, like the reload badge beside it: an unset --sc-pad would
// make the whole `padding` shorthand invalid-at-computed-value-time, not just one side.
const CAPTION_STYLE =
  'flex:none;padding:calc(var(--sc-pad, 8px) / 2) var(--sc-pad, 8px);' +
  'font-size:var(--sc-font-size, 13px);color:var(--sc-color-text-secondary, #595959);' +
  'border-bottom:1px solid var(--sc-color-border, #d9d9d9);' +
  'white-space:nowrap;overflow:hidden;text-overflow:ellipsis';

/**
 * Caption one leaf of a MULTI-view panel with its declared title (#131, layout-and-windowing
 * T15–T19): the band is the leaf's first child, above the view toolbar `mountViewContent` adds, so
 * the content box simply shrinks by its height and every `.sc-panel-view`-scoped selector, chart
 * `clientWidth` read and resize path is untouched. A leaf with no declared title gets no band (the
 * view id is never UI text). The caption also NAMES the region for assistive tech, and repaints on
 * a live metadata change — including its own presence, when a title is added or removed.
 */
function mountViewCaption(
  viewEl: HTMLElement,
  panelId: string,
  viewId: string,
  label: RegionLabelAccessor & { readonly claimed: boolean }
): () => void {
  const captionId = `sc-view-caption:${panelId}/${viewId}`;
  let band: HTMLElement | undefined;
  const unlabel = (): void => {
    viewEl.removeAttribute('role');
    viewEl.removeAttribute('aria-labelledby');
  };
  const apply = (): void => {
    const title = label.get();
    if (title === undefined) {
      band?.remove();
      band = undefined;
      unlabel();
      return;
    }
    if (!band) {
      band = document.createElement('div');
      band.className = 'sc-view-caption';
      band.id = captionId;
      band.style.cssText = CAPTION_STYLE;
      // FIRST child: the toolbar host and content host are appended after this by mountViewContent,
      // giving the fixed caption → toolbar → content order.
      viewEl.prepend(band);
      viewEl.setAttribute('role', 'group');
      viewEl.setAttribute('aria-labelledby', captionId);
    }
    band.textContent = title;
    // The band never grows: a long name ellipsizes, and the full string stays readable on hover.
    band.title = title;
    // Hidden mode (#132): while a view is DRAWING this name itself (a gauge on its dial face), the
    // band keeps its text and ARIA wiring but takes no space — clipped, never `display:none`,
    // which would drop it from the accessibility tree and undo #131's region naming.
    band.style.cssText = label.claimed ? CAPTION_HIDDEN_STYLE : CAPTION_STYLE;
  };
  apply();
  const off = label.onChange(apply);
  return () => {
    off();
    band?.remove();
    // Leave no aria-labelledby pointing at an id that no longer exists, for anyone reusing the element.
    unlabel();
  };
}

/**
 * The view id inside a `${panelId}/${viewId}` view key (the key `mountPanel` builds per leaf), for
 * binding that leaf's settings accessor to the full context (ADR-0028 §5).
 *
 * Sliced by the KNOWN panel id rather than split on the first `/`: were a panel id ever to contain a
 * separator, splitting would hand `view` scope a truncated id that still looked plausible, and a
 * settings key that is quietly wrong is worse than one that is absent.
 */
/** A pack view's command services (ADR-0048), over the shell's live accessors. */
function packCommandServices(editing: TableEditingServices, viewKey: string): PackCommandServices {
  return {
    getCommand: (id) => editing.getCommand(id),
    getTracker: () => editing.getTracker(),
    raiseNotification: (n) => {
      editing.raiseNotification(n);
    },
    liveMountKey: () => editing.liveMountKey?.(viewKey),
    // No live badge set to consult: fail closed (stale) rather than send blind.
    pendingReload: () =>
      editing.pendingReload === undefined ? true : editing.pendingReload(viewKey),
  };
}

function viewIdOf(viewKey: string, panelId: string): string | undefined {
  const prefix = `${panelId}/`;
  return viewKey.startsWith(prefix) ? viewKey.slice(prefix.length) : undefined;
}

/**
 * Mount a panel into its (Dockview) container: render its app-fixed layout tree as a non-interactive
 * nested flex split, mounting each leaf VIEW's content (the user docks panels but can't rearrange views
 * within one). Returns a disposer over every mounted view.
 */
function mountPanel(
  container: HTMLElement,
  panel: PanelModel,
  connection: ConnectionClient,
  tracker: CommandTracker | null,
  makeHost: (viewKey: string) => PanelHost,
  editing: TableEditingServices,
  theme: ThemeEngine,
  frames: FrameScheduler,
  panelLinks: PanelLinks,
  mountPortal: MountPortal,
  liveAdopt?: LiveAdopt,
  visibility?: PanelVisibility,
  selectionRegistry?: ViewSelectionRegistry,
  /** Per-view subscription state (ADR-0035 §4): the view writes, the view toolbar renders. */
  viewStateRegistry?: ViewStateRegistry,
  mountPanelHeader?: (
    panel: PanelModel,
    host: HTMLElement,
    /** The folded view-toolbar slot for a one-view panel (#158); absent for a multi-view one. */
    foldedToolbarHost?: HTMLElement
  ) => { dispose: () => void },
  mountViewToolbar?: (
    viewKey: string,
    view: ViewModel,
    host: HTMLElement,
    /** True when the host is the panel header's folded slot (#158): render without own chrome. */
    folded?: boolean
  ) => { dispose: () => void },
  openRowMenu?: (
    viewKey: string,
    view: ViewModel,
    rowKey: string,
    row: PanelRow | undefined,
    clientX: number,
    clientY: number
  ) => void,
  captionSeam?: CaptionSeam,
  /** Inline row affordances (ADR-0029 §2 amendment); forwarded to each table leaf. */
  rowInline?: (viewKey: string, view: ViewModel) => RowActionColumn | undefined,
  /**
   * A view's scoped actions (#158), for deciding whether a one-view panel has a toolbar worth
   * folding. A factory for the same reason `rowInline` is one: this function has no action registry.
   */
  viewToolbarActions?: (panelId: string, viewId: string) => ScopedAction[],
  /** Panel id → title, forwarded to a builtin view that names other panels (the event log). */
  panelTitleOf?: (panelId: string) => string | undefined
): () => void {
  const disposers: Array<() => void> = [];
  // Captions name the REGIONS of a multi-view panel; a single-view panel is named by its tab (T15).
  const captioned = countLeaves(panel.layout) > 1;
  // One link coordinator per panel (ADR-0016): owns the panel's single linkBus.onContext registration
  // and fans context to each view's consume reaction; emit is gated on the panel's channel membership.
  const coordinator = createLinkCoordinator(connection, panel.id, panelLinks);
  const render = (node: LayoutNode, parent: HTMLElement, foldedHost?: HTMLElement): void => {
    if (node.kind === 'split') {
      const split = document.createElement('div');
      split.className = 'sc-panel-split';
      split.style.cssText = `display:flex;flex-direction:${node.direction};flex:1 1 0;min-width:0;min-height:0`;
      for (const child of node.children) {
        const cell = document.createElement('div');
        cell.style.cssText = `flex:${String(child.size)} 1 0;min-width:0;min-height:0;display:flex;flex-direction:column`;
        split.appendChild(cell);
        render(child.node, cell, foldedHost);
      }
      parent.appendChild(split);
      return;
    }
    const viewEl = document.createElement('div');
    viewEl.className = 'sc-panel-view';
    viewEl.dataset['view'] = node.view.id;
    viewEl.style.cssText = 'flex:1 1 0;min-width:0;min-height:0;position:relative;overflow:hidden';
    parent.appendChild(viewEl);
    // ONE accessor per leaf, shared by the caption and by any view that draws the name itself, so
    // the band and the drawn label can never disagree (#132).
    const regionLabel = captionSeam
      ? createRegionLabel(panel.id, node.view.id, captioned, captionSeam)
      : undefined;
    if (regionLabel) {
      disposers.push(mountViewCaption(viewEl, panel.id, node.view.id, regionLabel));
    }
    disposers.push(
      mountViewContent(
        viewEl,
        `${panel.id}/${node.view.id}`,
        node.view,
        connection,
        tracker,
        makeHost,
        editing,
        theme,
        frames,
        coordinator,
        mountPortal,
        liveAdopt?.registerView,
        liveAdopt?.registerRefresh,
        liveAdopt?.registerSearch,
        liveAdopt?.registerColumns,
        visibility,
        selectionRegistry,
        viewStateRegistry,
        mountViewToolbar,
        openRowMenu,
        regionLabel,
        rowInline,
        foldedHost,
        panelTitleOf,
        staleHooks
      )
    );
  };
  container.style.cssText = 'display:flex;flex-direction:column;height:100%';
  // Identify the panel's content by id (panel-scoped selectors for tests + debugging; panel linking).
  container.dataset['scPanel'] = panel.id;
  // Reload badge (O8): a hidden banner atop the panel content, appended BEFORE the layout so it sits at
  // the top; the shell shows it when a breaking metadata change means this panel keeps running on its
  // prior definition until reloaded (dynamic-loading.md).
  let unregisterBadge: (() => void) | undefined;
  // Each mounted view's `stale` hook: a badged panel tells its views it runs an old definition (D9).
  const staleHooks = new Set<() => void>();
  // `registerBadge` can show the badge at once (a removed panel remounted from its fallback definition),
  // before any view has mounted and registered a hook: remembered, and replayed once the views are up.
  const badgeState = { shown: false };
  if (liveAdopt) {
    const badge = createReloadBadge(panel.id, liveAdopt.onReload);
    container.appendChild(badge.element);
    unregisterBadge = liveAdopt.registerBadge(panel.id, {
      show: () => {
        badgeState.shown = true;
        badge.control.show();
        for (const hook of staleHooks) {
          hook();
        }
      },
      hide: badge.control.hide,
    });
  }
  // The panel-header surface (ADR-0019 Phase B, B3c): its own host above the panel's view layout, so the
  // strip and the layout never fight for one container. Appended AFTER the reload badge (the badge stays
  // the topmost banner) and before the layout renders. The host stays empty until visible actions render.
  const headerHost = document.createElement('div');
  headerHost.style.flex = 'none';
  container.appendChild(headerHost);
  // A ONE-VIEW panel folds its view toolbar into the panel header (#158): the header renders this
  // host in its own row and the view mounts its toolbar into it, instead of the view creating a
  // second strip below. One element, passed to both — so there is exactly one toolbar DOM node and
  // no question of which surface "owns" it.
  //
  // A multi-view panel gets none: those actions act on a specific view, and a panel-level bar cannot
  // say which. `undefined` therefore means "keep your own strip", which is the pre-#158 behaviour.
  // A one-view panel folds ONLY IF that view actually has toolbar-slot actions. Creating the host
  // unconditionally made its presence mean "there is content", and a single-view panel with no view
  // actions, no panel actions and no visible settings then rendered an empty padded row with a
  // border — folding a strip that was never going to draw anything.
  //
  // `toolbarSlot` is the SAME predicate `ActionToolbar` splits on, deliberately: a second reading of
  // "does this action reach a toolbar" is how the header and the toolbar would come to disagree.
  // It is a STATIC check — guards are not evaluated here — so a view whose actions are all currently
  // hidden still gets a row. That is the narrower and more defensible residue: the surface exists,
  // its actions are conditionally hidden, and evaluating guards here would need the selection this
  // function has no access to.
  const soleView = countLeaves(panel.layout) === 1 ? firstLeafView(panel.layout) : undefined;
  const foldable =
    soleView !== undefined &&
    (viewToolbarActions?.(panel.id, soleView.id) ?? []).some(
      (scoped) => toolbarSlot(scoped, 'view') !== 'hidden'
    );
  const folded = foldable ? document.createElement('div') : undefined;
  const header = mountPanelHeader?.(panel, headerHost, folded);
  render(panel.layout, container, folded);
  if (badgeState.shown) {
    for (const hook of staleHooks) {
      hook();
    }
  }
  return () => {
    unregisterBadge?.();
    for (const dispose of disposers) {
      dispose();
    }
    header?.dispose();
    coordinator.dispose();
    container.replaceChildren();
  };
}

/** Mount one view's content (table/form/chart/…) into a leaf container; returns its disposer. */
function mountViewContent(
  container: HTMLElement,
  viewKey: string,
  view: ViewModel,
  connection: ConnectionClient,
  tracker: CommandTracker | null,
  makeHost: (viewKey: string) => PanelHost,
  editing: TableEditingServices,
  theme: ThemeEngine,
  frames: FrameScheduler,
  coordinator: LinkCoordinator,
  mountPortal: MountPortal,
  registerView?: LiveAdopt['registerView'],
  registerRefresh?: LiveAdopt['registerRefresh'],
  registerSearch?: LiveAdopt['registerSearch'],
  registerColumns?: LiveAdopt['registerColumns'],
  visibility?: PanelVisibility,
  selectionRegistry?: ViewSelectionRegistry,
  /** Per-view subscription state (ADR-0035 §4): the view writes, the view toolbar renders. */
  viewStateRegistry?: ViewStateRegistry,
  mountViewToolbar?: (
    viewKey: string,
    view: ViewModel,
    host: HTMLElement,
    /** True when the host is the panel header's folded slot (#158): render without own chrome. */
    folded?: boolean
  ) => { dispose: () => void },
  openRowMenu?: (
    viewKey: string,
    view: ViewModel,
    rowKey: string,
    row: PanelRow | undefined,
    clientX: number,
    clientY: number
  ) => void,
  regionLabel?: RegionLabelAccessor,
  /**
   * Inline row affordances (ADR-0029 §2 amendment): a factory, for the same reason `openRowMenu` is
   * one — this function has no action registry, and `@soliscode/components` must not gain one.
   */
  rowInline?: (viewKey: string, view: ViewModel) => RowActionColumn | undefined,
  /**
   * The panel header's slot for this view's toolbar (#158), when the panel has ONE view.
   *
   * Present, the toolbar mounts there and this leaf grows no strip of its own — one bar instead of
   * two stacked ones. Absent (a multi-view panel), the strip stays here, above this view's content,
   * because the actions act on THIS view and a panel-level bar cannot say which.
   */
  foldedToolbarHost?: HTMLElement,
  /**
   * Panel id → title, for a builtin view that names OTHER panels (the event log's `From` column).
   *
   * An accessor rather than a captured map, for the same reason `editing.getCommand` is one: a live
   * metadata update replaces the model, and a log opened before it would keep naming panels from the
   * catalog it was mounted against.
   */
  panelTitleOf?: (panelId: string) => string | undefined,
  /** Where a view registers its `stale` hook, called when its panel is badged for reload (ADR-0055 D9). */
  staleHooks?: Set<() => void>
): () => void {
  // Split the leaf into a view-toolbar strip (ADR-0019 Phase B) above the view content: the toolbar and
  // the imperatively-mounted grid/form/chart get SEPARATE hosts so they never fight for the same
  // container. The toolbar host stays empty (no strip) until the toolbar renders visible actions.
  container.style.display = 'flex';
  container.style.flexDirection = 'column';
  const toolbarHost = foldedToolbarHost ?? document.createElement('div');
  const contentHost = document.createElement('div');
  contentHost.style.cssText =
    'flex:1 1 0;min-width:0;min-height:0;position:relative;overflow:hidden';
  if (foldedToolbarHost === undefined) {
    toolbarHost.style.flex = 'none';
    container.append(toolbarHost, contentHost);
  } else {
    // The folded host is owned by the panel header and already in the tree there; appending it here
    // would MOVE it out of the header, which is how a fold silently becomes a second strip again.
    container.append(contentHost);
  }
  const toolbar = mountViewToolbar?.(viewKey, view, toolbarHost, foldedToolbarHost !== undefined);

  // Register a mounted view's readopt (O8) keyed by viewKey when it offers one, and return a disposer
  // that unregisters, tears down its link wiring, disposes the view, then drops the toolbar portal.
  const wire = (mounted: MountedView, disposeLink: () => void): (() => void) => {
    const stale = mounted.stale;
    if (stale !== undefined) {
      staleHooks?.add(stale);
    }
    const unregister =
      mounted.readopt && registerView ? registerView(viewKey, mounted.readopt) : undefined;
    const unregisterRefresh =
      mounted.refresh && registerRefresh ? registerRefresh(viewKey, mounted.refresh) : undefined;
    const unregisterSearch =
      mounted.openSearch && registerSearch
        ? registerSearch(viewKey, mounted.openSearch)
        : undefined;
    const unregisterColumns =
      mounted.openColumns && registerColumns
        ? registerColumns(viewKey, mounted.openColumns)
        : undefined;
    return () => {
      if (stale !== undefined) {
        staleHooks?.delete(stale);
      }
      unregister?.();
      unregisterRefresh?.();
      unregisterSearch?.();
      unregisterColumns?.();
      disposeLink();
      mounted.dispose();
      toolbar?.dispose();
    };
  };
  if (view.type === 'table') {
    const host = makeHost(viewKey);
    // `tableHost`: a scoped view's inner grid gets the wrapper's host, which merges the grid's state
    // with the persisted params; it shares this host's selection and link overlay.
    const mountTable = (into: HTMLElement, scope?: ViewScope, tableHost?: PanelHost): MountedView =>
      mountTableView(
        into,
        view,
        connection,
        frames,
        tableHost ?? host,
        editing,
        theme,
        visibility,
        selectionRegistry?.storeFor(viewKey),
        // Where this view publishes what it is showing (ADR-0035 §4); the view toolbar renders it.
        viewStateRegistry?.storeFor(viewKey),
        openRowMenu
          ? (rowKey, row, clientX, clientY) => {
              openRowMenu(viewKey, view, rowKey, row, clientX, clientY);
            }
          : undefined,
        // Inline row affordances (ADR-0029 §2 amendment): supplied as a factory for the same reason
        // `openRowMenu` is — this function has no registry, and `@soliscode/components` must not gain one.
        rowInline?.(viewKey, view),
        scope
      );
    // A table view that declares params is SCOPED (ADR-0035, 1.15): the wrapper owns the values, hands
    // out the sink a `parameter` reaction writes, and REMOUNTS on a re-scope — because §4 says a param
    // change clears rather than diffs, and a grid that merely re-filtered would keep a selection and a
    // scroll position pointing at rows that no longer mean what they meant.
    const scoped =
      view.params !== undefined && Object.keys(view.params).length > 0
        ? mountScopedTableView(
            contentHost,
            view,
            (into, scope, innerHost) => mountTable(into, scope, innerHost),
            host,
            // A param's `control` renders in the view toolbar, as on a record view (#323) — outside
            // the grid the wrapper remounts, so a pick re-scopes without tearing down its dropdown.
            { toolbarHost, mountPortal, viewKey, connection, frames }
          )
        : undefined;
    const mounted: MountedView = scoped ?? mountTable(contentHost);
    // Panel linking (ADR-0016): bridge this view's user selection + filter overlay ↔ the bus per its
    // metadata `linking` — and, since ADR-0032, emit a framework PANEL EVENT on user selection
    // regardless of whether this view declares any linking at all. That is the whole point: the
    // panel a developer wants to observe is usually the one that declares nothing.
    //
    // Table views only. A chart's selection has no row key to report, and form views have no
    // selection; extending the surface is a decision, not an omission (#177 covers the cell half).
    return wire(
      mounted,
      wireViewLinking(
        view.linking,
        host.selection,
        host.link,
        coordinator,
        // `viewEmitsPanelEvents` rather than an inline `type === 'table'`: slice 3's capability
        // intersection must answer the same question, and two spellings of "which views emit" is
        // how a chart-only panel becomes an offered-but-silent source.
        viewEmitsPanelEvents(view)
          ? {
              viewId: view.id,
              tableRef: view.table ?? '',
              ...(view.keyColumns === undefined ? {} : { keyColumns: view.keyColumns }),
            }
          : undefined,
        // The scoped view's OWN param sink, so a `parameter` reaction writes exactly the state the
        // view reads — the one-state property ADR-0033 established for the record view, now reaching
        // a listing too. Absent for an unscoped table, which is every table before 1.15.
        scoped?.params
      )
    );
  }
  if (view.type === 'form') {
    if (!tracker) {
      contentHost.textContent = `Form view "${view.title ?? view.id}" references an unknown command.`;
      return () => {
        toolbar?.dispose();
      };
    }
    // Resolve the command through the fresh catalog accessor (editing.getCommand → the live model), so
    // an additive command-params change re-renders the form on the current definition (O8). The form
    // renders through the app-shell's React tree via the portal seam (issue #49) — no per-panel root.
    const host = makeHost(viewKey);
    if (view.form?.load !== undefined && view.form.invalidRowBinding === undefined) {
      // A form that edits one row (1.34, ADR-0055 D7): the record view's one-row subscription, presented
      // as the form, with its param sink handed to the linking exactly as a record view's is.
      const rowEdit = mountRowEditForm(contentHost, view, viewKey, {
        connection,
        frames,
        tracker,
        getCommand: (id) => editing.getCommand(id),
        mountPortal,
        host,
        controls: { toolbarHost, mountPortal, viewKey },
      });
      return wire(
        rowEdit,
        wireViewLinking(
          view.linking,
          host.selection,
          host.link,
          coordinator,
          undefined,
          rowEdit.params
        )
      );
    }
    const mounted = mountFormView(
      contentHost,
      view,
      viewKey,
      tracker,
      (id) => editing.getCommand(id),
      mountPortal,
      host
    );
    return wire(mounted, () => {});
  }
  if (view.type === 'chart') {
    const host = makeHost(viewKey);
    const mounted = mountChartView(
      contentHost,
      view,
      connection,
      theme,
      frames,
      host,
      visibility,
      regionLabel
    );
    // Panel linking (ADR-0016): a chart consumes context via `resubscribe` — re-scoping its
    // subscription to the linked instrument through the host's link overlay.
    return wire(
      mounted,
      wireViewLinking(
        view.linking,
        host.selection,
        host.link,
        coordinator,
        undefined,
        undefined,
        host.linkKept
      )
    );
  }
  if (view.type === RECORD_VIEW_TYPE) {
    const host = makeHost(viewKey);
    const mounted = mountRecordView(contentHost, view, connection, frames, host, {
      // The view TOOLBAR host, so a param control folds into the panel header on a one-view panel
      // exactly as #158 folds the toolbar — one strip, not a second one under it.
      toolbarHost,
      mountPortal,
      viewKey,
    });
    // The view's own param sink is handed straight to `wireViewLinking`, which is the whole
    // one-state property in one argument: a `parameter` reaction writes exactly the state the view
    // reads, so "the link moves the control" is not wired, it is what one slot does (ADR-0033 §1).
    return wire(
      mounted,
      wireViewLinking(
        view.linking,
        host.selection,
        host.link,
        coordinator,
        undefined,
        mounted.params
      )
    );
  }
  if (mountsEventLog(view.type, coordinator.panelId)) {
    // Gated on the PANEL, not just the view type. `sc-event-log` is a framework type the shell
    // injects and never parses, but nothing physically stops a document from naming it, and the
    // client has no publish step to refuse one (the same gap the `chrome.` context reservation
    // exists for). Without this an app could mount the log inside its own panel without asking for it
    // (`chrome.eventLog`, ADR-0049) — reaching a gated framework surface by writing a string. An app
    // that names it gets `mountViewContent`'s "not yet supported" placeholder, which is the truth.
    //
    // No `makeHost`: the log has no subscription, no selection to report and no filter overlay to
    // receive. It reads the panel's coordinator directly — `registerConsumer` is a coordinator
    // method, not something `wireViewLinking` gates — so the "no `linking` block" early return that
    // would drop a metadata view's wiring never applies to it.
    return wire(
      mountEventLogView(contentHost, coordinator, (id) => panelTitleOf?.(id)),
      () => {}
    );
  }
  if (isPackViewType(view.type) || view.coreDeclared === true) {
    // A panel pack's view type (ADR-0045, #273), or a declared core type (ADR-0052, #278): mounted from metadata alone, with only the public
    // contract. An unknown pack, an unbound slot or a pack that fails is a problem shown in the panel.
    const host = makeHost(viewKey);
    // The services read the tracker per call, so a send while disconnected is `not-sent` (ADR-0048 D3),
    // rather than the mount losing its commands for good when it happened to mount disconnected.
    const commandServices = packCommandServices(editing, viewKey);
    const mounted = mountPackView(contentHost, view, {
      registry: corePanelRegistry,
      connection,
      frames,
      theme: { tokens: () => theme.tokens(), onChange: (cb) => theme.onChange(cb) },
      host,
      mountPortal,
      viewKey,
      ...(visibility !== undefined ? { visibility } : {}),
      ...(regionLabel !== undefined ? { regionLabel } : {}),
      ...(editing.mountKeyOf !== undefined
        ? { commands: { services: commandServices, mountKey: editing.mountKeyOf(view) } }
        : {}),
    });
    // A pack view, like a chart, may keep its scope when its links are cut (ADR-0050 D4).
    return wire(
      mounted,
      wireViewLinking(
        view.linking,
        host.selection,
        host.link,
        coordinator,
        undefined,
        undefined,
        host.linkKept
      )
    );
  }
  // No client renders this type (publish refuses it since #273); say so in the panel, never blank.
  renderProblem(contentHost, {
    title: `View "${view.title ?? view.id}" uses type "${view.type}", which this client cannot render.`,
  });
  return () => {
    toolbar?.dispose();
  };
}

/** The single auto-saved workspace id for the MVP (named save / multiple workspaces are later). */
const DEFAULT_WORKSPACE_ID = 'default';
const DEFAULT_WORKSPACE_NAME = 'Default';
/** Debounce autosave so a burst of layout changes (drag, multi-open) yields one WS_PUT. */
const AUTOSAVE_DEBOUNCE_MS = 800;

const SHELL_STYLE = {
  display: 'flex',
  flexDirection: 'column',
  height: '100%',
  minHeight: 0,
  // Themed chrome: these cascade from the ThemeEngine's `:root` variables (light/dark per theme).
  background: 'var(--sc-color-bg-base)',
  color: 'var(--sc-color-text)',
} as const;

// The menu bar (when present) sits left; everything else — the pin strip, Add Panel, Settings —
// forms ONE contiguous right-justified cluster (#110): marginLeft auto on the first right-cluster
// child pushes it (and everything after) flush against the right edge.
const TOPBAR_STYLE = {
  display: 'flex',
  alignItems: 'center',
  gap: '8px',
  borderBottom: '1px solid var(--sc-color-border)',
  paddingRight: '12px', // symmetric with the menubar's own 12px left padding
} as const;

const BODY_STYLE = {
  display: 'flex',
  flex: 1,
  minHeight: 0,
} as const;

const MAIN_STYLE = {
  flex: 1,
  minWidth: 0,
  position: 'relative',
} as const;

/** Count the panels in a serialized dock tree (the restore prompt's per-window label). */
function countPanels(layout: unknown): number {
  const panels = (layout as { panels?: unknown } | null)?.panels;
  return typeof panels === 'object' && panels !== null ? Object.keys(panels).length : 0;
}

/** Mint a fresh saved-window key (scratch/adopted secondaries; layout-manager.md v2). */
function mintSavedKey(): string {
  return typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? `w-${crypto.randomUUID()}`
    : `w-${String(Math.floor(Math.random() * 1_000_000_000))}`;
}

// The theme axis widgets register once per module load (idempotent); engines flow via context.
registerThemeWidgets();

/** Human phrasing for the popup-block fallback toast (dialogs.md §window). */
const PRESENTATION_PHRASES: Record<DialogPresentation, string> = {
  floating: 'a floating dialog',
  'drawer-right': 'a right-side drawer',
  'drawer-left': 'a left-side drawer',
  window: 'a detached window', // unreachable as a fallback; totality keeps the lookup non-optional
};

/**
 * Is this DECLARED column type one the server can `contains`-match (#223)?
 *
 * `string` and `enum`, which is exactly the pair the runtime filter-kind map calls text (STRING=1,
 * ENUM=7). Written against the declared vocabulary so the publish rule and this guard read the same
 * thing — a rule enforced in two places with two vocabularies is a rule that will drift.
 */
function isTextColumnType(type: string | undefined): boolean {
  return type === 'string' || type === 'enum';
}

/**
 * Can this view answer a server-side search (#223)? One derived boolean with one definition, like
 * {@link viewIsRefreshable}: the view declares `search`, is not hierarchical, and has at least one
 * `searchable` column whose DECLARED type is text (`string`/`enum`).
 *
 * The declared type, not the runtime schema one. Reading the schema would mean waiting for
 * SUBSCRIBED and repainting the toolbar afterwards; reading the declaration is exact as of #223's
 * publish rule, which refuses `searchable` on a non-text column — so the two cannot disagree for a
 * document that publishes, and the control is right from the first paint.
 *
 * A VIRTUAL table's column types are not declared, so the type test is skipped there rather than
 * failing closed — the same accommodation `ColumnFormats` makes server-side for the same reason.
 */
/**
 * Does this view have a column model the user can rearrange (#230)?
 *
 * The view is a TABLE — that is the whole condition. A chart or a gauge has no columns; every table
 * has them, including one that declares none (it falls back to the live schema, which is exactly the
 * case where a chooser is most useful). Model-derived like its neighbours, so the control is right
 * from the first paint rather than after a repaint.
 */
function viewIsTable(model: AppModel, panelId: string, viewId: string): boolean {
  const panel = model.panels.get(panelId);
  const view = panel ? panelViews(panel).find((leaf) => leaf.id === viewId) : undefined;
  return view?.type === 'table';
}

function viewIsSearchable(model: AppModel, panelId: string, viewId: string): boolean {
  const panel = model.panels.get(panelId);
  const view = panel ? panelViews(panel).find((leaf) => leaf.id === viewId) : undefined;
  const config = view?.tableConfig;
  if (!config?.search || config.hierarchy !== undefined) {
    return false;
  }
  const table = view?.table === undefined ? undefined : model.tables.get(view.table);
  if (table?.kind !== 'source') {
    // A virtual table's output schema is derived and is not knowable here, so the type test is
    // skipped rather than failing closed — the same accommodation `ColumnFormats` makes server-side.
    return config.columns.some((c) => c.searchable === true);
  }
  const declared = new Map(table.columns.map((tc) => [tc.id, tc.type]));
  return config.columns.some((c) => c.searchable === true && isTextColumnType(declared.get(c.ref)));
}

/**
 * The shell's directive fork (ADR-0022 §8): a `#swpDialog=<id>` boot mounts the detached
 * dialog-only root instead of the full shell — app entries stay thin and need no adoption. Read
 * once at mount (like the adoption directives): a dialog window is BORN one, never becomes one.
 */
export function AppShell(props: AppShellProps): ReactElement {
  const [dialogId] = useState(() =>
    typeof location === 'undefined' ? null : readDialogDirective(location.hash)
  );
  // Every window kind renders AppShell (main, popped-out, #swpDialog), so this is every window boot.
  // Once per window: the registry is a module singleton, and later mounts are no-ops.
  const { packIndex } = props;
  useEffect(() => {
    startPackIndex(packIndex);
  }, [packIndex]);
  if (dialogId !== null) {
    return (
      <DialogWindowShell model={props.model} connection={props.connection} dialogId={dialogId} />
    );
  }
  return <MainShell {...props} />;
}

function MainShell({
  model: initialModel,
  connection,
  notificationBackends,
}: AppShellProps): ReactElement {
  // The interpreted model is state, not just a prop: the shell adopts metadata changes live (doc 05)
  // by re-fetching and re-interpreting, so newly-published views appear in the menu/catalog without a
  // reload. Open panels **re-adopt additive** changes to their own definition in place (O8, ADR-0021),
  // and a **breaking** change badges the panel for reload while it keeps running on the prior version.
  // ONE place the framework's own panels join the model (ADR-0032 §5), applied to the initial
  // definition here and to every live refresh below — the log is an ORDINARY model panel, so the
  // catalog entry, the header's link controls, the instance-id mint, keep-alive and panel settings
  // all follow from that and none of them is a special case.
  // Whether the log is on is the APPLICATION's choice (`chrome.eventLog`, ADR-0049), read from each
  // model as it is adopted: a refresh can turn it on or off.
  const [model, setModel] = useState<AppModel>(() =>
    withEventLog(initialModel, initialModel.eventLog)
  );
  // Latest model behind a ref so an already-open editable grid's command lookup stays current after a
  // live metadata update (the editing services read this, not a captured model snapshot). Set eagerly in
  // the refresh below (before the render effect) so re-adoption resolves against the new catalog.
  const modelRef = useRef<AppModel>(model);
  useEffect(() => {
    modelRef.current = model;
  }, [model]);
  // Live re-adoption registries (O8): mounted views register a readopt keyed by `${panelId}/${viewId}`;
  // each open panel registers its reload badge control. Refs (not state) — they're an imperative side
  // registry the metadata-update orchestration reads, not reactive UI.
  const viewReadoptsRef = useRef<Map<string, (view: ViewModel) => ViewAdoptResult>>(new Map());
  const panelBadgesRef = useRef<Map<string, BadgeControl>>(new Map());
  // Per-view selection stores (ADR-0019 Phase B, B0): a table view's grid feeds its selection set here;
  // the action surfaces (B3) subscribe to a view's store to re-evaluate view/row action enablement.
  const selectionRegistryRef = useRef<ViewSelectionRegistry>(createViewSelectionRegistry());
  // Per-view subscription state (ADR-0035 §4). A ref, like the selection registry beside it: the
  // stores outlive individual renders and are looked up by the mount AND by the toolbar.
  const viewStateRegistryRef = useRef<ViewStateRegistry>(createViewStateRegistry());
  // Each mounted toolbar's re-render fn so metadata updates repaint them (B3b).
  const toolbarRerendersRef = useRef<Set<() => void>>(new Set());
  // The action invoker (openPanel/builtin/command, ADR-0019 B5a) behind a ref so the (early-defined)
  // view-toolbar mounter can call it without a definition-order cycle.
  const invokeActionRef = useRef<(action: ActionModel, ctx: ExprContext, choice?: string) => void>(
    () => undefined
  );
  // Panels badged for reload and NOT yet reloaded — they're running on a definition older than the
  // current model, so a later additive/unchanged delta must not clear their badge (it would falsely
  // signal "up to date"). Cleared when the panel reloads (remounts on the current model) or closes.
  const pendingReloadRef = useRef<Set<string>>(new Set());
  // Stable indirection to the latest reloadPanel (kept current by an effect below), so a panel's reload
  // badge (registered at mount) reopens on the CURRENT definition without re-wiring the panel.
  const reloadPanelRef = useRef<(panelId: string) => void>(() => undefined);
  /** Each mounted view's `refresh()`, keyed `${panelId}/${viewId}` (slice 4d). */
  const viewRefreshesRef = useRef(new Map<string, () => Promise<RefreshResult>>());
  /**
   * Each mounted searchable view's `openSearch()`, keyed `${panelId}/${viewId}` (#223).
   *
   * Doubles as the visibility signal for the Search control, which is why registering repaints the
   * toolbars: a view learns it can search only when its schema arrives, after the toolbar first drew.
   */
  const viewSearchesRef = useRef(new Map<string, () => void>());
  /** Each mounted table view's `openColumns()`, keyed `${panelId}/${viewId}` (#230) — dispatch only. */
  const viewColumnsRef = useRef(new Map<string, () => void>());
  /**
   * View keys with a refresh in flight — what disables the control while it waits.
   *
   * A ref plus an explicit repaint rather than React state: the toolbars are mounted through portals
   * and already repaint through {@link toolbarRerendersRef}, so routing this through a re-render of
   * the shell would rebuild every surface to grey out one button.
   */
  const refreshingViewsRef = useRef(new Set<string>());
  /** Repaint every mounted toolbar — the same set a model change drives (#131). */
  const repaintToolbars = useCallback(() => {
    for (const rerender of toolbarRerendersRef.current) {
      rerender();
    }
  }, []);
  // Stable live-adoption wiring threaded into every mounted panel; references the refs above, so it never
  // churns the openWith/resolveMount mount closures.
  const liveAdopt = useMemo<LiveAdopt>(
    () => ({
      registerView: (viewKey, readopt) => {
        viewReadoptsRef.current.set(viewKey, readopt);
        return () => {
          if (viewReadoptsRef.current.get(viewKey) === readopt) {
            viewReadoptsRef.current.delete(viewKey);
          }
        };
      },
      registerRefresh: (viewKey, refresh) => {
        viewRefreshesRef.current.set(viewKey, refresh);
        return () => {
          if (viewRefreshesRef.current.get(viewKey) === refresh) {
            viewRefreshesRef.current.delete(viewKey);
          }
        };
      },
      registerSearch: (viewKey, openSearch) => {
        // DISPATCH only — visibility is model-derived (see `viewIsSearchable`), so this map changing
        // never needs a repaint. Exactly the division `registerRefresh` already uses.
        viewSearchesRef.current.set(viewKey, openSearch);
        return () => {
          if (viewSearchesRef.current.get(viewKey) === openSearch) {
            viewSearchesRef.current.delete(viewKey);
          }
        };
      },
      registerColumns: (viewKey, openColumns) => {
        // DISPATCH only, like `registerSearch` — the Columns control's visibility is model-derived.
        viewColumnsRef.current.set(viewKey, openColumns);
        return () => {
          if (viewColumnsRef.current.get(viewKey) === openColumns) {
            viewColumnsRef.current.delete(viewKey);
          }
        };
      },
      registerBadge: (panelId, badge) => {
        panelBadgesRef.current.set(panelId, badge);
        if (modelRef.current.panels.get(panelId) !== undefined) {
          // The panel still exists in the current model, so this fresh mount reflects it (the mount
          // closure reads modelRef) — it's no longer stale; clear any pending-reload.
          pendingReloadRef.current.delete(panelId);
        } else if (pendingReloadRef.current.has(panelId)) {
          // The panel was REMOVED from metadata but a stale copy remounted from the fallback definition
          // (e.g. a hidden panel re-shown after its removal) — keep it badged so the user isn't silently
          // left on a removed panel.
          badge.show();
        }
        return () => {
          if (panelBadgesRef.current.get(panelId) === badge) {
            panelBadgesRef.current.delete(panelId);
          }
        };
      },
      onReload: (panelId) => {
        reloadPanelRef.current(panelId);
      },
    }),
    []
  );
  // Theme engine per window (theme-engine.md): constructed once (pure — built-ins + the app's default
  // ids), then an effect registers the app themes, writes the active theme's tokens to `:root` so the
  // browser cascades all `--sc-*` styling, and re-applies on a live METADATA_UPDATE. A tick re-renders
  // on theme change so the AntD ConfigProvider + dockview class re-derive.
  const [engine] = useState(() => {
    const created = new ThemeEngine({
      defaultColor: initialModel.defaultThemes.light,
      defaultDark: initialModel.defaultThemes.dark,
      defaultDensity: initialModel.defaultThemes.density,
      // User themes persist over the connection's WS_* resource CRUD (ADR-0017); the engine itself
      // stays connection-free — the store impl lives in @soliscode/settings. The store binds
      // `connection` once here, which is sound because `connection` is per-window stable (a session
      // swap re-creates the whole React root); the engine outlives any connection identity change.
      store: createConnectionThemeStore(connection),
    });
    // Fast-path (#89): apply the last-known selection from localStorage BEFORE first paint, so the shell
    // paints the user's theme instead of flashing the app default until the async settings load resolves.
    // A cached id for an app/user theme not yet registered renders the built-in base until it loads (the
    // engine keeps the preference); the server setting wins once loaded (the apply-effects below).
    const cached = readThemePreference();
    if (cached.color !== undefined) {
      created.setColorTheme(cached.color);
    }
    if (cached.density !== undefined) {
      created.setDensity(cached.density);
    }
    return created;
  });
  // Dialog framework (ADR-0022): Themes/Settings present through the DialogHost; the ref lets
  // handlers defined in THIS component (which renders the provider) reach the service.
  const dialogServiceRef = useRef<DialogService | null>(null);
  // Detached dialog windows this window LAUNCHED (dialogs.md §window) + their user-close polls.
  // A detached instance deliberately survives its opener; only the polls are cleaned up here.
  const dialogWindowsRef = useRef(
    new Map<string, { win: Window; poll: ReturnType<typeof setInterval> }>()
  );
  const dialogScope = `${initialModel.app.id}:${DEFAULT_WORKSPACE_ID}`;
  // The PERSISTED workspace document id, app-scoped so two apps served from one origin (demo /
  // demo-system) never restore each other's layout (demo-system-app.md). Only the save/load
  // document id is scoped; DEFAULT_WORKSPACE_ID stays the cross-window scope token above/below
  // (those strings already pair it with the app id — rescoping them would double-scope locks).
  const workspaceDocId = `${initialModel.app.id}:${DEFAULT_WORKSPACE_ID}`;
  // The effective presentation resolver for the user-close poll, kept current post-commit (the
  // opener memo is declared before the settings accessor exists — the ref breaks the cycle).
  const dialogEffectivePresentationRef = useRef<(id: string) => DialogPresentation>(() => 'window');
  const dialogWindowOpener = useMemo<DialogWindowOpener>(
    () => ({
      open: (id) => {
        // '' as the URL: create-or-target the stable name WITHOUT re-navigating an existing
        // instance (named-target reuse is the reliable focus path, dialogs.md).
        const win = window.open('', dialogWindowName(id, dialogScope));
        if (win === null) {
          return 'blocked';
        }
        if (win.location.href === 'about:blank') {
          const url = new URL(window.location.href);
          url.hash = dialogDirectiveHash(id);
          // Same-origin by construction: `url` is this document's own href with only the hash
          // replaced, so it can never carry a foreign scheme or origin.
          // nosemgrep: swp-unvalidated-navigation-sink
          win.location.href = url.toString();
        }
        win.focus();
        // Best-effort raise assist for browsers that ignore programmatic focus on the proxy.
        connection.broadcastToWindows({ swpDialog: 'focus', scope: dialogScope, id });
        const existing = dialogWindowsRef.current.get(id);
        if (existing?.win !== win) {
          if (existing !== undefined) {
            clearInterval(existing.poll);
          }
          // A user-initiated close of the detached window must reconcile openIds here — there is
          // no cross-window close event, so poll the proxy's `closed` flag. A popup that went
          // away because the dialog RE-PRESENTED in-page (its setting left `window` — e.g. via
          // the dialog's own Settings row) is NOT a user close: dropping the tracking suffices,
          // and closing would kill the just-re-presented surface.
          const poll = setInterval(() => {
            if (win.closed) {
              clearInterval(poll);
              dialogWindowsRef.current.delete(id);
              if (dialogEffectivePresentationRef.current(id) === 'window') {
                dialogServiceRef.current?.close(id);
              }
            }
          }, DIALOG_WINDOW_POLL_MS);
          dialogWindowsRef.current.set(id, { win, poll });
        }
        return 'opened';
      },
      close: (id) => {
        const entry = dialogWindowsRef.current.get(id);
        if (entry !== undefined) {
          clearInterval(entry.poll);
          dialogWindowsRef.current.delete(id);
          entry.win.close();
        }
      },
    }),
    [connection, dialogScope]
  );
  useEffect(() => {
    const windows = dialogWindowsRef.current;
    return () => {
      // Unmount stops the polls but leaves the detached windows alive (they self-manage their
      // lifetime via the liveness ping — see DialogWindowShell).
      for (const { poll } of windows.values()) {
        clearInterval(poll);
      }
      windows.clear();
    };
  }, []);
  // Framework-owned per-panel state (ADR-0016 link channel + ADR-0028 panel-scope settings), keyed by
  // panelId. A stable, never-reassigned map so serialize/restore, link membership and the settings
  // store all share one instance. Declared HERE, above the settings service, because that service's
  // panel-scope store arm reads it.
  const [panelFramework] = useState<Map<string, PanelFramework>>(() => new Map());
  // Late-bound: the hydrate helper is defined further down while the service is constructed once,
  // here. (`scheduleSaveRef` already exists below for the same reason and is reused.)
  const hydratePanelSettingsRef = useRef<(framework: Map<string, PanelFramework>) => void>(
    () => undefined
  );
  const scheduleSaveRef = useRef<() => boolean>(() => false);
  /** Set when a restore minted panel identities while saves were still suppressed (ADR-0031). */
  const mintedIdsUnsavedRef = useRef(false);
  /** Source instances that had no home at the previous merge — the first half of the prune gate. */
  const missingLastMergeRef = useRef<ReadonlySet<string>>(new Set());
  /**
   * Cuts this window has seen, until they expire (ADR-0031).
   *
   * A cut reaches a LIVE peer as a message, but an edge held by a saved-but-not-live window has
   * nobody to receive it — and that window will restore the edge the moment it reopens. So the saver
   * replays outstanding cuts over the retained fragments it merges, which is the only place those
   * edges can be reached at all.
   */
  const pendingCutsRef = useRef<Map<string, LinkCut>>(new Map());
  /** Replayed cuts awaiting a SUCCESSFUL document write to be audited (ADR-0031). */
  const pendingCutAuditsRef = useRef<
    { panelId: string; source: string; by: string; window: string }[]
  >([]);
  const flushMintedIdsRef = useRef<() => void>(() => {});
  const [settingsService] = useState(() =>
    withPackSettings(
      new SettingsService({
        // ADR-0028: `panel` scope is served from the workspace's per-window panel state, everything
        // else from the connection resource. The backend reads the live map through refs because
        // this runs once, at construction, while both change over the shell's life.
        store: withPanelScope(createConnectionSettingsStore(connection), {
          framework: panelFramework,
        }),
        // ADR-0026 §6 (#143): the sound-asset rule lives in @soliscode/components, which the module
        // graph does not let @soliscode/settings depend on, so the composition root supplies it.
        // BOTH roots must — an unwired service rejects soundRef values outright and warns once,
        // which is loud but still a regression, so this pairing is asserted by a test.
        valueValidators: { soundRef: (v) => typeof v === 'string' && isSafeAssetRef(v) },
      })
    )
  );
  // Operator packs' settings arrive when the window's pack index settles (#275): keep this service
  // registered with them, from an EFFECT (the initializer above runs twice under StrictMode). The tick
  // re-renders the shell so the panel headers and settings menus see the grown registry.
  const [, setPackTick] = useState(0);
  useEffect(() => {
    const offSettings = followPackSettings(settingsService, windowPacks);
    const offRender = windowPacks.onChange(() => {
      setPackTick((t) => t + 1);
    });
    return () => {
      offSettings();
      offRender();
    };
  }, [settingsService]);
  // Flipped true once settingsService.load() resolves — gates the theme apply-effects so the not-yet-loaded
  // DEFAULT can't clobber the localStorage-seeded engine before the persisted value arrives (#89).
  const [settingsLoaded, setSettingsLoaded] = useState(false);
  // The chrome reads its label-style from the framework-emitted `chrome.<container>.labelStyle` setting
  // (ADR-0019 amendment) through an accessor bound to `{ appId }` so an app-scope override participates.
  const chromeAccessor = useMemo(
    () => settingsService.accessor({ appId: model.app.id }),
    [settingsService, model.app.id]
  );
  // Topbar pinning policy (ADR-0023): the pin toggles + strip share one predicate and the
  // single reader/writer (pin-policy.ts). Pinnable = exists, not hidden, and (action | compact
  // + global scope).
  const defaultPins = useMemo<string[]>(() => {
    const decl = model.settings.find((d) => d.id === 'chrome.topbar.pins');
    try {
      const parsed: unknown = JSON.parse(typeof decl?.default === 'string' ? decl.default : '[]');
      return Array.isArray(parsed) ? (parsed as string[]) : [];
    } catch {
      return [];
    }
  }, [model.settings]);
  const pinnable = useCallback(
    (id: string): boolean => {
      const decl = model.settings.find((d) => d.id === id);
      if (decl === undefined || decl.ui?.hidden === true) {
        return false;
      }
      return (
        decl.type === 'action' || (widgetSupportsCompact(decl) && decl.scopes.includes('global'))
      );
    },
    [model.settings]
  );
  // The pin list a TAB edits resolves through THAT tab's accessor (ADR-0023 replacement-list
  // cascade): the Global tab reads/writes the GLOBAL list — never an app-shadowed copy (writing
  // that back to global would silently corrupt the user's global pins).
  const globalSettingsAccessor = useMemo(() => settingsService.accessor({}), [settingsService]);
  const pinningApi = useMemo(() => {
    const accessorFor = (scope: 'global' | 'app' | 'panel' | 'view') =>
      scope === 'global' ? globalSettingsAccessor : chromeAccessor;
    return {
      pinnable,
      isPinned: (id: string, scope: 'global' | 'app' | 'panel' | 'view') =>
        readPins(accessorFor(scope), defaultPins).includes(id),
      toggle: (id: string, scope: 'global' | 'app' | 'panel' | 'view') => {
        void togglePin(id, scope, {
          accessor: accessorFor(scope),
          container: 'topbar',
          defaultList: defaultPins,
          // The SHARED predicate: this list also holds `action:` entries, and a settings-only rule
          // here pruned every one of them on an unrelated settings toggle (ADR-0029 §6).
          pinnableHere: pinnableIn('topbar', {
            settingPinnable: pinnable,
            actions: model.actions,
          }),
          frameworkIds: FRAMEWORK_PINNABLE_IDS,
        });
      },
    };
  }, [pinnable, chromeAccessor, globalSettingsAccessor, defaultPins, model.actions]);
  // Framework action-item handlers (ADR-0023): shared by the Settings dialog rows and the strip.
  const settingActions = useMemo(
    () => ({
      'chrome.themes': () => {
        dialogServiceRef.current?.open('dialog.sc-themes');
      },
    }),
    []
  );

  // The represent adopter (persist at app scope + re-open when this window tracks the popup),
  // shared by the live path and the boot-time drain below; behind a ref so the message effect
  // never re-subscribes on its account.
  const adoptRepresentRef = useRef<(id: string, presentation: DialogPresentation) => void>(
    () => undefined
  );
  useEffect(() => {
    adoptRepresentRef.current = (id, presentation) => {
      void chromeAccessor.set(`${id}.presentation`, presentation, 'app');
      const entry = dialogWindowsRef.current.get(id);
      if (entry !== undefined) {
        clearInterval(entry.poll);
        dialogWindowsRef.current.delete(id);
        dialogServiceRef.current?.open(id);
      }
    };
  }, [chromeAccessor]);
  const pendingRepresentsRef = useRef<{ id: string; presentation: DialogPresentation }[]>([]);
  const settingsLoadedRef = useRef(false);
  useEffect(() => {
    settingsLoadedRef.current = settingsLoaded;
    if (!settingsLoaded) {
      return;
    }
    for (const pending of pendingRepresentsRef.current.splice(0)) {
      adoptRepresentRef.current(pending.id, pending.presentation);
    }
  }, [settingsLoaded]);
  // Dialog-window traffic (dialogs.md §window): any main shell answers liveness pings; a
  // `represent` handoff is broadcast — EVERY receiver persists the choice (idempotent), and
  // windows tracking the popup re-open in-page.
  useEffect(() => {
    return connection.onWindowMessage((_fromWindowId, payload) => {
      const msg = parseDialogWindowPayload(payload);
      if (msg === null || msg.scope !== dialogScope) {
        return;
      }
      if (msg.swpDialog === 'ping') {
        connection.broadcastToWindows({ swpDialog: 'pong', scope: dialogScope });
      } else if (msg.swpDialog === 'represent') {
        // EVERY receiver persists the choice (identical value — idempotent across windows): the
        // detached window's own write is debounced and dies with the popup, so persistence must
        // not depend on the handoff finding a live tracker. Only a TRACKER re-opens in-page.
        // NOT before the settings load settles, though — a pre-load app-scope write starts from
        // an UNSEEDED scope document (a partial save could drop other app settings, or the load
        // could replace the optimistic value) — queue and drain on settingsLoaded instead.
        if (settingsLoadedRef.current) {
          adoptRepresentRef.current(msg.id, msg.presentation);
        } else {
          pendingRepresentsRef.current.push({ id: msg.id, presentation: msg.presentation });
        }
      }
    });
  }, [connection, dialogScope]);
  // Effective presentation options per dialog: the interpreter-emitted declarations are the single
  // source of truth (metadata narrowing + host-gating already applied).
  const dialogPresentationOptions = useMemo(() => {
    const options: Record<string, { options: DialogPresentation[]; default: DialogPresentation }> =
      {};
    for (const decl of model.settings) {
      if (decl.id.startsWith('dialog.') && decl.id.endsWith('.presentation')) {
        options[decl.id.slice(0, -'.presentation'.length)] = {
          options: (decl.values ?? []) as DialogPresentation[],
          default: decl.default as DialogPresentation,
        };
      }
    }
    return options;
  }, [model.settings]);
  useEffect(() => {
    dialogEffectivePresentationRef.current = (id: string): DialogPresentation => {
      const declared = dialogPresentationOptions[id];
      const options = declared?.options ?? (['floating'] as DialogPresentation[]);
      const chosen = chromeAccessor.get<DialogPresentation | undefined>(`${id}.presentation`);
      if (chosen !== undefined && options.includes(chosen)) {
        return chosen;
      }
      const dflt = declared?.default;
      return dflt !== undefined && options.includes(dflt) ? dflt : (options[0] ?? 'floating');
    };
  }, [dialogPresentationOptions, chromeAccessor]);
  // Stable indirection to the latest openView (kept current by an effect below), so the notification
  // runtime's openPanel (overflow toast → panel), row open-view actions, and the catalog dialog's
  // click-to-add don't churn their host (the runtime / the dialogContent memo).
  const openViewRef = useRef<(viewId: string) => void>(() => undefined);
  // The open parameter form's INVOCATION SNAPSHOT (ADR-0019 B5a; ADR-0029 §9). A `command`-target
  // action captures its command, every resolved `bind`, the server defaults and the selection it was
  // invoked against — ONCE — and the form then operates on that snapshot alone.
  //
  // The consequences are the point. A selection change does not re-prefill, close or re-validate an
  // open form: a form the user has typed into must not silently change its values because a row
  // elsewhere got clicked, and one that quietly re-targeted a different selection is worse than one
  // that is out of date, because the submit button looks the same either way. An owner panel or view
  // closing does not close it either — the snapshot already holds everything the submission needs and
  // `CommandTracker` rides the connection, so discarding a half-typed order ticket because an
  // unrelated panel was closed would be the worse failure.
  //
  // Because it can outlive both, it must SAY what it will act on — see {@link InvocationSubject}.
  const [paramsInvocation, setParamsInvocation] = useState<ParamsInvocation | null>(null);

  // The §7 defaults round trip, and the only production caller `createActionParamsLoader` has. One
  // loader per shell; the dialog id is its surface key, so a second invocation while a first is still
  // resolving supersedes it rather than racing it into the same form.
  const paramsLoaderRef = useRef<ActionParamsLoader | null>(null);
  if (paramsLoaderRef.current === null) {
    paramsLoaderRef.current = createActionParamsLoader(connection);
  }

  // The open confirm gate (ADR-0029 §9b): the question and the invocation it is holding back.
  const [confirmPrompt, setConfirmPrompt] = useState<{ message: string; run: () => void } | null>(
    null
  );

  const dismissConfirm = useCallback(() => {
    setConfirmPrompt(null);
    dialogServiceRef.current?.close(CONFIRM_DIALOG_ID);
  }, []);

  const closeParamsForm = useCallback(() => {
    paramsLoaderRef.current?.cancel(PARAMS_DIALOG_ID);
    setParamsInvocation(null);
    dialogServiceRef.current?.close(PARAMS_DIALOG_ID);
  }, []);

  /**
   * The body for `token` unmounted — the dialog closed by SOME path, ours or the host's own chrome.
   *
   * Compared rather than cleared unconditionally, because a NEW invocation replacing an open one
   * unmounts the old keyed body in the same commit that mounts the new: clearing blindly there would
   * wipe the snapshot that had just arrived.
   */
  const forgetParamsInvocation = useCallback((token: number) => {
    setParamsInvocation((current) =>
      current === null || current.token === token ? null : current
    );
    paramsLoaderRef.current?.cancel(PARAMS_DIALOG_ID);
  }, []);

  /**
   * Open the parameter form on a completed snapshot.
   *
   * The server defaults are resolved BEFORE the dialog opens, never after: §7 is fail-closed, and a
   * form that opened and then rewrote the user's fields underneath them is the failure that rule
   * exists to prevent. A refusal therefore opens nothing and says why.
   */

  const dialogContent = useMemo(
    () => ({
      'dialog.sc-themes': () => (
        <ThemeEditor
          engine={engine}
          onAction={(action, detail) => {
            connection.recordAction(action, { detail });
            // saveTheme/deleteTheme switch the active color THROUGH the engine directly (not the
            // switcher), so they'd bypass the persisted selection. Reconcile theme.color with the
            // engine's now-active color — a saved/selected user theme (or the post-delete fallback)
            // must survive a reload like a switcher pick does (#89). Gated on settingsLoaded, like
            // the switcher. (The dialog host unmounts this editor on close, preserving the old
            // destroyOnHidden semantics: an open live preview reverts on unmount.)
            if (settingsLoaded && (action === 'theme.save' || action === 'theme.delete')) {
              void chromeAccessor.set('theme.color', engine.current().color, 'global');
            }
          }}
        />
      ),
      // ADR-0029 §9. The content map is keyed by dialog id, so the per-invocation state lives in the
      // shell and this closure reads it — exactly where the hard-wired Modal kept it, now behind the
      // presentation resolution, the settings cascade and the "present as" switcher every other
      // framework dialog already gets. Nothing here is command-form specific: slice 4's `confirm`
      // becomes another body in this same host, not a second dialog path.
      [PARAMS_DIALOG_ID]: (host: { close: () => void }) =>
        paramsInvocation === null ? null : (
          <ParamsDialogBody
            // Keyed by the INVOCATION, not by the command: AntD applies `initialValues` at mount
            // only, so a second invocation landing on a still-open dialog must remount the form or
            // the user reads the previous one's values under the new subject.
            key={paramsInvocation.token}
            invocation={paramsInvocation}
            close={host.close}
            onClosed={forgetParamsInvocation}
            notify={(notice) => {
              notificationRef.current?.center.raise(notice);
            }}
          />
        ),
      // ADR-0029 §9b. Not in KNOWN_DIALOGS: the host has no `presentationOptions` entry for this id,
      // so it resolves to `floating` and renders no "present as" switcher — a blocking question in
      // front of a command is not a surface the user picks a shape for.
      [CONFIRM_DIALOG_ID]: (host: { close: () => void }) =>
        confirmPrompt === null ? null : (
          <ConfirmDialogBody prompt={confirmPrompt} close={host.close} onDismiss={dismissConfirm} />
        ),
      'dialog.sc-panel-catalog': (host: { presentation: string; close: () => void }) => (
        <CatalogDialog
          panels={
            model.panels.has(NOTIFICATIONS_PANEL_ID)
              ? panelCatalog(model)
              : [...panelCatalog(model), NOTIFICATIONS_PANEL]
          }
          onOpenPanel={(panelId) => {
            openViewRef.current(panelId);
          }}
          presentation={host.presentation}
          close={host.close}
        />
      ),
      'dialog.sc-settings': () => (
        <SettingsDialog
          service={settingsService}
          appId={model.app.id}
          onAction={(action, detail) => {
            connection.recordAction(action, { detail });
          }}
          actions={settingActions}
          pinning={pinningApi}
          // The pin editor is a render SLOT: it resolves `action:` entries through the action
          // registry, which the settings package deliberately knows nothing about (ADR-0029 §6).
          pinEditor={(scope) => (
            <PinEditor
              service={settingsService}
              actions={model.actions}
              appId={model.app.id}
              scope={scope}
              settingPinnable={pinnable}
              onAction={(action, detail) => {
                connection.recordAction(action, { detail });
              }}
            />
          )}
        />
      ),
    }),
    [
      engine,
      connection,
      settingsLoaded,
      chromeAccessor,
      settingsService,
      model,
      settingActions,
      pinningApi,
      // The open invocation snapshot: the params body reads it, so the map must be rebuilt when it
      // changes. A ref would not re-render, and this content is only ever rendered inside DialogHost.
      paramsInvocation,
      forgetParamsInvocation,
      // The open confirm gate, for the same reason: its body reads the prompt.
      confirmPrompt,
      dismissConfirm,
    ]
  );
  // Settings service per window (settings-framework.md): the declaration registry + cascade + optimistic
  // writes, backed by the connection's WS_* `settings` resource. Like the theme store, the connection is
  // bound once (per-window stable). Declarations come from app metadata (registered in an effect below);
  // persisted global/app values load once connected. Its dialog opens from the topbar `Settings…` button.
  const topbarLabelStyle =
    useSetting<LabelStyle | undefined>(chromeAccessor, 'chrome.topbar.labelStyle') ?? 'both';
  const menubarLabelStyle =
    useSetting<LabelStyle | undefined>(chromeAccessor, 'chrome.menubar.labelStyle') ?? 'both';
  // Theme + density selection persist as GLOBAL settings (#89). The switcher writes them; the SETTING is the
  // single authority — these effects apply the effective value to the engine (on load, on a local change,
  // and on a cross-window sync) and mirror it into the localStorage fast-path for the next boot. Gated on
  // settingsLoaded so the pre-load default doesn't override the cache-seeded selection.
  const themeColor = useSetting<string | undefined>(chromeAccessor, 'theme.color');
  const themeDensity = useSetting<string | undefined>(chromeAccessor, 'theme.density');
  useEffect(() => {
    if (!settingsLoaded || themeColor === undefined) {
      return;
    }
    engine.setColorTheme(themeColor);
    writeThemePreference('color', themeColor);
  }, [engine, themeColor, settingsLoaded]);
  useEffect(() => {
    if (!settingsLoaded || themeDensity === undefined) {
      return;
    }
    engine.setDensity(themeDensity);
    writeThemePreference('density', themeDensity);
  }, [engine, themeDensity, settingsLoaded]);
  // The single shared per-window frame loop (data-layer.md §"rAF flush scheduler", issue #22): every
  // panel's PanelStore flush and every chart paint registers as a cohort member and runs off this one
  // rAF, which sheds load by cohort-skipping under a sustained over-budget streak. Pure (no connection
  // subscription), so it's constructed once like the ThemeEngine — and, like it, takes NO disposal
  // effect: a disposal effect over a `useState`-held singleton would, under StrictMode's mount→unmount→
  // remount, permanently `dispose()` the one instance React keeps (irreversible), freezing the data
  // plane. None is needed: the scheduler self-quiesces (no pending member ⇒ no rAF), each view's
  // teardown calls `member.dispose()`, and a frame already queued at unmount finds no live members, so
  // it no-ops and does not reschedule — no leak.
  const [frames] = useState(() => createFrameScheduler());
  // Only the setter is needed: bumping it re-renders so the inline AntD/dockview derivation re-reads
  // the engine's freshly-resolved tokens on a theme switch.
  const [, setThemeTick] = useState(0);
  useEffect(() => {
    // Fail-closed (#88): a cyclic app theme is skipped, not crashed. Surface it so an app author sees why
    // their theme didn't take (the shell keeps booting on the built-in base + the app's valid themes).
    const skipped = engine.registerThemes(model.themes);
    for (const s of skipped) {
      console.warn(`[app-shell] skipped unresolvable app theme "${s.id}": ${s.reason}`);
    }
    engine.applyTo(document.documentElement.style);
    // Form controls do not inherit `font-family` (#225) — one rule covers every raw control.
    injectBaseStyles();
    const offChange = engine.onChange(() => {
      setThemeTick((t) => t + 1);
    });
    return () => {
      offChange();
    };
  }, [engine, model.themes]);
  // Pull the user's saved themes once a session is up so the picker + editor list them (theme-engine.md
  // loadUserThemes). Runs on (re)connect — a load before the socket is up would just time out; retrying
  // on the next 'connected' covers a first-load failure without leaving the picker permanently bare.
  useEffect(() => {
    let loaded = false;
    const load = (): void => {
      if (loaded) {
        return;
      }
      loaded = true;
      void engine
        .loadUserThemes()
        .then((skipped) => {
          // A saved theme the engine refused (a cycle, or a token the #310 rule refuses) would vanish
          // from the picker silently; say why. UNCOVERED by a test (logging); the engine's skipped list is.
          for (const s of skipped) {
            console.warn(`[app-shell] skipped saved theme "${s.id}": ${s.reason}`);
          }
        })
        .catch(() => {
          loaded = false; // allow a retry on the next connect
        });
    };
    if (connection.status().state === 'connected') {
      load();
    }
    return connection.onStatus((s) => {
      if (s.state === 'connected') {
        load();
      }
    });
  }, [engine, connection]);
  // Register the app's setting declarations (metadata-sourced), re-applying on a live METADATA_UPDATE
  // (setMetadataDeclarations replaces the prior metadata set + revalidates stored values). Runs before the
  // load effect below (declared first) so load-validation sees the declarations.
  useEffect(() => {
    settingsService.setMetadataDeclarations(model.settings);
  }, [settingsService, model.settings]);
  // Each panel's declared setting defaults (`settingDefaults`, ADR-0045 D7, #273), beneath every user scope.
  useEffect(() => {
    settingsService.setPanelDefaults(panelSettingDefaults(model.panels));
  }, [settingsService, model.panels]);
  // Pull the user's persisted global/app settings once a session is up (mirrors the user-theme load): a
  // load before the socket is up would just time out; retrying on the next 'connected' covers a first-load
  // failure without leaving the dialog showing only defaults.
  useEffect(() => {
    let loaded = false;
    const load = (): void => {
      if (loaded) {
        return;
      }
      loaded = true;
      settingsService
        .load()
        .then(() => {
          // Persisted settings are now in the cascade: allow the theme apply-effects to take over from the
          // localStorage fast-path (#89) so the server value wins. Before this, applying the not-yet-loaded
          // DEFAULT would clobber the cache-seeded engine with the app default and flash.
          setSettingsLoaded(true);
        })
        .catch(() => {
          loaded = false; // allow a retry on the next connect
        });
    };
    if (connection.status().state === 'connected') {
      load();
    }
    return connection.onStatus((s) => {
      if (s.state === 'connected') {
        load();
      }
    });
  }, [settingsService, connection]);
  // Own the settings service's cross-window live-sync subscription (#99) in an effect: the setup
  // subscribes and the returned cleanup unsubscribes, so a StrictMode remount re-subscribes cleanly (a
  // subscribe held only in the service constructor would be dropped by the cleanup and never restored).
  useEffect(() => settingsService.connectExternalSync(), [settingsService]);
  // One command tracker per window (forms-engine.md): every form panel submits through it. Created in an
  // effect (not useMemo) so its connection subscription is owned by the same lifecycle that closes it —
  // a StrictMode double-invoke or a connection change can't leak a subscribed-but-never-closed tracker.
  const trackerRef = useRef<CommandTracker | null>(null);
  useEffect(() => {
    const created = new CommandTracker(connection);
    trackerRef.current = created;
    return () => {
      created.close();
      if (trackerRef.current === created) {
        trackerRef.current = null;
      }
    };
  }, [connection]);
  // One notification runtime per window (notification-center.md): server NOTIFICATION frames flow into
  // the store, the toast presenter, and the sound engine. Toasts show only in the focused window
  // (best-effort document.hasFocus() — exact-once cross-window election is deferred).
  const notificationRef = useRef<NotificationRuntime | null>(null);
  // The latest sound declarations, so a runtime recreated on a connection change is seeded with them
  // (not reset to none until the next metadata update). Maintained by the model effect below.
  const soundsRef = useRef(model.sounds);
  // Key the runtime effect on the backend identities (not the wrapper object) so a parent re-render
  // passing a fresh `notificationBackends` literal can't churn the runtime; undefined in production.
  const injectedNotifier = notificationBackends?.notifier;
  const injectedPlayer = notificationBackends?.player;
  // Hoisted (not inlined in the runtime effect) so the popup-block fallback (dialogs.md §window)
  // can raise its client notification through the same toast surface.
  const toastNotifier = useMemo(
    () => injectedNotifier ?? createAntdToastNotifier(),
    [injectedNotifier]
  );
  useEffect(() => {
    const runtime = createNotificationRuntime({
      source: connection,
      notifier: toastNotifier,
      player: injectedPlayer ?? createAudioContextPlayer(),
      sounds: soundsRef.current,
      isFocused: () => (typeof document === 'undefined' ? true : document.hasFocus()),
      openPanel: () => {
        openViewRef.current(NOTIFICATIONS_PANEL_ID);
      },
    });
    notificationRef.current = runtime;
    return () => {
      runtime.dispose();
      if (notificationRef.current === runtime) {
        notificationRef.current = null;
      }
    };
  }, [connection, toastNotifier, injectedPlayer]);
  // Adopt metadata sound declarations live (a metadata update can change the sound map), and keep the
  // seed ref current for a future runtime recreation.
  useEffect(() => {
    soundsRef.current = model.sounds;
    notificationRef.current?.sound.map.configure(model.sounds);
  }, [model]);

  // Apply the framework-emitted `sound.<eventClass>` overrides to the sound map (ADR-0027, #145).
  //
  // Two things this has to get right, both of which fail silently:
  //
  //  - An EXPLICIT initial apply. `SettingsService.onChange` fires on change, not on subscribe, so a
  //    subscription alone would leave every stored override unapplied until the user next touched
  //    one — the feature would look wired and do nothing, which is the bug #145 is about.
  //  - Re-applying on runtime RECREATION. The effect above is keyed on the connection, so a
  //    reconnect builds a brand-new SoundMap seeded from declarations only and every override is
  //    gone. (`map.configure()` is safe by contrast: it clears only the declarations, leaving the
  //    override map untouched — verified against sound-map.ts rather than assumed.)
  //
  // Keyed on the SAME dependencies as the runtime effect above, so it re-runs whenever the runtime is
  // rebuilt — effects run in declaration order, and this one is declared after it, so it always sees
  // the new map. Plus `model.sounds`, so a newly-declared class picks up an override set earlier.
  useEffect(() => {
    const apply = (): void => {
      const map = notificationRef.current?.sound.map;
      if (map === undefined) {
        return;
      }
      for (const declaration of soundsRef.current) {
        // Read through the APP-scoped accessor, not the global one: these settings declare
        // `['global','app']`, and an accessor with an empty context skips the app scope entirely — a
        // value saved on the App tab would persist, display, and never play.
        const id = `sound.${declaration.eventClass}`;
        const stored = chromeAccessor.get<unknown>(id);
        // Undefined means no override at any scope — the declaration stands.
        map.setOverride(declaration.eventClass, typeof stored === 'string' ? stored : undefined);
      }
    };
    apply();
    return settingsService.onChange(apply);
  }, [settingsService, chromeAccessor, model.sounds, connection, toastNotifier, injectedPlayer]);
  const controllerRef = useRef<LayoutController | undefined>(undefined);
  // The chrome is clickable before Dockview's onReady wires the controller; queue views requested in
  // that window and flush them once it is ready, so an eager first click is never silently dropped.
  const pendingViewsRef = useRef<string[]>([]);
  const saveTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const offChangeRef = useRef<(() => void) | undefined>(undefined);
  const offWillDragRef = useRef<(() => void) | undefined>(undefined);
  // True while restore() is replacing the dock tree, so its synchronous onChange events don't autosave
  // the layout we're restoring back over itself.
  const restoringRef = useRef(false);
  // False until the initial workspace load resolves (or fails). Autosave is suppressed until then, so a
  // change in the load window (e.g. an eager open) can't overwrite the saved document with empty state
  // before we've had the chance to restore it.
  const loadSettledRef = useRef(false);
  // Set when the shell unmounts so a late workspaces.load() resolution can't touch a torn-down layout.
  const disposedRef = useRef(false);
  // The shell root, used to publish a "last saved revision" data attribute (a save signal for tests
  // and a hook for a future save indicator).
  const rootRef = useRef<HTMLDivElement>(null);
  // Per-panel view state (sort now; column layout/expansion in later grid-v2 slices), keyed by panel
  // id. Serialized into the workspace envelope and handed back to each panel at mount via its PanelHost.
  const viewStateRef = useRef<Map<string, unknown>>(new Map());
  // Framework-owned per-panel state (ADR-0016): the link channel, keyed by panelId (NOT viewKey — a
  // panel's channel is one regardless of how many views it hosts). Serialized alongside viewState in
  // the workspace envelope; never inside a view's own viewState.
  // A stable (never-reassigned) map held via useState so it's readable during render without a ref —
  // it's not reactive UI state (tabs observe it through the membership's own subscribers), just a
  // mutable container the membership + serialize/restore share. Keyed by panelId.
  // Cross-window move v1 (layout-manager.md; #58 item 1). `adoption` is non-null when THIS window
  // was opened to adopt a moved panel (#swpWindow…): it then skips the entire boot layout path
  // (restore AND default seeding) and suppresses autosave — the persisted document is still
  // single-window (ephemeral secondary; #34). Source side: pending moves keyed by adoptId, each
  // holding the capture until the target's `panelAdopted` commits the removal (or the timeout
  // reopens the panel) — autosave is suspended while any move is pending (transactional).
  const [adoption] = useState(() =>
    typeof location === 'undefined' ? null : readWindowDirectives(location.hash)
  );
  const [restoreKey] = useState(() =>
    typeof location === 'undefined' ? null : readRestoreDirective(location.hash)
  );
  // The restore prompt (OQ5's decided default): saved-but-not-live windows offered per-window;
  // a Reopen click is a user gesture (popup-safe); Dismiss tombstones the fragment (pruned on
  // the next save UNLESS the window comes alive again first — layout-manager.md v2).
  const [restorables, setRestorables] = useState<{ key: string; panelCount: number }[]>([]);
  const dismissedKeysRef = useRef<Set<string>>(new Set());
  const pendingMovesRef = useRef<
    Map<string, { capture: MoveCapture; timer?: ReturnType<typeof setTimeout> }>
  >(new Map());
  const adoptedRef = useRef(false);
  const announceTimerRef = useRef<ReturnType<typeof setInterval> | undefined>(undefined);
  const announceGiveUpRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  // Multi-window v2 (layout-manager.md; #34): this window's saved-window identity (w-main for the
  // lock-granted main window; a minted UUID for scratch/adopted secondaries), its lock-minted
  // incarnation epoch + fragment seq, the live mirror of OTHER windows' fragments, whether THIS
  // window currently holds the saver lock, and the last document parse (the saver's retained
  // fragments come from the DOCUMENT, not memory — re-loaded on accession).
  const savedKeyRef = useRef<string | undefined>(undefined);
  const windowEpochRef = useRef(0);
  /** The held identity-claim release (main/scratch/adopted) — released on unmount (Codex !284). */
  const identityReleaseRef = useRef<(() => void) | undefined>(undefined);
  /** One WS_PUT at a time: a change landing mid-save marks dirty; ONE follow-up runs on settle. */
  const saveInFlightRef = useRef(false);
  const saveDirtyRef = useRef(false);
  /** Merge inputs changed before the load settled — drained into a save once it does. */
  const mergePendingRef = useRef(false);
  // Stable indirection for effects that must not re-run on callback identity churn (the saver
  // lock must be requested exactly once; re-running the effect would abandon + re-queue it).
  const publishFragmentRef = useRef<() => void>(() => undefined);
  const scheduleMergeSaveRef = useRef<() => void>(() => undefined);
  const beginPanelDragRef = useRef<
    (panelId: string, nativeEvent: DragEvent | PointerEvent) => void
  >(() => undefined);
  // End-of-drag logic, ref-indirected so the per-drag source-node dragend listener (bound in
  // beginPanelDrag — see issue #103) always reaches the CURRENT handler.
  const endActiveDragRef = useRef<(dragId: string) => void>(() => undefined);
  const fragmentSeqRef = useRef(0);
  const mirrorRef = useRef(new WindowMirror());
  /** Move-target menu subscribers (panel tabs), notified on live-registry changes (slice 3). */
  const targetListenersRef = useRef<Set<() => void>>(new Set());
  /** Direct-move adoptions already applied (idempotency: a re-sent panelOpen only re-acks). */
  const processedAdoptsRef = useRef<Set<string>>(new Set());
  /**
   * Redraw the surfaces that RENDER the live window set rather than subscribing to it (#119).
   *
   * The tabs' move control subscribes; the framework's "Move to window…" reads its options during
   * render, like every other dropdown, so a window opening or closing has to bring its surfaces back
   * or the list keeps offering a window that is gone. The move transaction survives that either way
   * — an unadopted panel reopens where it was after `MOVE_TIMEOUT_MS` — but a menu that lists a dead
   * window is a ten-second wait presented as a choice.
   */
  const [, redrawMoveTargets] = useReducer((n: number) => n + 1, 0);
  /** Observe registry-mirror changes (a window opened, closed, or republished its fragment). */
  const subscribeTargetListeners = useCallback((cb: () => void): (() => void) => {
    targetListenersRef.current.add(cb);
    return () => {
      targetListenersRef.current.delete(cb);
    };
  }, []);
  const notifyTargetListeners = useCallback((): void => {
    for (const cb of targetListenersRef.current) {
      cb();
    }
    redrawMoveTargets();
  }, []);
  // Cross-window tab drag (#102). SOURCE state: the active (or just-ended, within the grace)
  // drag — `lastBeatMs` throttles the heartbeat re-broadcast, `consumed` makes drop acceptance
  // single-consumer — and a drop that arrived before the native dragend (executed after it —
  // never close a Dockview tab while Dockview still owns the native drag cleanup). TARGET
  // state: the foreign drag's overlay {sourceWindowId, dragId} with its lease timer.
  const activeDragRef = useRef<
    | {
        dragId: string;
        panelId: string;
        lastBeatMs: number;
        endedAtMs?: number;
        consumed?: boolean;
      }
    | undefined
  >(undefined);
  const pendingDropRef = useRef<
    | {
        dragId: string;
        panelId: string;
        targetWindowId: string;
        fallback: ReturnType<typeof setTimeout>;
      }
    | undefined
  >(undefined);
  const [dragOverlay, setDragOverlay] = useState<{
    sourceWindowId: string;
    dragId: string;
    panelId: string;
    title: string;
  } | null>(null);
  // The overlay mirrored into a ref: the message handlers decide the single-slot arbitration
  // (overlayDecision) synchronously against the CURRENT overlay, which React state can't give
  // them — every write goes through setOverlay/clearDragOverlay so ref and state never split.
  const dragOverlayRef = useRef<typeof dragOverlay>(null);
  const overlayTtlRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const clearDragOverlay = useCallback((): void => {
    if (overlayTtlRef.current !== undefined) {
      clearTimeout(overlayTtlRef.current);
      overlayTtlRef.current = undefined;
    }
    dragOverlayRef.current = null;
    setDragOverlay(null);
  }, []);
  // ---- Pick mode (ADR-0031 slice 5) ------------------------------------------------------------
  //
  // The same shape as the drag above, and deliberately so: one overlay slot per window arbitrated by
  // `pickOverlayDecision`, a lease the heartbeat renews, and identity from the host stamp. The
  // REQUESTER's own overlay goes through the same slot stamped with its own window id — `windowBroadcast`
  // excludes the sender, and the common case is linking two panels in ONE window, so a shell that
  // wired only the broadcast path would ship a picker that works across windows and does nothing in
  // the one you are looking at. Using the same slot is also what makes "a second pick supersedes
  // this one" fire in the window that started the first.
  const [pickOverlay, setPickOverlay] = useState<{
    sourceWindowId: string;
    pickId: string;
    panelId: string;
    /** True when THIS window started the pick — it gets focus and modal semantics; others do not. */
    own: boolean;
  } | null>(null);
  const pickOverlayRef = useRef<typeof pickOverlay>(null);
  const pickTtlRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const pickEscapeRef = useRef<(() => void) | undefined>(undefined);
  /**
   * Picks this window has seen END, so an in-flight heartbeat cannot resurrect one.
   *
   * `end` is authoritative, but it races the beat: the requester can have broadcast a `start{beat}`
   * microseconds before it processed the cancel, and that beat arrives AFTER every window cleared.
   * `pickOverlayDecision` installs a beat into an empty slot by design — that is what lets a window
   * opened mid-pick join — so the overlay comes back up with no owner, and only the 15s lease takes
   * it down. The user pressed Cancel and got the overlay back for fifteen seconds.
   *
   * Bounded by the lease: past `PICK_OVERLAY_TTL_MS` no in-flight beat for that pick can still be
   * relevant, so entries older than that are pruned on write and the map cannot grow.
   */
  const endedPicksRef = useRef<Map<string, number>>(new Map());
  /**
   * The pick THIS window is requesting. `instanceId` is the sink's identity captured at start: a
   * pick is user-paced, so the panel can close, reopen or move to another window before the reply
   * arrives, and re-checking the panel id alone cannot tell a survivor from a namesake. Writing to a
   * panel this window no longer owns would land in a `panelFramework` entry that the next save
   * prunes — a link that appears to work and silently vanishes.
   */
  const activePickRef = useRef<
    | {
        pickId: string;
        panelId: string;
        instanceId: string;
        beat: ReturnType<typeof setInterval>;
      }
    | undefined
  >(undefined);
  /** A refusal to show the user who CLICKED — the window that acted is the one owed an answer. */
  const [pickNotice, setPickNotice] = useState<string | null>(null);
  const clearPickOverlay = useCallback((): void => {
    if (pickTtlRef.current !== undefined) {
      clearTimeout(pickTtlRef.current);
      pickTtlRef.current = undefined;
    }
    // The escape layer is disposed on EVERY termination path, not just the Escape one: a layer left
    // on the stack swallows every later Escape in the app (escape-layers.ts's own warning).
    pickEscapeRef.current?.();
    pickEscapeRef.current = undefined;
    pickOverlayRef.current = null;
    setPickOverlay(null);
  }, []);
  /** Stop the pick this window is requesting, and tell everyone so their overlays fall. */
  const endOwnPickRef = useRef<() => void>(() => undefined);

  // Execute a validated drop: the EXISTING move transaction — every guarantee applies unchanged.
  const executeDropRef = useRef<(panelId: string, targetWindowId: string) => void>(() => undefined);
  const saverRef = useRef(false);
  const lastParsedRef = useRef<ParsedWorkspace | null>(null);
  const publishTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const registryScope = `${initialModel.app.id}:${DEFAULT_WORKSPACE_ID}`;
  // Defined ahead of the panel-mount builders so a panel's PanelHost.setViewState calls the real
  // scheduleSave directly (no ref indirection, no mount-time no-op window).
  // THIS window's saved-window fragment: dock tree + per-window view/framework state (pruned to
  // live panels) + advisory bounds (best-effort; never promised — layout-manager.md v2).
  const buildOwnWindow = useCallback((): WorkspaceWindow | null => {
    const controller = controllerRef.current;
    const key = savedKeyRef.current;
    if (!controller || key === undefined) {
      return null;
    }
    // Keys are `${panelId}/${viewId}` (a panel can host several views): prune by panel-id prefix.
    const live = new Set(controller.panels().map((panel) => panel.id));
    const viewState = Object.fromEntries(
      [...viewStateRef.current].filter(([stateKey]) => live.has(stateKey.split('/')[0] ?? stateKey))
    );
    // The in-memory entry IS the document shape since ADR-0028 (channel + panel-scope settings), so
    // this filters to live panels and no longer reshapes. Pruning to `live` is what discards a closed
    // panel's overrides along with its channel.
    const frameworkDoc: Record<string, PanelFramework> = Object.fromEntries(
      [...panelFramework].filter(([panelId]) => live.has(panelId))
    );
    const own: WorkspaceWindow = {
      key,
      layout: controller.serialize(),
      viewState,
      panelFramework: frameworkDoc,
    };
    if (typeof window !== 'undefined' && Number.isFinite(window.outerWidth)) {
      own.bounds = {
        x: window.screenX,
        y: window.screenY,
        w: window.outerWidth,
        h: window.outerHeight,
      };
    }
    return own;
  }, [panelFramework]);

  // Publish this window's fragment to the live registry (windowBroadcast). Suppressed while a
  // move is pending — a merge must never observe the panel in neither window (design gate).
  const publishFragment = useCallback((): void => {
    if (disposedRef.current || pendingMovesRef.current.size > 0 || windowEpochRef.current === 0) {
      return;
    }
    const own = buildOwnWindow();
    if (!own) {
      return;
    }
    fragmentSeqRef.current += 1;
    const fragment: WindowFragment = {
      savedKey: own.key,
      windowEpoch: windowEpochRef.current,
      seq: fragmentSeqRef.current,
      panelIds: controllerRef.current?.panels().map((panel) => panel.id) ?? [],
      layout: own.layout,
      viewState: own.viewState,
      panelFramework: own.panelFramework,
      bounds: own.bounds,
    };
    connection.broadcastToWindows({ swpRegistry: 'fragment', scope: registryScope, fragment });
  }, [buildOwnWindow, connection, registryScope]);

  const saveWorkspace = useCallback((): void => {
    // Only the saver-lock holder writes the document (layout-manager.md v2); a debounce timer
    // armed before a move became pending must not persist the removal pre-ack (Codex !283).
    if (!saverRef.current || pendingMovesRef.current.size > 0) {
      return;
    }
    const own = buildOwnWindow();
    if (!own) {
      return;
    }
    // Merge: own fragment + the latest live fragment per saved key + the RETAINED fragments of
    // saved-but-not-live windows (from the last DOCUMENT parse — re-loaded on saver accession).
    const liveFragments = mirrorRef.current.live().filter((f) => f.savedKey !== own.key);
    const liveKeys = new Set([own.key, ...liveFragments.map((f) => f.savedKey)]);
    const retained = (lastParsedRef.current?.windows ?? []).filter(
      (w) =>
        !liveKeys.has(w.key) &&
        !dismissedKeysRef.current.has(w.key) &&
        // PRUNE a non-main window that holds NOTHING AT ALL (#171). A secondary that is opened,
        // left empty and closed leaves a legitimate zero-panel fragment, and retaining it forever
        // gives the user a saved window they can neither restore usefully nor get rid of:
        // `dismissWindow` is only reachable from the restore prompt, and the prompt does not offer
        // an empty entry. Hiding it there without pruning here is the wrong half — the document
        // would accumulate one such entry per empty-window session and re-serialise it on every
        // save.
        //
        // "Nothing at all" is deliberately stricter than "no panels": a closed window's retained
        // entry can carry `panelFramework` — instance ids and the link edges pointing at them —
        // with an empty `layout`, and that state is exactly what the cut/replay protocol reads
        // while the window is away. Pruning on panel count alone deleted it (four saver tests
        // caught this, correctly).
        //
        // `w-main` is exempt regardless: an intentionally empty main workspace is honoured on
        // restore — it is what stops a cleared layout being re-seeded with first-run defaults — so
        // pruning it would change a documented behaviour rather than clean up after one.
        (w.key === MAIN_WINDOW_KEY ||
          countPanels(w.layout) > 0 ||
          Object.keys(w.panelFramework).length > 0 ||
          Object.keys(w.viewState).length > 0)
    );
    const windows: WorkspaceWindow[] = [
      own,
      ...liveFragments.map((f) => {
        const entry: WorkspaceWindow = {
          key: f.savedKey,
          layout: f.layout,
          viewState: f.viewState,
          panelFramework: f.panelFramework,
        };
        if (f.bounds) {
          entry.bounds = f.bounds;
        }
        return entry;
      }),
      ...retained,
    ];
    // Replay outstanding cuts over the RETAINED fragments (ADR-0031) — the half of unlink-all with
    // nobody to receive it. A live window applied its cut on receipt; a saved-but-not-live one has no
    // listener, and its fragment flows through this merge untouched, restoring the link the moment it
    // reopens.
    //
    // RETAINED ONLY. Applying it to `own` and to live peers as well was silent data loss: nothing
    // discharges a cut but its TTL, so a re-link made inside that window — which the picker actively
    // offers, the source no longer being followed — was stripped out of the very save that should
    // have persisted it, with a `panel.unlink` audit for an edge nobody cut, repeated on every merge
    // until the TTL expired. The live map kept showing the link, so the divergence was invisible
    // until a reload. Scoping it here is the correct domain rather than a workaround: a retained
    // window is not running, so it CANNOT hold a post-cut edge, and it is the only place the
    // broadcast could not reach.
    //
    // The write lands on the retained object itself, which is also `lastParsedRef`'s: applying a cut
    // once makes it stick, so the audit fires once rather than on every merge until the TTL.
    const now = Date.now();
    for (const [instanceId, cut] of [...pendingCutsRef.current]) {
      if (now - cut.at > LINK_CUT_TTL_MS) {
        pendingCutsRef.current.delete(instanceId);
      }
    }
    // Accumulated on a REF, not a local. The replay mutates the retained object in place, so the
    // strip has already landed by the time this function can bail at the in-flight check below — and
    // a later save then serializes it while finding nothing left to re-audit ("already stripped ⇒
    // nothing to audit" cannot tell "audited last time" from "never audited"). A local would drop the
    // trail on exactly the path where the write still happens, which is the routine one: saves
    // overlap by design.
    if (pendingCutsRef.current.size > 0) {
      for (const window of retained) {
        for (const [panelId, entry] of Object.entries(window.panelFramework)) {
          const sources = entry.linkSources;
          if (sources === undefined) {
            continue;
          }
          const kept = sources.filter((id) => !pendingCutsRef.current.has(id));
          if (kept.length === sources.length) {
            continue;
          }
          window.panelFramework = {
            ...window.panelFramework,
            [panelId]: kept.length > 0 ? { ...entry, linkSources: kept } : omitSources(entry),
          };
          for (const gone of sources.filter((id) => pendingCutsRef.current.has(id))) {
            const by = pendingCutsRef.current.get(gone)?.by;
            if (by !== undefined) {
              pendingCutAuditsRef.current.push({ panelId, source: gone, by, window: window.key });
            }
          }
        }
      }
    }

    // Prune dead edges, HERE and only here (ADR-0031). Pruning needs the union of every instance the
    // workspace holds — live windows and saved-but-not-live ones alike — and the merge is the one
    // place that union exists by construction. A live window cannot do it: an adopted or scratch
    // secondary never loads a document, so its retained set is empty and it would delete every edge
    // whose source lives in a window that is merely closed.
    //
    // A peer that republishes an unpruned map is not an oscillation: its dead edge does nothing, the
    // next merge prunes it again, and the peer gets the pruned version on its next load.
    const knownInstances = new Set<string>();
    for (const window of windows) {
      for (const entry of Object.values(window.panelFramework)) {
        if (entry.instanceId !== undefined) {
          knownInstances.add(entry.instanceId);
        }
      }
    }
    // Prune only an instance that was ALSO missing at the previous merge, and never while a move is
    // in flight. Absence is not evidence on its own: a window that has not yet published its
    // fragment, a restore still in progress, a panel mid-move — each looks exactly like "that source
    // is gone for good" for one merge, and the cost of believing it is deleting a relation the user
    // still has. Requiring two consecutive merges costs one save's latency and removes every
    // transient. (Measured the hard way: without it, reopening a saved window dropped its links,
    // because the first merge after boot ran before the main window's own panels were restored.)
    const missingNow = new Set<string>();
    for (const window of windows) {
      for (const entry of Object.values(window.panelFramework)) {
        for (const source of entry.linkSources ?? []) {
          if (!knownInstances.has(source)) {
            missingNow.add(source);
          }
        }
      }
    }
    // No `pendingMovesRef` branch here: `saveWorkspace` already returned above when a move is
    // pending, so it could never have been taken — a guard that cannot fire reads exactly like one
    // that passes. (The map is per-window anyway, so it never saw a peer's move.)
    const prunable = new Set([...missingNow].filter((id) => missingLastMergeRef.current.has(id)));
    missingLastMergeRef.current = missingNow;
    for (const window of windows) {
      for (const [panelId, entry] of Object.entries(window.panelFramework)) {
        const sources = entry.linkSources;
        if (sources === undefined) {
          continue;
        }
        const kept = sources.filter((id) => !prunable.has(id));
        if (kept.length !== sources.length) {
          window.panelFramework = {
            ...window.panelFramework,
            [panelId]: kept.length > 0 ? { ...entry, linkSources: kept } : omitSources(entry),
          };
        }
      }
    }
    // Main first, for stable/readable documents (restore looks the main window up by key anyway).
    windows.sort((a, b) => (a.key === MAIN_WINDOW_KEY ? -1 : b.key === MAIN_WINDOW_KEY ? 1 : 0));
    if (saveInFlightRef.current) {
      saveDirtyRef.current = true; // a save is out — run exactly one follow-up when it settles
      return;
    }
    saveInFlightRef.current = true;
    // Settle in BOTH branches (Codex !284 round 2): a rejected save (wsError/timeout/expiry)
    // must not wedge saveInFlight forever; the dirty follow-up is disposed-guarded.
    const settleSave = (): void => {
      saveInFlightRef.current = false;
      if (saveDirtyRef.current) {
        saveDirtyRef.current = false;
        if (!disposedRef.current) {
          scheduleMergeSaveRef.current(); // merge inputs moved mid-save — one follow-up
        }
      }
    };
    // Claim the pending cut audits for THIS save, at the moment its document is fixed. Draining them
    // in the `.then` instead attributed them to whichever save resolved next: a save already in
    // flight carries a PRE-cut document, so its success emitted `panel.unlink` for edges that
    // document does not contain — and if the follow-up never landed, permanently. They go back on
    // failure, so a rejected write leaves the trail owed rather than spent.
    const claimedCutAudits = pendingCutAuditsRef.current;
    pendingCutAuditsRef.current = [];
    const document = serializeWorkspace(windows);
    void connection.workspaces
      .save(workspaceDocId, DEFAULT_WORKSPACE_NAME, document)
      .then((stored) => {
        settleSave();
        // Publish the saved revision as a data attribute — a deterministic signal that a save reached
        // the server (used by the e2e; a hook for a future save indicator). Skip if rejected/unmounted.
        if (stored && !disposedRef.current && rootRef.current) {
          rootRef.current.dataset.workspaceSavedRevision = String(stored.revision);
        }
        if (stored) {
          // What we just wrote IS the latest document — keep the retained set current without a re-load.
          lastParsedRef.current = { windows };
          connection.recordAction('workspace.save', {
            detail: { id: workspaceDocId, revision: stored.revision },
          });
          // Emitted only for a write that LANDED, and only for the one that carried them. The rule
          // the settings toggle already follows: the runtime has to be honest about a write it did
          // not make, and about one it did.
          for (const audit of claimedCutAudits) {
            connection.recordAction('panel.unlink', {
              panelId: audit.panelId,
              detail: { source: audit.source, by: audit.by, window: audit.window },
            });
          }
        } else {
          // A save that resolved without storing did not land either: the audits are still owed.
          pendingCutAuditsRef.current.unshift(...claimedCutAudits);
        }
      })
      .catch(() => {
        // The write did not land, so the audits it claimed are still owed: hand them back for the
        // save that eventually carries them.
        pendingCutAuditsRef.current.unshift(...claimedCutAudits);
        settleSave(); // failed save: un-wedge; the next change (or dirty follow-up) retries
      });
  }, [connection, buildOwnWindow]);

  // Persist a state change (layout-manager.md v2): EVERY window publishes its fragment to the
  // live registry (debounced); the saver-lock holder ADDITIONALLY writes the merged document.
  // Suppressed while restoring (saving the restore back over itself), before the initial role/
  // load settles, and while a cross-window move is pending (removal commits only on ack).
  // Returns whether a save was actually scheduled. Callers that must not LOSE the change they are
  // reacting to need that answer: a suppressed call is not a deferred one, and there is no dirty bit
  // to replay (ADR-0028 — a panel setting written during the boot window was consumed and never
  // written).
  const scheduleSave = useCallback((): boolean => {
    if (restoringRef.current || !loadSettledRef.current || pendingMovesRef.current.size > 0) {
      return false;
    }
    if (publishTimerRef.current !== undefined) {
      clearTimeout(publishTimerRef.current);
    }
    publishTimerRef.current = setTimeout(publishFragment, AUTOSAVE_DEBOUNCE_MS);
    if (!saverRef.current) {
      return true; // published to the registry; the merged write belongs to the lock holder
    }
    if (saveTimerRef.current !== undefined) {
      clearTimeout(saveTimerRef.current);
    }
    saveTimerRef.current = setTimeout(saveWorkspace, AUTOSAVE_DEBOUNCE_MS);
    return true;
  }, [saveWorkspace, publishFragment]);
  useEffect(() => {
    scheduleSaveRef.current = scheduleSave;
  }, [scheduleSave]);

  /**
   * One view's kept link values (ADR-0050 D4), as framework state of its panel. `stored` is read once,
   * at mount; `write` rebuilds the panel's whole `linkKept` from what the panel DECLARES (pruning views
   * it no longer has) under D3's bounds, and schedules a save. It UPDATES an existing framework entry
   * and never creates one: a targeted replay can reach a view after its closed panel's entry was
   * reconciled away, and a created entry would hand a reopened panel the closed one's state.
   */
  /**
   * A form's two shell ports (ADR-0055 D6/D8): closing its panel, and raising a notification. Refs, read
   * at call time, so a view mounted before the controller or the notification runtime still reaches them.
   */
  const formHostPorts = useCallback(
    (panelId: string) => ({
      close: () => {
        controllerRef.current?.closePanel(panelId);
      },
      notify: (notice: FormNotice) => {
        notificationRef.current?.center.raise(notice);
      },
    }),
    []
  );

  const keptPortFor = useCallback(
    (panelId: string, viewId: string | undefined): KeptPort | undefined =>
      viewId === undefined
        ? undefined
        : createKeptPort(
            panelFramework,
            panelId,
            viewId,
            () => {
              const panel = modelRef.current.panels.get(panelId);
              return panel !== undefined ? declaredKeepOf(panel) : new Map();
            },
            () => {
              scheduleSaveRef.current();
            }
          ),
    [panelFramework]
  );

  /**
   * Persist identities minted by a restore (ADR-0031), once there is something that can persist them.
   *
   * A boot restore mints before the load has settled and usually before this window holds the saver
   * role, and only the saver writes the document — so the mint is the one restore-time state change
   * with nothing else to ride along on. Left unpaid, a workspace nobody touches re-mints every panel
   * on every load: links would survive one reload and break on the next, which is far harder to read
   * than never working at all. A window that never becomes the saver keeps the debt, and that is
   * correct — the saver merges the ids out of this window's published fragment.
   */
  const flushMintedIds = useCallback((): void => {
    if (!mintedIdsUnsavedRef.current || !saverRef.current) {
      return;
    }
    if (scheduleSaveRef.current()) {
      mintedIdsUnsavedRef.current = false;
    }
  }, []);
  useEffect(() => {
    flushMintedIdsRef.current = flushMintedIds;
  }, [flushMintedIds]);

  // Persist a panel-scope settings write (ADR-0028). The store only mutates the framework map — it
  // deliberately knows nothing about React — so the save is scheduled here, the same way a link
  // change is. Gated on a signature so a global/app write, which fires this too, does not rewrite an
  // unchanged workspace document on every keystroke.
  //
  // Sampled on a MICROTASK, not inline: `SettingsService.write()` notifies listeners BEFORE awaiting
  // `store.save()`, so reading the map here synchronously sees the state from before the store wrote
  // — an unchanged signature, no save scheduled, and the override lost on the next reload. (This is
  // not theoretical: it survived a manual round-trip check only because some unrelated event happened
  // to schedule a save inside the debounce window.) The microtask runs after the store's synchronous
  // mutation, so the signature it reads is the one that matters.
  const panelSignatureRef = useRef<string>('');
  const syncPanelSettingsSaveRef = useRef<() => void>(() => undefined);
  useEffect(() => {
    panelSignatureRef.current = panelSignature(panelFramework);
    const sync = (): void => {
      const next = panelSignature(panelFramework);
      if (next === panelSignatureRef.current) {
        return;
      }
      // Advance ONLY when the save was really scheduled. `scheduleSave` is suppressed during
      // restore, before the initial load settles, and while a move is pending — and a suppressed
      // call is not a deferred one. Advancing regardless would consume the change and leave the
      // override live in memory but never written.
      if (scheduleSaveRef.current()) {
        panelSignatureRef.current = next;
      }
    };
    syncPanelSettingsSaveRef.current = sync;
    // On a MICROTASK: `SettingsService.write()` notifies listeners BEFORE awaiting `store.save()`,
    // so reading the map synchronously here sees the state from before the store wrote.
    return settingsService.onChange(() => {
      queueMicrotask(sync);
    });
  }, [settingsService, panelFramework]);

  // The saver's merge-only schedule (no fragment re-publish): used when OTHER windows' registry
  // traffic changes what the merged document would contain.
  const scheduleMergeSave = useCallback((): void => {
    if (!saverRef.current) {
      return;
    }
    if (restoringRef.current || !loadSettledRef.current) {
      mergePendingRef.current = true; // don't DROP pre-settle merge input (e.g. an announce
      return; //                         reply racing boot) — drained by settleLoad()
    }
    if (saveTimerRef.current !== undefined) {
      clearTimeout(saveTimerRef.current);
    }
    saveTimerRef.current = setTimeout(saveWorkspace, AUTOSAVE_DEBOUNCE_MS);
  }, [saveWorkspace]);

  // Flip loadSettled and drain any merge input queued while the boot was unsettled.
  const settleLoad = useCallback((): void => {
    loadSettledRef.current = true;
    flushMintedIdsRef.current();
    // A panel setting written while saves were suppressed left its signature stale on purpose; now
    // that the gate is open, write it (ADR-0028).
    syncPanelSettingsSaveRef.current();
    if (mergePendingRef.current) {
      mergePendingRef.current = false;
      scheduleMergeSaveRef.current();
    }
  }, []);

  // The edge store (ADR-0031): the panel links this window owns, over the connection's bus and the
  // workspace's framework map. It joins/leaves the bus, persists the framework-owned panel state,
  // audits, and notifies whatever displays a link. Stable across renders; mutates panelFramework in
  // place (the same map the serialize/restore paths read). The tabs no longer DRIVE it — the
  // controls are framework actions in the panel header — they only display what it holds.
  const panelLinks = useMemo(
    () => createPanelLinks(connection, panelFramework),
    [connection, panelFramework]
  );

  /**
   * What the tab shows about a panel's links (ADR-0031): the TITLES of the panels it follows.
   *
   * Resolving an instance id to a title needs the live registry, because the source may be in
   * another window — so this lives here rather than in `panel-links.ts`, which knows only ids. A
   * source whose panel is not currently open resolves to nothing and is simply not named: the edge
   * is inert until that window comes back, and naming it would promise a relation that is not
   * currently doing anything.
   */
  const linkIndicator = useMemo(
    () => ({
      sourcesOf: (panelId: string): readonly string[] => {
        const byInstance = new Map<string, string>();
        for (const [id, entry] of panelFramework) {
          if (entry.instanceId !== undefined) {
            byInstance.set(entry.instanceId, id);
          }
        }
        for (const entry of mirrorRef.current.live()) {
          for (const [id, framework] of Object.entries(entry.panelFramework)) {
            if (framework.instanceId !== undefined) {
              byInstance.set(framework.instanceId, id);
            }
          }
        }
        return panelLinks
          .sources(panelId)
          .map((instanceId) => byInstance.get(instanceId))
          .map((sourcePanelId) =>
            sourcePanelId === undefined
              ? undefined
              : modelRef.current.panels.get(sourcePanelId)?.title
          )
          .filter((title): title is string => title !== undefined);
      },
      subscribe: (cb: (panelId: string) => void) => {
        // TWO sources of change, and the second is easy to miss: the edges themselves, and the
        // registry mirror that resolves a source instance to a TITLE. A panel whose source lives in
        // another window renders before that window's fragment arrives, so an indicator subscribed
        // only to the edges would draw nothing and never correct itself — which is exactly what a
        // cross-window move looks like from the moved panel's side.
        const offLinks = panelLinks.subscribe(cb);
        const offMirror = subscribeTargetListeners(() => {
          for (const panelId of panelFramework.keys()) {
            cb(panelId);
          }
        });
        return () => {
          offLinks();
          offMirror();
        };
      },
    }),
    [panelLinks, panelFramework, subscribeTargetListeners]
  );

  /**
   * The panels the by-name list offers in one panel's header (ADR-0031, #173).
   *
   * Read at render from the live registry, like every other framework-resolved list: the answer is
   * "which panels exist right now", and there is nothing to request and nothing to retain.
   */
  const linkCandidatesFor = useCallback(
    (panelId: string | undefined): ChoiceOption[] => {
      if (panelId === undefined) {
        return [];
      }
      const ownKey = savedKeyRef.current ?? MAIN_WINDOW_KEY;
      const sinkPanel = modelRef.current.panels.get(panelId);
      const windows = [
        {
          savedKey: ownKey,
          local: true,
          instances: Object.fromEntries(
            [...panelFramework].map(([id, entry]) => [id, entry.instanceId])
          ),
        },
        ...mirrorRef.current.live().map((fragment) => ({
          savedKey: fragment.savedKey,
          local: false,
          instances: Object.fromEntries(
            Object.entries(fragment.panelFramework).map(([id, entry]) => [id, entry.instanceId])
          ),
        })),
      ];
      const candidates = linkCandidates(windows, {
        ownInstanceId: panelFramework.get(panelId)?.instanceId,
        existingSources: panelLinks.sources(panelId),
        titleOf: (id) => modelRef.current.panels.get(id)?.title,
        // Capability is the INTERSECTION of what the source emits with what this sink consumes
        // (ADR-0032 §4), and each side is the union over that panel's VIEWS — linking is declared
        // per view, while candidates are panels. A source the model no longer declares emits
        // nothing, which is also what `titleOf` above has already dropped it for.
        emitsTypes: (id) => {
          const panel = modelRef.current.panels.get(id);
          return panel === undefined ? EMPTY_TYPES : panelEmitTypes(panel);
        },
        sinkConsumes: sinkPanel === undefined ? EMPTY_TYPES : panelConsumeTypes(sinkPanel),
        // The SAME naming rule the move picker uses, called rather than re-implemented: a copy of it
        // drifted within one MR (it dropped the `+N` tail, so two windows whose first two panels
        // matched produced the same suffix and the disambiguator stopped disambiguating).
        windowLabel: (savedKey) => {
          // The main window keeps its plain name here. The shared rule names a window by what it
          // HOLDS — right for a window picker, where that IS the label — but this composes as
          // "<panel title> — <window>", so the full form would read
          // "Prices — Main window — Prices, Watchlist +2": two dashes and the title twice.
          if (savedKey === MAIN_WINDOW_KEY) {
            return 'Main window';
          }
          const fragment = mirrorRef.current
            .live()
            .find((candidate) => candidate.savedKey === savedKey);
          return windowLabelFor(
            { windowId: '', savedKey, panelIds: fragment?.panelIds ?? [] },
            (id) => modelRef.current.panels.get(id)?.title
          );
        },
      });
      return candidates.map((candidate) => ({
        value: candidate.value,
        // The reason rides the LABEL and the option is genuinely unpickable. Folding the reason in
        // while leaving the row selectable would let the user draw a link that can never fire — and
        // with only an unlink-ALL control, the way out of that mistake is cutting every other link
        // on the panel.
        label:
          candidate.disabledReason === undefined
            ? candidate.label
            : `${candidate.label} (${candidate.disabledReason})`,
        separatorBefore: false,
        ...(candidate.disabledReason === undefined ? {} : { disabled: true }),
      }));
    },
    [panelFramework, panelLinks]
  );

  // Hand the settings service the panel-scope overrides currently in the framework map (ADR-0028).
  // `applyExternal` is the right door: it replaces a scope key's subset and re-notifies watchers,
  // which is exactly "these are the values for this panel now" — and it is what a cross-window
  // change already uses. Passing `[]` for a panel is therefore also how a prune clears it.
  const hydratePanelSettings = useCallback(
    (framework: Map<string, PanelFramework>): void => {
      for (const [panelId, entry] of framework) {
        settingsService.applyExternal(
          'panel',
          panelId,
          Object.entries(entry.settings ?? {}).map(([id, value]) => ({ id, value }))
        );
      }
    },
    [settingsService]
  );
  useEffect(() => {
    hydratePanelSettingsRef.current = hydratePanelSettings;
  }, [hydratePanelSettings]);
  // Persist on every link change: the picker's set() / a reconcile leaves no layout change to trigger
  // the autosave, so subscribe here (deferred — not during render) and schedule the workspace save.
  useEffect(
    () =>
      panelLinks.subscribe(() => {
        scheduleSave();
      }),
    [panelLinks, scheduleSave]
  );

  // Low-rate React panels (form, notification) render through THIS tree via a portal into a host element
  // their mount creates in the Dockview container (issue #49) — no per-panel React root, and they inherit
  // the shell's ConfigProvider (AntD theming). The registry (a stable external store) owns the (host, node)
  // set + the stale-unregister token guard; the shell subscribes and portals each entry below.
  const portalRegistry = useState(createPortalRegistry)[0];
  const portalMounts: ReadonlyMap<string, PortalEntry> = useSyncExternalStore(
    portalRegistry.subscribe,
    portalRegistry.getSnapshot
  );
  const mountPortal = portalRegistry.mountPortal;

  // Mounts the builtin notification panel over this window's store; a row's open-view action opens that
  // view. Stable (reads refs only), so it can be a dependency without churning openWith/resolveMount.
  const mountNotifications = useCallback(
    (container: HTMLElement): (() => void) => {
      const center = notificationRef.current?.center;
      if (!center) {
        container.textContent = 'Notifications are unavailable.';
        return () => undefined;
      }
      return mountNotificationPanel(
        container,
        center,
        NOTIFICATIONS_PANEL_ID,
        mountPortal,
        (action) => {
          if (action.type === 'open-view' && action.target) {
            openViewRef.current(action.target);
          }
        },
        engine // density-aware row height: refresh on a density switch, like the data grid (#91)
      );
    },
    [mountPortal, engine]
  );

  // Mount a panel's header surface (ADR-0019 Phase B, B3c): render the PanelHeaderBar for the panel's
  // scope through the portal seam (themed, hooks). Unlike the view toolbar it has no selection store to
  // watch — a panel-scope context is `{ app, panel }` — so it repaints only on a METADATA_UPDATE (the
  // re-render fn registered here). Reads modelRef so it never captures a stale registry.

  // One pending store for the shell: a data-backed toggle's in-flight state is keyed by
  // (surface, action, subject), so it survives the grid's own re-renders and every surface shares it
  // — the inline row column, the view toolbar, and the panel header alike.
  //
  // Declared HERE, above every surface that closes over it, rather than beside the other action
  // state further down: `mountViewToolbar` is defined earlier in this component and captures it, and
  // a `const` referenced by a closure defined before its declaration is a TDZ error waiting for the
  // first mount that happens to be synchronous. The lint caught it; the ordering is the fix.
  //
  // `useState`, not `useRef` — it is read during render to build the inline column, and the React
  // compiler lint forbids dereferencing a ref there.
  const [togglePending] = useState(() => new TogglePendingStore());

  // ONE builder for every surface's bound-toggle runtime. Five call sites assembling the same five
  // fields by hand is five chances to omit the tracker and ship a toggle that observes and cannot act.
  const boundRuntimeFor = useCallback(
    (surfaceKey: string): BoundToggleRuntime => ({
      connection,
      pending: togglePending,
      surfaceKey,
      tracker: () => trackerRef.current,
      command: (id) => modelRef.current.commands.get(id),
      onFailure: (message) => {
        notificationRef.current?.center.raise({
          severity: 'warning',
          title: 'Not applied',
          body: message,
        });
      },
    }),
    [connection, togglePending]
  );

  // A view's scoped actions, for the fold decision (#158). Reads `modelRef` so it never captures a
  // stale registry, exactly as the surfaces that render those actions do.
  /**
   * Panel id → title, read through the REF so a live metadata update renames what a mounted view
   * shows (the event log's `From` column). Stable identity: it closes over nothing that changes, so
   * adding it to the mount closures' deps cannot churn them.
   */
  const panelTitleOf = useCallback(
    (id: string): string | undefined => modelRef.current.panels.get(id)?.title,
    []
  );

  const viewToolbarActions = useCallback(
    (panelId: string, viewId: string): ScopedAction[] =>
      modelRef.current.actions.resolveWithScope({ kind: 'view', panelId, viewId }),
    []
  );

  const mountPanelHeader = useCallback(
    (
      panel: PanelModel,
      host: HTMLElement,
      foldedToolbarHost?: HTMLElement
    ): { dispose: () => void } => {
      const panelId = panel.id;
      // From the panel this header was MOUNTED with, not `modelRef.current` (ADR-0028 §5): a badged
      // panel keeps running its existing view tree, so its settings must follow the views on screen.
      // Computed once per mount and reused by every re-render — the types change only on a remount.
      const viewTypes = hostedViewTypes(panel);
      const portal = mountPortal(`${panelId}:panel-header`, host);
      const render = (): void => {
        const current = modelRef.current;
        portal.render(
          <PanelHeaderBar
            onSettingAction={(action, detail) => {
              connection.recordAction(action, { detail });
            }}
            actions={current.actions.resolveWithScope({ kind: 'panel', panelId })}
            appId={current.app.id}
            panelId={panelId}
            hostedViewTypes={viewTypes}
            settingsService={settingsService}
            bound={boundRuntimeFor(panelId)}
            {...(foldedToolbarHost === undefined ? {} : { foldedToolbarHost })}
            invoke={(action, ctx, choice) => {
              invokeActionRef.current(action, ctx, choice);
            }}
          />
        );
      };
      render();
      const rerenders = toolbarRerendersRef.current;
      rerenders.add(render);
      return {
        dispose: () => {
          rerenders.delete(render);
          portal.dispose();
        },
      };
    },
    // `boundRuntimeFor` belongs here: it closes over the CONNECTION, and a mounted surface that
    // kept an older factory would keep subscribing a bound toggle through a connection nobody is
    // listening to. The re-mount that a changed identity forces is the point, not a cost.
    [mountPortal, settingsService, boundRuntimeFor]
  );

  // Mount a view's action toolbar (ADR-0019 Phase B, B3b): render the ActionToolbar for the view's scope
  // through the portal seam (themed, hooks). The toolbar re-renders on selection change (its own store
  // subscription) and on a METADATA_UPDATE (the re-render fn registered here, fired by the effect below on
  // a model change) — reading modelRef so it never captures a stale registry. Stable (refs + stable deps).

  /** Why a refresh did not happen, in the words a user can act on. */
  function refreshMessage(outcome: RefreshResult): string {
    switch (outcome) {
      case 'rateLimited':
        return 'This data was re-read a moment ago. Try again shortly.';
      case 'sourceFailed':
        return 'The source could not be read. The rows shown are the previous ones.';
      case 'notRefreshable':
        return 'This view’s data is not re-readable on demand.';
      case 'notReady':
        return 'This view is still loading its data. Try again in a moment.';
      case 'unknownSubscription':
        return 'This view is no longer subscribed; reopen the panel.';
      default:
        return 'The refresh did not complete.';
    }
  }

  /**
   * Can this view's data be re-read from its source (ADR-0035 slice 4d)?
   *
   * ONE definition, read from the live model: the view is bound to a SOURCE table the framework pulls.
   * False for a push table and for every virtual table — and false means the control is ABSENT rather
   * than present-and-refusing, which is what keeps a button from lying about what it can do.
   */
  function viewIsRefreshable(model: AppModel, panelId: string, viewId: string): boolean {
    const panel = model.panels.get(panelId);
    const view = panel ? panelViews(panel).find((leaf) => leaf.id === viewId) : undefined;
    const table = view?.table === undefined ? undefined : model.tables.get(view.table);
    return table?.pull ?? false;
  }

  const mountViewToolbar = useCallback(
    (
      viewKey: string,
      view: ViewModel,
      host: HTMLElement,
      folded?: boolean
    ): { dispose: () => void } => {
      const viewId = view.id;
      const panelId = viewKey.slice(0, viewKey.length - viewId.length - 1);
      const store = selectionRegistryRef.current.storeFor(viewKey);
      const viewState = viewStateRegistryRef.current.storeFor(viewKey);
      const portal = mountPortal(`${viewKey}:toolbar`, host);
      const render = (): void => {
        const current = modelRef.current;
        portal.render(
          <>
            {/* What this view is SHOWING (ADR-0035 §4) — first, so it reads before the controls, and
              in the view's own bar rather than the panel header because a panel can hold two views
              on two tables. It renders nothing while everything is fine. */}
            <ViewStateIndicator store={viewState} />
            <ActionToolbar
              actions={current.actions.resolveWithScope({ kind: 'view', panelId, viewId })}
              appId={current.app.id}
              panelId={panelId}
              viewId={viewId}
              // From the LIVE model, so a table that changes mode under an open panel changes what
              // this bar offers — the same repaint set the view caption uses (#131).
              viewRefreshable={viewIsRefreshable(current, panelId, viewId)}
              viewSearchable={viewIsSearchable(current, panelId, viewId)}
              viewColumnsChoosable={viewIsTable(current, panelId, viewId)}
              viewRefreshing={refreshingViewsRef.current.has(viewKey)}
              selectionStore={store}
              settingsService={settingsService}
              {...(folded === true ? { folded: true } : {})}
              // A BOUND toggle on a view toolbar is the reach `state.when` gives up (ADR-0029 §2), so
              // this is the surface the bound form exists for. Its pending entries are keyed by
              // (surface, action, SUBJECT) and share the shell's one store with the inline row toggles.
              bound={boundRuntimeFor(`${panelId}/${viewId}`)}
              // A dropdown that asks the server for its values (ADR-0029 §7, #152). The selection is
              // read at ASK time, not captured here: the toolbar re-renders on a selection change, but
              // the request's subject has to be what is selected when the list opens.
              invoke={(action, ctx, choice) => {
                invokeActionRef.current(action, ctx, choice);
              }}
            />
          </>
        );
      };
      render();
      const rerenders = toolbarRerendersRef.current;
      rerenders.add(render);
      return {
        dispose: () => {
          rerenders.delete(render);
          portal.dispose();
        },
      };
    },
    // `boundRuntimeFor` belongs here: it closes over the CONNECTION, and a mounted surface that
    // kept an older factory would keep subscribing a bound toggle through a connection nobody is
    // listening to. The re-mount that a changed identity forces is the point, not a cost.
    [mountPortal, settingsService, boundRuntimeFor]
  );

  // The view-caption seam (#131): reads each leaf's DECLARED title from the LIVE model (never the
  // definition captured at mount) and repaints through the same chrome re-render set as the view
  // toolbar, so a renamed/added/removed title tracks a METADATA_UPDATE without touching the
  // per-leaf readopt registry (whose keys it would clobber). Stable — refs only.
  const captionSeam = useMemo<CaptionSeam>(
    () => ({
      titleOf: (panelId, viewId) => {
        const panel = modelRef.current.panels.get(panelId);
        const leaf = panel ? panelViews(panel).find((view) => view.id === viewId) : undefined;
        // null (not undefined) when the leaf itself is gone from the live model: a panel running
        // on a prior definition keeps its captions instead of silently going anonymous.
        return leaf ? leaf.title : null;
      },
      onModelChange: (repaint) => {
        const rerenders = toolbarRerendersRef.current;
        rerenders.add(repaint);
        return () => {
          rerenders.delete(repaint);
        };
      },
    }),
    []
  );

  // The single open row action menu (ADR-0019 Phase B, B4b): a grid row right-click resolves the row's
  // scoped actions + a point-in-time context (the acted row + the current selection snapshot) and, if any
  // are visible, opens the menu at the cursor. Suppressed while the panel is badged for reload (its grid
  // rows are stale against the live registry).
  const [rowMenu, setRowMenu] = useState<{
    actions: ScopedAction[];
    ctx: ExprContext;
    x: number;
    y: number;
    viewKey: string;
  } | null>(null);
  // The intent disambiguation picker (#69): open only when a raised intent resolves to ≥2 handler panels.
  // `audit` carries the safe summary fields already computed at raise time (never the full context payload).
  // The picker state, mirrored SYNCHRONOUSLY into `intentModalRef` at every open/close site — never a passive
  // effect — so the metadata-adoption callback (whose closure over the `intentModal` state would be stale)
  // always sees the current value and audits a force-closed raise exactly once, with no race against a
  // concurrent pick/cancel (#69, Codex). Every `setIntentModal(x)` is paired with `intentModalRef.current = x`.
  const [intentModal, setIntentModal] = useState<IntentModalState | null>(null);
  const intentModalRef = useRef<IntentModalState | null>(null);

  // Inline row affordances (ADR-0029 §2 amendment). Closed over the registry here so `mountPanel` and
  // `mountViewContent` — and `@soliscode/components` beneath them — stay free of it, exactly as they
  // already are for the row context menu below.
  const rowInline = useCallback(
    (viewKey: string, view: ViewModel) => {
      const viewId = view.id;
      const panelId = viewKey.slice(0, viewKey.length - viewId.length - 1);
      return rowInlineColumn({
        actions: modelRef.current.actions.resolveWithScope({ kind: 'row', panelId, viewId }),
        appId: modelRef.current.app.id,
        panelId,
        viewId,
        // Icon-only: a row is short, and every affordance carries its label as its accessible name and
        // its tooltip (inline-affordance.ts), so nothing is lost.
        labelStyle: 'icon',
        // The row-inline surface is imperative DOM, not React, so it takes the runtime explicitly —
        // context cannot reach it. Its per-row subject is built inside `row-inline-actions`.
        dropdownOptions: {
          // eslint-disable-next-line @typescript-eslint/no-non-null-assertion -- created at boot
          loader: () => paramsLoaderRef.current!,
          metadataVersion: () => modelRef.current.app.version,
          metadataEtag: () => '',
          timeoutMsFor: (id: string) => modelRef.current.commands.get(id)?.timeoutMs,
        },
        invoke: (action, ctx, choice) => {
          invokeActionRef.current(action, ctx, choice);
        },
        // Data-backed toggles (ADR-0029 §2, slice 1b-1b): the grid row is the one surface that can
        // observe its own state, which is why they live there and nowhere else.
        toggles: {
          pending: togglePending,
          viewKey,
          // A BOUND toggle at row scope observes through the COLUMN's one subscription, keyed on the
          // rows its cells are currently showing (ADR-0029 §2, slice 1b-2) — never one per cell.
          connection,
          tracker: trackerRef.current,
          command: (id) => modelRef.current.commands.get(id),
          onFailure: (message) => {
            notificationRef.current?.center.raise({
              severity: 'warning',
              title: 'Not applied',
              body: message,
            });
          },
        },
      });
    },
    // `connection` too: the inline column opens a BOUND toggle's subscription through it, so a
    // column built from an older closure would observe on a connection that is no longer the one.
    [togglePending, connection]
  );

  const openRowMenu = useCallback(
    (
      viewKey: string,
      view: ViewModel,
      rowKey: string,
      row: PanelRow | undefined,
      clientX: number,
      clientY: number
    ): void => {
      const viewId = view.id;
      const panelId = viewKey.slice(0, viewKey.length - viewId.length - 1);
      if (pendingReloadRef.current.has(panelId)) {
        return; // a reload-badged panel runs on a stale definition — don't act on its rows
      }
      const current = modelRef.current;
      const scoped = current.actions.resolveWithScope({ kind: 'row', panelId, viewId });
      const ctx = buildScopeContext({
        appId: current.app.id,
        panelId,
        viewId,
        selection: selectionRegistryRef.current.get(viewKey)?.snapshot(),
        row: { columns: row?.fields ?? {}, key: rowKey },
      });
      // Open only when a row action is actually visible (the grid already suppressed the native menu).
      if (
        !scoped.filter(showsInRowMenu).some(({ action }) => evaluateAction(action, ctx).visible)
      ) {
        return;
      }
      // `viewKey` rides along so a bound toggle opened from here keys its pending entries the same
      // way the inline control does — the same (surface, action, subject) identity, not a second one.
      setRowMenu({ actions: scoped, ctx, x: clientX, y: clientY, viewKey });
    },
    []
  );

  // Server-side services an editable table needs, as accessors (not captured objects) so a tracker or
  // catalog swap (connection change / live metadata update) can't go stale. Reject/timeout surface in
  // the notification panel via the center's client raise.
  const editingServices = useMemo<TableEditingServices>(
    () => ({
      getCommand: (id) => modelRef.current.commands.get(id),
      getTracker: () => trackerRef.current,
      raiseNotification: (notification) => {
        notificationRef.current?.center.raise(notification);
      },
      // ADR-0048 D2: the fences a pack view's `ctx.commands` checks on every call.
      liveMountKey: (viewKey) => liveMountKey(modelRef.current, viewKey),
      mountKeyOf: (view) => mountKeyOf(view, modelRef.current),
      pendingReload: (viewKey) =>
        pendingReloadOf(modelRef.current, pendingReloadRef.current, viewKey),
    }),
    []
  );

  const openWith = useCallback(
    (controller: LayoutController, panelId: string, position?: OpenPanelSpec['position']): void => {
      if (panelId === NOTIFICATIONS_PANEL_ID) {
        controller.openPanel({
          id: panelId,
          title: 'Notifications',
          contentId: panelId,
          mount: mountNotifications,
          position,
        });
        return;
      }
      // The NEWEST model first (design round 5): the first run reads `modelRef.current.defaultWorkspace`,
      // while this callback may be the closure dockview captured once at ready, so a refresh landing in
      // between must not make the first run name panels this lookup cannot find.
      const panel = modelRef.current.panels.get(panelId) ?? model.panels.get(panelId);
      if (!panel) {
        return;
      }
      // Every path that makes a panel live funnels through here, which is why the mint is here and
      // not at the call sites (ADR-0031). It is mint-IF-ABSENT: `reloadPanel` is close + open on the
      // same id, and a mint-on-open would hand the panel a new identity on every reload badge. A
      // caller that has an identity to apply — an adopted move — writes it before calling.
      //
      // AFTER the two early returns above, both of which open nothing: the notifications panel takes
      // no part in linking, and an unknown id would otherwise leave an identity behind for a panel
      // that never existed — briefly falsifying the invariant the source picker will read.
      //
      // Deliberately untested, because it is not observable at any altitude: `buildOwnWindow` prunes
      // the framework map to live panels before it is serialized, so the orphan never reaches a
      // document, and a test asserting on the save would pass with the mint back in front of the
      // return. Correct by construction rather than by assertion, and said so here instead of
      // shipping a test that cannot fail.
      ensureInstanceId(panelFramework, panelId);
      controller.openPanel({
        id: panelId,
        title: panel.title,
        contentId: panelId,
        position,
        keepMounted: panelHasChart(panel) || panelHasLinking(panel),
        // Resolve the panel from the CURRENT model at each (re)mount: a hidden non-keepMounted panel is
        // unmounted and re-shown through this same closure, so reading the latest model keeps a re-shown
        // panel current — it picks up any live re-adoption (or new definition) that landed while it was
        // hidden, rather than reverting to the definition captured when it was first opened (O8).
        mount: (container, visibility) =>
          mountPanel(
            container,
            modelRef.current.panels.get(panelId) ?? panel,
            connection,
            trackerRef.current,
            // reloadPanelRef (not reloadPanel) so a mounted view's requestReload routes to the latest
            // reloadPanel without adding it to this closure's deps (which would churn the mount closures).
            (viewKey) =>
              createPanelHost(
                viewKey,
                viewStateRef.current,
                scheduleSave,
                () => {
                  reloadPanelRef.current(panelId);
                },
                // ADR-0028 §5: the leaf context, so a view can read its panel's settings (and, when
                // a view-scope surface exists, its own).
                settingsService.accessor({
                  appId: model.app.id,
                  panelId,
                  viewId: viewIdOf(viewKey, panelId),
                }),
                keptPortFor(panelId, viewIdOf(viewKey, panelId)),
                formHostPorts(panelId)
              ),
            editingServices,
            engine,
            frames,
            panelLinks,
            mountPortal,
            liveAdopt,
            visibility,
            selectionRegistryRef.current,
            viewStateRegistryRef.current,
            mountPanelHeader,
            mountViewToolbar,
            openRowMenu,
            captionSeam,
            rowInline,
            viewToolbarActions,
            panelTitleOf
          ),
      });
    },
    [
      model,
      connection,
      mountNotifications,
      scheduleSave,
      editingServices,
      engine,
      frames,
      panelLinks,
      mountPortal,
      liveAdopt,
      mountPanelHeader,
      mountViewToolbar,
      openRowMenu,
      captionSeam,
      // Stable (useState), so this never re-churns the mount closures — listed because they now build
      // each view's settings accessor from it (ADR-0028 §5).
      settingsService,
      panelFramework,
    ]
  );

  // Rebuilds a restored panel's content from its persisted content id (= a panel id), reusing the same
  // mount path as opening a panel. A content id with no matching panel resolves to undefined, so the
  // layout's restore renders that panel empty rather than failing.
  const resolveMount = useCallback<MountForContent>(
    (contentId) => {
      if (contentId === NOTIFICATIONS_PANEL_ID) {
        return mountNotifications;
      }
      const panel = model.panels.get(contentId);
      return panel
        ? (container, visibility) =>
            // Resolve from the current model at each (re)mount (O8) — see openWith; a restored panel that
            // is later hidden + re-shown mounts against the latest definition, not the restore-time one.
            mountPanel(
              container,
              modelRef.current.panels.get(contentId) ?? panel,
              connection,
              trackerRef.current,
              // reloadPanelRef so a mounted view's requestReload reloads its panel via the latest
              // reloadPanel without churning this closure's deps (see openWith).
              (viewKey) =>
                createPanelHost(
                  viewKey,
                  viewStateRef.current,
                  scheduleSave,
                  () => {
                    reloadPanelRef.current(contentId);
                  },
                  // ADR-0028 §5 — the leaf context, same as the openWith path above.
                  settingsService.accessor({
                    appId: model.app.id,
                    panelId: contentId,
                    viewId: viewIdOf(viewKey, contentId),
                  }),
                  keptPortFor(contentId, viewIdOf(viewKey, contentId)),
                  formHostPorts(contentId)
                ),
              editingServices,
              engine,
              frames,
              panelLinks,
              mountPortal,
              liveAdopt,
              visibility,
              selectionRegistryRef.current,
              viewStateRegistryRef.current,
              mountPanelHeader,
              mountViewToolbar,
              openRowMenu,
              captionSeam,
              rowInline,
              viewToolbarActions,
              panelTitleOf
            )
        : undefined;
    },
    [
      model,
      connection,
      mountNotifications,
      scheduleSave,
      editingServices,
      engine,
      frames,
      panelLinks,
      mountPortal,
      liveAdopt,
      mountPanelHeader,
      mountViewToolbar,
      openRowMenu,
      captionSeam,
      // Stable (useState), so this never re-churns the mount closures — listed because they now build
      // each view's settings accessor from it (ADR-0028 §5).
      settingsService,
    ]
  );

  // Reopen a captured panel locally (a failed move's fallback): restore its view state + link
  // membership, then open it through the normal path. Also the target's adoption open.
  const openFromCapture = useCallback(
    (
      controller: LayoutController,
      capture: MoveCapture,
      /**
       * Whether the panel keeps the identity in the capture (ADR-0031).
       *
       * `carry` is an adoption: this window is the panel's new home and the id must survive, or
       * every panel following it is orphaned by a drag. `remint` is the SOURCE reopening after a
       * move that was never acknowledged — and there the captured id may be alive in a target that
       * adopted the panel and merely lost its ack, so reusing it would put two live panels on one
       * link channel. Re-minting trades this panel's followers (already lost either way, since we
       * cannot tell which) for the guarantee that two panels never share an identity.
       */
      identity: 'carry' | 'remint'
    ): void => {
      // A capture must never touch a panel this window ALREADY shows — the rule the adopt path
      // states as "keep ITS state, never clobber with the capture", applied to every field rather
      // than to the identity alone. It matters most on the refusal path: if the user reopened the
      // panel here during the panelOpen→panelRefused round trip, restoring the capture over it
      // would overwrite that live panel's freshly minted identity (dangling every edge naming it),
      // its view state and its ADR-0028 panel-scope overrides with the moved copy's.
      if (controller.panels().some((panel) => panel.id === capture.panelId)) {
        return;
      }
      for (const [key, value] of Object.entries(capture.viewState)) {
        viewStateRef.current.set(key, value);
      }
      const existing = panelFramework.get(capture.panelId);
      if (identity === 'carry' && capture.instanceId !== undefined) {
        // Before openWith, whose mint-if-absent then finds it present and leaves it alone.
        panelFramework.set(capture.panelId, { ...existing, instanceId: capture.instanceId });
      } else if (existing?.instanceId !== undefined) {
        // `remint` drops any identity still on the entry so openWith mints a fresh one.
        //
        // Redundant today, and deliberately kept: by the time a move times out, `reconcile` has
        // already deleted the whole entry for the closed panel, so this branch does not run and no
        // test can kill it. That is precisely why it is here — the rule "a timed-out reopen gets a
        // NEW identity" would otherwise hold only because of another module's microtask
        // scheduling, and a change there would re-identify nothing while every test stayed green.
        const rest = { ...existing };
        delete rest.instanceId;
        panelFramework.set(capture.panelId, rest);
      }
      if (capture.linkSources !== undefined && capture.linkSources.length > 0) {
        // Re-establishing state, not a user action — so it seeds (write + join + notify) rather than
        // linking, and records no `panel.link` for each edge (ADR-0031).
        panelLinks.seed(capture.panelId, capture.linkSources);
      }
      // Panel-scope overrides travel with the panel (ADR-0028). Merged into the entry rather than
      // replacing it, so a seeded channel above survives.
      if (capture.panelSettings !== undefined) {
        panelFramework.set(capture.panelId, {
          ...panelFramework.get(capture.panelId),
          settings: capture.panelSettings,
        });
        hydratePanelSettingsRef.current(panelFramework);
      }
      // Kept link values travel with the panel (ADR-0050 D5). Written BEFORE openWith, so the views
      // find them when they are wired. A re-minted identity keeps them: they belong to the panel.
      if (capture.linkKept !== undefined) {
        panelFramework.set(capture.panelId, {
          ...panelFramework.get(capture.panelId),
          linkKept: capture.linkKept,
        });
      }
      openWith(controller, capture.panelId);
    },
    [panelLinks, openWith, panelFramework]
  );

  // SOURCE side of a cross-window move (layout-manager.md §Cross-window move v1): in the user's
  // click, record the pending move, open the target window, then capture + close the panel. The
  // removal is committed (autosave resumed + scheduled) only on `panelAdopted`; the timeout
  // reopens from the held capture. A null window.open (popup blocked) leaves the panel untouched.
  const movePanelToNewWindow = useCallback(
    (panelId: string): void => {
      const controller = controllerRef.current;
      // The panel must still be here, exactly as the existing-window path requires (#119). The tab's
      // pop-out button could only ever be clicked on a live tab; the menu's "New window…" can be
      // picked from a list that has been open across a close or an adoption elsewhere, and reopening
      // a stale capture in a fresh window is how a panel comes to exist twice.
      if (
        !controller ||
        typeof window === 'undefined' ||
        !controller.panels().some((panel) => panel.id === panelId)
      ) {
        return;
      }
      const adoptId = crypto.randomUUID();
      const targetWindowId = crypto.randomUUID();
      const url = new URL(window.location.href);
      url.hash = windowDirectivesHash({
        windowId: targetWindowId,
        opener: connection.windowId(),
        adoptId,
      });
      const capture: MoveCapture = {
        panelId,
        viewState: Object.fromEntries(
          [...viewStateRef.current].filter(([key]) => (key.split('/')[0] ?? key) === panelId)
        ),
        // The panel keeps its identity across the move (ADR-0031); without it the target mints a
        // new one and everything following this panel is orphaned by a drag. Its own sources travel
        // too, or the move would silently unlink it from everything it follows.
        instanceId: panelFramework.get(panelId)?.instanceId,
        linkSources: panelFramework.get(panelId)?.linkSources,
        panelSettings: panelFramework.get(panelId)?.settings,
        // What its `keep` rules go on showing (ADR-0050 D5).
        linkKept: panelFramework.get(panelId)?.linkKept,
      };
      // Pending state exists BEFORE window.open (design gate): the target's adoptReady can never
      // beat it. Popup blocked ⇒ abort with the panel untouched.
      const pending: { capture: MoveCapture; timer?: ReturnType<typeof setTimeout> } = { capture };
      pendingMovesRef.current.set(adoptId, pending);
      // Same-origin by construction: `url` is this document's own href with only the hash
      // replaced (see above), so it can never carry a foreign scheme or origin.
      // nosemgrep: swp-unvalidated-navigation-sink
      const opened = window.open(url.toString(), '_blank');
      if (opened === null) {
        pendingMovesRef.current.delete(adoptId);
        return;
      }
      // A debounce timer armed BEFORE this move would fire mid-move; kill it — saveWorkspace's
      // own pending-move gate is the backstop (Codex !283).
      if (saveTimerRef.current !== undefined) {
        clearTimeout(saveTimerRef.current);
        saveTimerRef.current = undefined;
      }
      controller.closePanel(panelId);
      pending.timer = setTimeout(() => {
        // No panelAdopted in time (target died / never booted): reopen from the held capture.
        pendingMovesRef.current.delete(adoptId);
        const current = controllerRef.current;
        if (current) {
          openFromCapture(current, capture, 'remint');
        }
        scheduleSave();
        notificationRef.current?.center.raise({
          severity: 'warning',
          title: 'Move failed',
          body: 'The new window did not adopt the panel; it was reopened here.',
        });
      }, MOVE_TIMEOUT_MS);
      connection.recordAction('panel.moveToWindow', {
        panelId,
        detail: { target: targetWindowId },
      });
    },
    [connection, panelFramework, openFromCapture, scheduleSave]
  );

  useEffect(() => {
    publishFragmentRef.current = publishFragment;
    scheduleMergeSaveRef.current = scheduleMergeSave;
    scheduleSaveRef.current = scheduleSave;
  }, [publishFragment, scheduleMergeSave, scheduleSave]);

  // Queue for the SAVER role (layout-manager.md v2): the lock holder is the only document
  // writer; succession is automatic when the holder closes — secondaries outliving the main
  // keep persisting. On accession, RE-LOAD the latest document first (retained fragments come
  // from the document, not this window's memory), warm the mirror, then merge-save.
  useEffect(() => {
    const cancel = acquireSaverRole(initialModel.app.id, DEFAULT_WORKSPACE_ID, () => {
      if (disposedRef.current) {
        return;
      }
      void connection.workspaces.load(workspaceDocId).then(
        (entry) => {
          if (disposedRef.current) {
            return;
          }
          if (entry?.document) {
            const parsed = parseWorkspace(entry.document);
            if (parsed) {
              lastParsedRef.current = parsed;
            }
          }
          saverRef.current = true;
          // The prune gate counts CONSECUTIVE merges, so it has to start over on accession: a window
          // that was the saver, lost the lock and re-accedes hours later would otherwise treat its
          // last merge as "the previous one" and prune on its first, which is the moment the rule
          // exists to be most conservative about.
          missingLastMergeRef.current = new Set();
          flushMintedIdsRef.current(); // ids minted by the boot restore, now that we can write
          connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
          // Dirty-guarded (design gate): an eager accession save only matters when there IS
          // something beyond this window to merge (a real takeover: live mirror entries, or
          // retained fragments of other windows). A plain single-window boot skips it — the
          // normal change-driven saves cover this window's own state.
          const retainedOthers = (lastParsedRef.current?.windows ?? []).some(
            (w) => w.key !== savedKeyRef.current
          );
          if (mirrorRef.current.live().length > 0 || retainedOthers) {
            scheduleMergeSaveRef.current();
          }
        },
        () => {
          saverRef.current = true; // load failed — still the saver; retained set stays as-is
          flushMintedIdsRef.current(); // and still the only writer, so the mint debt is ours to pay
        }
      );
    });
    return cancel;
    // eslint-disable-next-line react-hooks/exhaustive-deps -- once per shell: the saver queue must not churn
  }, [connection, registryScope]);

  // Graceful close: drop this window from peers' LIVE mirrors (its saved fragment persists — a
  // crashed window is restorable; a closed one stays restorable until dismissed, slice 2). Rides
  // the connection's pre-close hook, NOT a raw pagehide listener: the client's own portClosing
  // makes the detach terminal, so a broadcast after it would be dropped (Codex !284).
  useEffect(() => {
    return connection.onBeforeClose(() => {
      if (savedKeyRef.current !== undefined) {
        connection.broadcastToWindows({
          swpRegistry: 'windowClosed',
          scope: registryScope,
          savedKey: savedKeyRef.current,
        });
      }
    });
  }, [connection, registryScope]);

  // Move a panel INTO a live existing window (slice 3): same capture/pending/timeout-reopen
  // transaction as the new-window path, but the target is already running — panelOpen goes
  // DIRECTLY over windowSend (liveness is registry-proven; no adoptReady handshake).
  const movePanelToWindow = useCallback(
    (panelId: string, targetWindowId: string): void => {
      const controller = controllerRef.current;
      // The panel must still be HERE. The drag path revalidated this in its own executor, because a
      // drop can land after the panel it names is gone; a menu is no different — it can sit open
      // across a close, a reload badge, or an adoption by another window, and #119 adds a second
      // caller that would otherwise have needed to remember. So the guard lives with the transaction
      // rather than with one of its callers: without it, capture/close/send runs for a panel that is
      // not there, the target adopts an empty capture, and the panel exists twice or not at all.
      if (!controller || !controller.panels().some((panel) => panel.id === panelId)) {
        return;
      }
      const adoptId =
        typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
          ? crypto.randomUUID()
          : `a-${String(Math.floor(Math.random() * 1_000_000_000))}`;
      const capture: MoveCapture = {
        panelId,
        viewState: Object.fromEntries(
          [...viewStateRef.current].filter(([key]) => (key.split('/')[0] ?? key) === panelId)
        ),
        // The panel keeps its identity across the move (ADR-0031); without it the target mints a
        // new one and everything following this panel is orphaned by a drag. Its own sources travel
        // too, or the move would silently unlink it from everything it follows.
        instanceId: panelFramework.get(panelId)?.instanceId,
        linkSources: panelFramework.get(panelId)?.linkSources,
        panelSettings: panelFramework.get(panelId)?.settings,
        // What its `keep` rules go on showing (ADR-0050 D5).
        linkKept: panelFramework.get(panelId)?.linkKept,
      };
      const pending: { capture: MoveCapture; timer?: ReturnType<typeof setTimeout> } = { capture };
      pendingMovesRef.current.set(adoptId, pending);
      controller.closePanel(panelId);
      connection.sendToWindow(targetWindowId, {
        swpMove: 'panelOpen',
        adoptId,
        capture,
      });
      pending.timer = setTimeout(() => {
        // No panelAdopted in time (the target closed just before the move was invoked):
        // reopen from the held capture — the same fallback as the new-window path.
        pendingMovesRef.current.delete(adoptId);
        const current = controllerRef.current;
        if (current) {
          openFromCapture(current, capture, 'remint');
        }
        scheduleSave();
        notificationRef.current?.center.raise({
          severity: 'warning',
          title: 'Move failed',
          body: 'The target window did not adopt the panel; it was reopened here.',
        });
      }, MOVE_TIMEOUT_MS);
      connection.recordAction('panel.moveToWindow', {
        panelId,
        detail: { target: targetWindowId, existing: true },
      });
    },
    [connection, panelFramework, openFromCapture, scheduleSave]
  );

  // The move-target surface the panel tabs render (layout MoveTargets). Since #118 the tab uses
  // only moveToNewWindow (the pop-out button); targets()/subscribe()/moveToWindow have no
  // production caller and are RETAINED for the #119 accessible move-to-existing surface — the
  // e2e direct-adoption coverage is drag-window.spec's real synthesized drop.
  const moveTargets = useMemo(
    () => ({
      targets: (): { windowId: string; label: string }[] =>
        mirrorRef.current.liveEntries().map((entry) => ({
          windowId: entry.runtimeWindowId,
          label: `Window (${String(entry.fragment.panelIds.length)} ${
            entry.fragment.panelIds.length === 1 ? 'panel' : 'panels'
          })`,
        })),
      subscribe: subscribeTargetListeners,
      moveToNewWindow: (panelId: string): void => {
        movePanelToNewWindow(panelId);
      },
      moveToWindow: (panelId: string, targetWindowId: string): void => {
        movePanelToWindow(panelId, targetWindowId);
      },
    }),
    [movePanelToNewWindow, movePanelToWindow]
  );

  // Keep the drop executor pointed at the CURRENT move transaction (defined just above).
  useEffect(() => {
    executeDropRef.current = (panelId, targetWindowId) => {
      // Execution-time revalidation (Codex MR !287 round 1): a DEFERRED drop executes only if
      // the panel is still hosted — the acceptance-time check does not survive the dragend /
      // fallback gap. A close in that gap also cancels the whole drag (below), clearing the
      // recorded drop before it can run, so a same-id reopen is unreachable from a stale drag.
      // The check itself now lives inside `movePanelToWindow`, where every caller gets it (#119).
      movePanelToWindow(panelId, targetWindowId);
    };
  }, [movePanelToWindow]);

  // Cancel an in-flight drag the MOMENT its panel leaves the dock (event-driven off the layout
  // change stream — a polled check would leave a close + same-id reopen movable inside the
  // polling gap): clear a recorded pending drop FIRST so it can never execute, then broadcast
  // the end so overlays fall. Runs harmlessly after our OWN executed move (the drop cleared
  // pending before executing; a second end broadcast is idempotent UI cleanup).
  const cancelDragOnPanelCloseRef = useRef<() => void>(() => undefined);
  useEffect(() => {
    cancelDragOnPanelCloseRef.current = () => {
      const active = activeDragRef.current;
      if (!active || active.endedAtMs !== undefined) {
        return;
      }
      const controller = controllerRef.current;
      if (!controller || controller.panels().some((p) => p.id === active.panelId)) {
        return;
      }
      activeDragRef.current = undefined;
      if (pendingDropRef.current !== undefined) {
        clearTimeout(pendingDropRef.current.fallback);
        pendingDropRef.current = undefined;
      }
      connection.broadcastToWindows({
        swpDrag: 'end',
        scope: registryScope,
        dragId: active.dragId,
      });
    };
  }, [connection, registryScope]);

  /** Record a pick as ended here, and forget the ones too old to be resurrected. */
  const rememberPickEnded = useCallback((pickId: string): void => {
    const now = Date.now();
    for (const [id, at] of endedPicksRef.current) {
      if (now - at > PICK_OVERLAY_TTL_MS) {
        endedPicksRef.current.delete(id);
      }
    }
    endedPicksRef.current.set(pickId, now);
  }, []);

  // ---- Pick mode lifecycle -----------------------------------------------------------------
  //
  // Ending is one function because every termination path must do the same four things, and a path
  // that forgets one is exactly the bug this mode invites: stop the heartbeat (or every window keeps
  // being told the pick is live), clear the local request (or a late `picked` still creates an edge),
  // tell the other windows (or their overlays sit until the lease expires), and drop our own overlay.
  useEffect(() => {
    endOwnPickRef.current = (): void => {
      const active = activePickRef.current;
      if (active === undefined) {
        return;
      }
      clearInterval(active.beat);
      activePickRef.current = undefined;
      rememberPickEnded(active.pickId);
      connection.broadcastToWindows({
        swpPick: 'end',
        scope: registryScope,
        pickId: active.pickId,
      });
      const overlay = pickOverlayRef.current;
      if (overlay !== null && overlay.pickId === active.pickId) {
        clearPickOverlay();
      }
    };
  }, [clearPickOverlay, connection, registryScope, rememberPickEnded]);

  /** Raise (or renew) this window's single overlay slot for a pick. */
  const showPickOverlay = useCallback(
    (sourceWindowId: string, pickId: string, panelId: string, beat: boolean): void => {
      if (endedPicksRef.current.has(pickId)) {
        return; // ended here; a beat still in flight must not put it back up
      }
      const decision = pickOverlayDecision(pickOverlayRef.current, {
        sourceWindowId,
        pickId,
        beat,
      });
      if (decision === 'ignore') {
        return;
      }
      if (decision === 'install') {
        // A newcomer installing over OUR pick supersedes it (termination path 6). End locally rather
        // than keep heart-beating behind someone else's overlay — and note this broadcasts an `end`
        // for OUR pickId only, which every window matches on, so it cannot clear the new pick.
        const active = activePickRef.current;
        if (active !== undefined && active.pickId !== pickId) {
          endOwnPickRef.current();
        }
        pickOverlayRef.current = {
          sourceWindowId,
          pickId,
          panelId,
          own: sourceWindowId === connection.windowId(),
        };
        setPickOverlay(pickOverlayRef.current);
        setPickNotice(null);
        // Surfaces that portal to `document.body` are outside the shell root AND outside the
        // overlay, so the `inert` below never reaches them. The row menu is the one that can
        // plausibly be open; the choice popup that started the pick closed on select. Dismissed
        // HERE — in the gesture or the message handler that raises the overlay — rather than in the
        // effect that follows, because a setState inside that effect is a cascading render.
        setRowMenu(null);
      }
      if (pickTtlRef.current !== undefined) {
        clearTimeout(pickTtlRef.current);
      }
      pickTtlRef.current = setTimeout(clearPickOverlay, PICK_OVERLAY_TTL_MS);
    },
    [clearPickOverlay, connection]
  );

  /**
   * Start a pick for `panelId` (the SINK — the panel that will follow whatever is clicked).
   *
   * The overlay is raised locally through the same slot as a remote one, because the broadcast will
   * not come back to us and the most common pick is between two panels in this very window.
   */
  const beginPick = useCallback(
    (panelId: string): void => {
      const instanceId = panelFramework.get(panelId)?.instanceId;
      if (instanceId === undefined) {
        return; // a panel with no identity cannot hold an edge; nothing to pick FOR
      }
      endOwnPickRef.current(); // starting over supersedes our own previous pick, cleanly
      const pickId = mintSavedKey(); // same mint as saved keys and drag ids
      const broadcastStart = (beat: boolean): void => {
        connection.broadcastToWindows({
          swpPick: 'start',
          scope: registryScope,
          pickId,
          panelId,
          ...(beat ? { beat: true } : {}),
        });
      };
      // A real interval, unlike the drag's heartbeat: the drag rides the browser's continuous
      // `drag` events, and a pick has no event stream of its own — a user staring at the screen
      // deciding produces nothing to throttle off.
      const beat = setInterval(() => {
        broadcastStart(true);
        // Renew our OWN lease too. The local overlay is on the same TTL as everyone else's, so
        // without this the window that started the pick is the first to lose its overlay.
        const overlay = pickOverlayRef.current;
        if (overlay !== null && overlay.pickId === pickId) {
          showPickOverlay(connection.windowId(), pickId, panelId, true);
        }
      }, PICK_HEARTBEAT_MS);
      activePickRef.current = { pickId, panelId, instanceId, beat };
      showPickOverlay(connection.windowId(), pickId, panelId, false);
      broadcastStart(false);
      connection.recordAction('panel.pick-start', { panelId, detail: { pickId } });
    },
    [connection, panelFramework, registryScope, showPickOverlay]
  );
  const beginPickRef = useRef(beginPick);
  useEffect(() => {
    beginPickRef.current = beginPick;
  }, [beginPick]);

  // Termination path 5: the requesting PANEL closes or moves while its window lives. Keyed on the
  // captured INSTANCE id, not the panel id — a close-and-reopen mints a new identity, and a panel id
  // that came back would look to a panel-id check like a panel that never left, leaving the pick
  // pointed at a sink that no longer exists.
  const cancelPickOnPanelCloseRef = useRef<() => void>(() => undefined);
  useEffect(() => {
    cancelPickOnPanelCloseRef.current = () => {
      const active = activePickRef.current;
      if (active === undefined) {
        return;
      }
      const controller = controllerRef.current;
      const stillHere =
        controller !== undefined &&
        controller.panels().some((panel) => panel.id === active.panelId) &&
        panelFramework.get(active.panelId)?.instanceId === active.instanceId;
      if (!stillHere) {
        endOwnPickRef.current();
      }
    };
  }, [panelFramework]);

  /**
   * Cancel from THIS window — Escape, or the overlay's Cancel button.
   *
   * A window that is not the requester broadcasts an `end` for the pick it is showing, and the
   * requester honours it. That is the same authority the design already grants Escape in any window,
   * and it is not optional: a window-local dismissal does not even hold, because a heartbeat installs
   * into an empty slot and the overlay would return within one beat.
   */
  const cancelPickRef = useRef<() => void>(() => undefined);
  /** The overlay's Cancel button, so focus can be placed and restored around the mode. */
  const pickCancelRef = useRef<HTMLButtonElement>(null);

  // Escape, and the `inert` that makes the overlay the only live surface. Both are keyed off the
  // overlay rather than off "am I the requester", because a pick blocks EVERY window it reaches.
  useEffect(() => {
    if (pickOverlay === null) {
      return undefined;
    }
    // Document-level and on the claim stack, never bound to the overlay: `inert` drops focus to
    // `document.body`, so an overlay-bound listener would fire only in whichever window happened to
    // hold focus — and "Escape in ANY window" is a termination path, not a nicety. Consulting the
    // stack rather than acting directly is what yields to anything opened INSIDE the pick: layers
    // pop innermost-last, so a later layer wins over this one.
    const dispose = pushEscapeLayer(() => {
      cancelPickRef.current();
    });
    pickEscapeRef.current = dispose;
    // The stack is PASSIVE — `pushEscapeLayer` only registers a claim; something has to consult it
    // from a real key event, and at shell level nothing did. Registering the layer and stopping
    // there is the exact "state that looks right and is never reached" shape: the layer sat on the
    // stack for the whole pick and Escape did nothing (caught by e2e, not by any unit test).
    // Bound for the LIFETIME OF THE OVERLAY only, so it can never swallow an Escape outside a pick.
    const onKeyDown = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape') {
        return;
      }
      // `claimEscape` pops the INNERMOST layer, which is ours only if nothing opened inside the
      // pick. That is the point of the stack rather than a bare listener.
      if (claimEscape()) {
        event.preventDefault();
        event.stopPropagation();
      }
    };
    document.addEventListener('keydown', onKeyDown, true);
    // ONE node. `inert` is inherited by the whole subtree and cannot be un-set on a descendant, so
    // inerting a node that CONTAINS the overlay would disable the Cancel button too — which is why
    // the overlay renders as a sibling of the shell root rather than inside it, like the drag's.
    const root = rootRef.current;
    if (root !== null) {
      root.inert = true;
    }
    // Captured in EVERY window, before the browser reacts to `inert` — which blurs the focused
    // element to `document.body` a frame later whether or not this window's user started the pick.
    // So declining to move focus does not preserve their place; only restoring it does.
    const restoreTo = document.activeElement as HTMLElement | null;
    // Only the REQUESTING window moves focus INTO the overlay: that user just acted and is looking
    // at it. Taking focus in a window whose user did not act would put them somewhere they never
    // asked to be, on top of losing where they were.
    if (pickOverlay.own) {
      pickCancelRef.current?.focus();
    }
    return () => {
      document.removeEventListener('keydown', onKeyDown, true);
      dispose();
      if (pickEscapeRef.current === dispose) {
        pickEscapeRef.current = undefined;
      }
      if (root !== null) {
        root.inert = false;
      }
      // …and give focus BACK to wherever it was. In the requesting window that is the control that
      // invoked the pick (unmounting the focused Cancel button would otherwise drop focus to
      // `document.body`); in every other window it is whatever `inert` blurred. `isConnected`
      // because the element may be gone — the pick can end precisely BECAUSE its panel closed.
      if (restoreTo?.isConnected === true) {
        restoreTo.focus();
      }
    };
  }, [pickOverlay]);

  useEffect(() => {
    cancelPickRef.current = () => {
      const overlay = pickOverlayRef.current;
      if (overlay === null) {
        return;
      }
      if (activePickRef.current?.pickId === overlay.pickId) {
        endOwnPickRef.current();
        return;
      }
      rememberPickEnded(overlay.pickId);
      connection.broadcastToWindows({
        swpPick: 'end',
        scope: registryScope,
        pickId: overlay.pickId,
      });
      clearPickOverlay();
    };
  }, [clearPickOverlay, connection, registryScope]);

  // SOURCE side of a cross-window drag (#102): broadcast intent on a native-DragEvent tab drag,
  // broadcast end on the native dragend, and honour a recorded drop after dragend (or a short
  // fallback tick if dragend never fires — never mid-native-drag).
  const beginPanelDrag = useCallback(
    (panelId: string, nativeEvent: DragEvent | PointerEvent): void => {
      if (typeof DragEvent === 'undefined' || !(nativeEvent instanceof DragEvent)) {
        return; // pointer/touch drags stay plain same-window Dockview (design gate)
      }
      const dragId = mintSavedKey(); // correlates this drag's messages (same mint as saved keys)
      activeDragRef.current = { dragId, panelId, lastBeatMs: Date.now() };
      // dragend fires on the drag SOURCE NODE — and a within-window Dockview reposition detaches
      // that node before it fires, leaving the event no propagation path to the window-level
      // listener (issue #103: other windows' overlays sat out the lease). Bind per-drag directly
      // to the node, exactly like Dockview's own cleanup listener; endActiveDrag is idempotent
      // and dragId-guarded, so the double fire (connected case: node + window listeners both
      // hear it) and a stale fire after a newer drag began are both inert.
      if (nativeEvent.target instanceof Element) {
        nativeEvent.target.addEventListener(
          'dragend',
          () => {
            endActiveDragRef.current(dragId);
          },
          { once: true }
        );
      }
      connection.broadcastToWindows({
        swpDrag: 'start',
        scope: registryScope,
        dragId,
        panelId,
      });
    },
    [connection, registryScope]
  );
  useEffect(() => {
    beginPanelDragRef.current = beginPanelDrag;
  }, [beginPanelDrag]);
  useEffect(() => {
    if (typeof globalThis.addEventListener !== 'function') {
      return undefined;
    }
    const endActiveDrag = (dragId: string): void => {
      const active = activeDragRef.current;
      if (!active || active.dragId !== dragId || active.endedAtMs !== undefined) {
        return;
      }
      active.endedAtMs = Date.now();
      connection.broadcastToWindows({
        swpDrag: 'end',
        scope: registryScope,
        dragId,
      });
      // A drop recorded mid-drag executes NOW that Dockview's native cleanup is done.
      const pending = pendingDropRef.current;
      if (pending && pending.dragId === dragId) {
        clearTimeout(pending.fallback);
        pendingDropRef.current = undefined;
        executeDropRef.current(pending.panelId, pending.targetWindowId);
      }
    };
    endActiveDragRef.current = endActiveDrag;
    const onDragEnd = (): void => {
      const active = activeDragRef.current;
      if (active) {
        endActiveDrag(active.dragId);
      }
    };
    // Heartbeat (throttled off the continuous native `drag` events): renew the overlay lease.
    // Pure renewal — the mid-drag-close cancel is event-driven off the layout change stream
    // (cancelDragOnPanelClose), not polled here. Consumed drags are the move's business — skip.
    const onDragBeat = (): void => {
      const active = activeDragRef.current;
      if (!active || active.endedAtMs !== undefined || active.consumed === true) {
        return;
      }
      const now = Date.now();
      if (now - active.lastBeatMs < DRAG_HEARTBEAT_MS) {
        return;
      }
      active.lastBeatMs = now;
      connection.broadcastToWindows({
        swpDrag: 'start',
        scope: registryScope,
        dragId: active.dragId,
        panelId: active.panelId,
        beat: true,
      });
    };
    globalThis.addEventListener('dragend', onDragEnd);
    globalThis.addEventListener('drag', onDragBeat);
    return () => {
      globalThis.removeEventListener('dragend', onDragEnd);
      globalThis.removeEventListener('drag', onDragBeat);
    };
  }, [connection, registryScope]);

  // The OQ5 restore prompt's actions. Reopen runs in the user's click (popup-safe); the entry
  // clears itself when the reopened window's fragment arrives live (or re-enables if it never
  // does — e.g. the popup was blocked after all). Dismiss tombstones the fragment: pruned on the
  // next save unless the window comes alive again first (layout-manager.md v2).
  const [reopening, setReopening] = useState<Set<string>>(() => new Set());
  const reopenWindow = useCallback((key: string): void => {
    if (typeof window === 'undefined') {
      return;
    }
    const url = new URL(window.location.href);
    url.hash = restoreDirectiveHash(key);
    // Same-origin by construction: `url` is this document's own href with only the hash
    // replaced, so it can never carry a foreign scheme or origin.
    // nosemgrep: swp-unvalidated-navigation-sink
    window.open(url.toString(), '_blank');
    setReopening((prev) => new Set(prev).add(key));
    setTimeout(() => {
      // Still listed after the grace (blocked popup / dead click)? Re-enable the button.
      setReopening((prev) => {
        const next = new Set(prev);
        next.delete(key);
        return next;
      });
    }, 5_000);
  }, []);
  const dismissWindow = useCallback(
    (key: string): void => {
      dismissedKeysRef.current.add(key);
      setRestorables((prev) => prev.filter((r) => r.key !== key));
      // The tombstone is CLUSTER state (Codex !285): after a saver succession THIS window may
      // not be the saver — broadcast so the current saver prunes now and any FUTURE saver
      // (every window records the tombstone) prunes after succession.
      connection.broadcastToWindows({
        swpRegistry: 'dismissWindow',
        scope: registryScope,
        savedKey: key,
      });
      scheduleMergeSave(); // prunes immediately when THIS window is the saver
      connection.recordAction('workspace.dismissWindow', { detail: { window: key } });
    },
    [scheduleMergeSave, connection, registryScope]
  );

  // The adoption message loop — BOTH roles route here (the seam is point-to-point, so a window
  // only ever receives what was addressed to it): the source answers adoptReady (idempotently)
  // and commits on panelAdopted; an adopted window opens the capture and acks (idempotently).
  // Registry traffic (broadcast, #34) is routed FIRST — it is the higher-volume steady state.
  useEffect(() => {
    return connection.onWindowMessage((fromWindowId, payload) => {
      // An unlink-all from another window (ADR-0031). Structurally validated and scope-checked like
      // every other cross-window message here, because its effect is DELETING user links: a payload
      // this window trusted blindly could cut every edge it holds.
      const relink = parseLinkRelink(payload, registryScope);
      if (relink !== null) {
        // Ordered against the cut it answers: an unstamped discharge cannot be told from one issued
        // BEFORE the cut, so a relink already in flight when a cut goes out would silently discharge
        // the newer cut. Narrow — it needs a blocked receiver across two human gestures — but the
        // stamp is free.
        const held = pendingCutsRef.current.get(relink.instanceId);
        if (held !== undefined && relink.at >= held.at) {
          pendingCutsRef.current.delete(relink.instanceId);
        }
        return;
      }
      const cut = parseLinkCut(payload, registryScope);
      if (cut !== null) {
        // Attribution comes from the HOST STAMP, never the payload — the rule this codebase already
        // applies to cross-window drags. Any same-origin window could otherwise file a cut in
        // another window's name, and this is the message whose effect is deleting user links.
        const attributed: LinkCut = { ...cut, by: fromWindowId };
        pendingCutsRef.current.set(attributed.instanceId, attributed);
        panelLinks.applyCut(attributed);
        scheduleSave();
        return;
      }
      const registry = parseRegistryPayload(payload, registryScope);
      if (registry !== null) {
        if (registry.swpRegistry === 'fragment') {
          if (registry.fragment.savedKey !== savedKeyRef.current) {
            mirrorRef.current.apply(registry.fragment, fromWindowId);
            // The window demonstrably exists: clear any dismiss tombstone and its prompt entry.
            dismissedKeysRef.current.delete(registry.fragment.savedKey);
            setRestorables((prev) => prev.filter((r) => r.key !== registry.fragment.savedKey));
            notifyTargetListeners(); // move-target observers refresh (retained for #119)
            scheduleMergeSaveRef.current(); // no-op unless this window is the saver
          }
          return;
        }
        if (registry.swpRegistry === 'announce') {
          publishFragmentRef.current(); // a saver/main is warming its mirror — reply with ours
          // …and with any cut still outstanding (ADR-0031). A window that booted inside the save
          // debounce loaded a PRE-cut document, seeded the edge and published as live — after which
          // the retained-only replay can never reach it and the edge is back for good. Answering the
          // announce is the one moment we know such a window exists and is listening.
          //
          // Safe to re-broadcast: a cut is idempotent and TTL-bounded, and the discharge is GLOBAL —
          // a re-linked instance is in no window's pending set, so nobody re-broadcasts a discharged
          // cut. (If that ever stopped holding, this line would resurrect the deleted-re-link bug.)
          for (const outstanding of pendingCutsRef.current.values()) {
            connection.broadcastToWindows({
              swpLink: 'cut',
              scope: registryScope,
              cut: outstanding,
            });
          }
          return;
        }
        if (registry.swpRegistry === 'dismissWindow') {
          // Cluster tombstone (Codex !285): record it locally (succession-safe) + drop any
          // prompt entry; the CURRENT saver prunes the document now.
          dismissedKeysRef.current.add(registry.savedKey);
          setRestorables((prev) => prev.filter((r) => r.key !== registry.savedKey));
          scheduleMergeSaveRef.current();
          return;
        }
        // If the closing window is the current drag source, clear its overlay too (#102). The
        // closing window broadcasts its OWN close (the pre-detach hook), so the host-stamped
        // sender IS the closing window — identity never derives from payload content (trust
        // model; Codex MR !287 round 1).
        if (dragOverlayRef.current?.sourceWindowId === fromWindowId) {
          clearDragOverlay();
        }
        // Same for a pick (ADR-0031): the lease would clear it eventually, but fifteen seconds of
        // click-eating overlay after an ordinary window close is a bug the drag already declined to
        // ship. Expiry stays the backstop for the case that sends nothing at all — a killed window.
        if (pickOverlayRef.current?.sourceWindowId === fromWindowId) {
          clearPickOverlay();
        }
        mirrorRef.current.remove(registry.savedKey);
        notifyTargetListeners(); // move-target observers refresh (retained for #119)
        scheduleMergeSaveRef.current();
        return;
      }
      const pick = parsePickPayload(payload, registryScope);
      if (pick !== null) {
        if (pick.swpPick === 'start') {
          // Identity from the HOST STAMP, never the payload — the same trust rule the drag applies.
          showPickOverlay(fromWindowId, pick.pickId, pick.panelId, pick.beat);
          return;
        }
        if (pick.swpPick === 'end') {
          // Recorded FIRST, so a beat that was already in flight when this arrived cannot reinstall
          // the overlay we are about to clear.
          rememberPickEnded(pick.pickId);
          // AUTHORITATIVE, not cosmetic. Escape and Cancel work in any window, and a window that is
          // not the requester has no other way to stop the mode. Guarded on OUR live pick id so a
          // stale end cannot cancel a newer pick.
          if (activePickRef.current?.pickId === pick.pickId) {
            const active = activePickRef.current;
            clearInterval(active.beat);
            activePickRef.current = undefined;
            // No re-broadcast: the sender already told everyone, and echoing would be one more
            // message racing the next pick.
          }
          const overlay = pickOverlayRef.current;
          if (overlay !== null && overlay.pickId === pick.pickId) {
            clearPickOverlay();
          }
          return;
        }
        if (pick.swpPick === 'ack') {
          // We are the window that CLICKED. Show a refusal; a success needs nothing said, because
          // the overlay falling and the indicator changing already say it.
          // Guarded on the pick it ANSWERS: a refusal for a finished pick would otherwise surface
          // over a newer one's overlay, telling this user their live pick was cancelled.
          if (pick.outcome === 'refused' && pickOverlayRef.current?.pickId === pick.pickId) {
            setPickNotice(pick.reason ?? 'That panel could not be linked.');
          }
          return;
        }
        // 'picked' — REQUESTER side. The guard is "is there a live pick", not "does the id match":
        // a cancel in one window and a click in another race, and a `picked` that arrives after the
        // end carries a perfectly matching pickId. Matching alone would create an edge for a pick
        // the user already cancelled — the drag's `consumed` flag exists for the same reason.
        const active = activePickRef.current;
        const answer = (outcome: 'linked' | 'refused', reason?: string): void => {
          connection.sendToWindow(fromWindowId, {
            swpPick: 'ack',
            scope: registryScope,
            pickId: pick.pickId,
            outcome,
            ...(reason !== undefined ? { reason } : {}),
          });
        };
        if (active === undefined || active.pickId !== pick.pickId) {
          answer('refused', 'That link request was already cancelled.');
          return;
        }
        // The sink must still be OURS and still be the same panel. A pick is user-paced, so it can
        // close, reopen (a new identity under the same id) or move to another window in between —
        // and a write to a panel we no longer own is pruned by the next save, which looks exactly
        // like a link that worked and then vanished.
        const controller = controllerRef.current;
        const stillOurs =
          controller !== undefined &&
          controller.panels().some((panel) => panel.id === active.panelId) &&
          panelFramework.get(active.panelId)?.instanceId === active.instanceId;
        if (!stillOurs) {
          endOwnPickRef.current();
          answer('refused', 'The panel that asked for the link is no longer here.');
          return;
        }
        // These two are MIS-CLICKS, not failures: the pick stays live and the clicking window is
        // told why, exactly as it is for a panel that emits nothing. Ending the mode here would make
        // the user restart it for aiming badly — and the panel they actually wanted is one click
        // away under the overlay they would have just lost.
        if (pick.instanceId === active.instanceId) {
          answer('refused', 'A panel cannot follow itself.');
          return;
        }
        if (panelLinks.sources(active.panelId).includes(pick.instanceId)) {
          answer('refused', 'That panel is already a source.');
          return;
        }
        panelLinks.link(active.panelId, pick.instanceId);
        // The same discharge the list path performs: re-linking answers an outstanding cut, and a
        // cut that outlived its purpose would undo the answer at the next replay.
        pendingCutsRef.current.delete(pick.instanceId);
        connection.broadcastToWindows({
          swpLink: 'relink',
          scope: registryScope,
          instanceId: pick.instanceId,
          at: Date.now(),
        });
        scheduleSave();
        answer('linked');
        endOwnPickRef.current();
        return;
      }
      const drag = parseDragPayload(payload, registryScope);
      if (drag !== null) {
        if (drag.swpDrag === 'start') {
          // TARGET: the single-overlay-slot arbitration (overlayDecision): a fresh start
          // replaces (latest wins), a start for the drag already shown renews its lease, and a
          // heartbeat installs only into an empty slot — a delayed beat from an older drag can
          // never retarget the overlay. The timer is a LEASE the heartbeats renew — expiry
          // means the source is gone or stuck (dragend is never the only cleanup).
          const decision = overlayDecision(dragOverlayRef.current, {
            sourceWindowId: fromWindowId,
            dragId: drag.dragId,
            beat: drag.beat,
          });
          if (decision === 'ignore') {
            return;
          }
          if (decision === 'install') {
            dragOverlayRef.current = {
              sourceWindowId: fromWindowId,
              dragId: drag.dragId,
              panelId: drag.panelId,
              // Titled from OUR catalog (same metadata everywhere).
              title: modelRef.current.panels.get(drag.panelId)?.title ?? drag.panelId,
            };
            setDragOverlay(dragOverlayRef.current);
          }
          if (overlayTtlRef.current !== undefined) {
            clearTimeout(overlayTtlRef.current);
          }
          overlayTtlRef.current = setTimeout(clearDragOverlay, DRAG_OVERLAY_TTL_MS);
          return;
        }
        if (drag.swpDrag === 'end') {
          // Clear ONLY the matching overlay — an old source's end must not hide a newer one.
          const current = dragOverlayRef.current;
          if (
            current !== null &&
            current.sourceWindowId === fromWindowId &&
            current.dragId === drag.dragId
          ) {
            clearDragOverlay();
          }
          return;
        }
        // 'drop' — SOURCE side. Explicit, bounded validation (design gate): we must have
        // broadcast this exact drag (active, or ended within the grace), it must not already
        // be consumed (first accepted drop wins — single-consumer), we must still host the
        // panel, and the sender must not be us.
        const active = activeDragRef.current;
        const controller = controllerRef.current;
        if (
          !active ||
          !controller ||
          active.consumed === true ||
          active.dragId !== drag.dragId ||
          active.panelId !== drag.panelId ||
          fromWindowId === connection.windowId() ||
          (active.endedAtMs !== undefined && Date.now() - active.endedAtMs > DROP_GRACE_MS) ||
          !controller.panels().some((p) => p.id === drag.panelId)
        ) {
          return;
        }
        active.consumed = true;
        if (active.endedAtMs === undefined) {
          // The drop beat our native dragend: record it — executed after dragend, or after the
          // fallback tick if dragend never fires (never close a tab mid-native-drag).
          if (pendingDropRef.current !== undefined) {
            clearTimeout(pendingDropRef.current.fallback);
          }
          pendingDropRef.current = {
            dragId: drag.dragId,
            panelId: drag.panelId,
            targetWindowId: fromWindowId,
            fallback: setTimeout(() => {
              const pending = pendingDropRef.current;
              if (pending && pending.dragId === drag.dragId) {
                pendingDropRef.current = undefined;
                executeDropRef.current(pending.panelId, pending.targetWindowId);
              }
            }, DROP_FALLBACK_MS),
          };
          return;
        }
        executeDropRef.current(drag.panelId, fromWindowId);
        return;
      }
      const message = parseMovePayload(payload);
      if (message === null) {
        return;
      }
      if (message.swpMove === 'adoptReady') {
        const pending = pendingMovesRef.current.get(message.adoptId);
        if (pending) {
          connection.sendToWindow(fromWindowId, {
            swpMove: 'panelOpen',
            adoptId: message.adoptId,
            capture: pending.capture,
          });
        }
        return;
      }
      if (message.swpMove === 'panelRefused') {
        // The target says it definitely did not take the panel (ADR-0031). Reopen it here with the
        // identity it left with — unlike the timeout, there is no ambiguity about a second live
        // copy, so nothing following this panel needs to be orphaned.
        //
        // The five steps are the ack path's, in its order, and the second is not bookkeeping: a
        // non-empty pending-moves map gates publishFragment, saveWorkspace AND scheduleSave, so a
        // handler that only cleared its timer would leave this window unable to save or publish for
        // the rest of the session. An adoptId with no pending entry is ignored, as the ack does.
        const pending = pendingMovesRef.current.get(message.adoptId);
        if (pending) {
          if (pending.timer !== undefined) {
            clearTimeout(pending.timer);
          }
          pendingMovesRef.current.delete(message.adoptId);
          const current = controllerRef.current;
          if (current) {
            openFromCapture(current, pending.capture, 'carry');
          }
          scheduleSave();
          notificationRef.current?.center.raise({
            severity: 'warning',
            title: 'Move failed',
            body: 'The other window could not take the panel; it was reopened here.',
          });
        }
        return;
      }
      if (message.swpMove === 'panelAdopted') {
        const pending = pendingMovesRef.current.get(message.adoptId);
        if (pending) {
          if (pending.timer !== undefined) {
            clearTimeout(pending.timer);
          }
          pendingMovesRef.current.delete(message.adoptId); // commit: the removal may now persist
          scheduleSave();
          connection.recordAction('panel.moveToWindow.adopted', {
            panelId: pending.capture.panelId,
          });
        }
        return;
      }
      // panelOpen — either OUR boot-adoption nonce (a window opened FOR this move, v1), or a
      // DIRECT move into this already-live window (slice 3; sent over windowSend by a peer).
      if (adoption !== null && message.adoptId === adoption.adoptId) {
        if (!adoptedRef.current) {
          const controller = controllerRef.current;
          if (!controller) {
            return; // layout not ready yet — the source re-sends on our next adoptReady
          }
          adoptedRef.current = true;
          if (announceTimerRef.current !== undefined) {
            clearInterval(announceTimerRef.current);
            announceTimerRef.current = undefined;
          }
          openFromCapture(controller, message.capture, 'carry');
          // Ask the others for their fragments: this window was created by a move, so its mirror is
          // empty, and anything resolving a peer's panel by NAME — the link badge, the link picker —
          // reads blank until some peer happens to change (ADR-0031).
          connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
          // Publish THIS window's fragment BEFORE the ack (same ordered channel): the source's
          // mirror then holds the panel's new home before its commit-save can run — a merge can
          // never observe the panel in neither window (Codex !284).
          publishFragmentRef.current();
        }
        connection.sendToWindow(fromWindowId, {
          swpMove: 'panelAdopted',
          adoptId: message.adoptId,
        });
        return;
      }
      // Direct move: idempotent per adoptId (a re-send only re-acks); if this window already
      // hosts the panel id, keep ITS state — never clobber with the capture. (It is not focused
      // either: `alreadyOpen` skips `openFromCapture` entirely, so nothing calls `setActive`.)
      const controller = controllerRef.current;
      // The two paths below that BAIL OUT refuse rather than falling silent (ADR-0031). Silence is
      // indistinguishable from a lost ack, so the source waits out its timeout and then has to
      // assume the panel might be alive here — which forces it to re-mint the identity and orphan
      // everything following it. In both cases this window knows perfectly well that it did not
      // take the panel, and saying so lets the source reopen it unchanged and at once. Refusal and
      // ack are mutually exclusive per adoptId: sending both would let an ack win the race and
      // commit the source's removal for a panel nobody has.
      const refuse = (): void => {
        connection.sendToWindow(fromWindowId, {
          swpMove: 'panelRefused',
          adoptId: message.adoptId,
        });
      };
      if (!controller) {
        refuse(); // not ready (registry raced) — the source keeps the panel, identity intact
        return;
      }
      if (pendingMovesRef.current.size > 0) {
        // This window is MID-MOVE itself: its fragment publish is suppressed (the pending
        // removal must not leak), so the pre-ack publish guarantee cannot hold for an incoming
        // adoption — do NOT adopt. Cross-moves are a rare race; failing toward the source never
        // loses the panel (Codex !286).
        refuse();
        return;
      }
      const incomingId = message.capture.instanceId;
      if (
        incomingId !== undefined &&
        [...panelFramework].some(
          ([panelId, entry]) =>
            entry.instanceId === incomingId && panelId !== message.capture.panelId
        )
      ) {
        // The same invariant as the panel-id collision above, seen from the other side: adopting
        // would put two panels on one `panel:<I>` channel, which is the whole reason the identity
        // exists. Unreachable from a healthy state — the lost-ack and cross-move races are covered
        // by the timeout's re-mint — but a forged or half-merged capture is not a healthy state.
        //
        // This is the only refusal that marks the adoptId processed, and deliberately: the other two
        // are TRANSIENT (no controller yet, a move in flight) and must let a re-send through, while
        // a collision is a property of the capture and will still hold on the re-send. The cost is
        // that a re-delivered `panelOpen` then falls to the ack below — a refusal AND an ack for one
        // adoptId, which ADR-0031 forbids. It is inert (the source dropped its pending entry on the
        // first refusal, so the stray ack no-ops) and the alternative is worse: without the mark, a
        // re-send arriving after the collision cleared would open the panel in both windows.
        refuse();
        return;
      }
      if (!processedAdoptsRef.current.has(message.adoptId)) {
        processedAdoptsRef.current.add(message.adoptId);
        const alreadyOpen = controller.panels().some((p) => p.id === message.capture.panelId);
        if (!alreadyOpen) {
          openFromCapture(controller, message.capture, 'carry');
        }
        // `alreadyOpen` COALESCES, and still acks: the target keeps its own copy and the source's
        // closes, so one panel survives (drag-failure-paths.spec.ts pins it). The moved copy is
        // discarded, which under ADR-0031 also ends its identity — the same loss as closing the
        // panel, and the same rule: a link lives as long as both its endpoints do. That is a
        // deliberate merge of two panels into one, not the silent ack-and-discard the refusal
        // above exists to remove; refusing here would leave the panel in BOTH windows and make a
        // drag onto a window that already shows it do nothing at all.
        publishFragmentRef.current(); // pre-ack, as above: the panel's new home reaches the mirror first
      }
      connection.sendToWindow(fromWindowId, { swpMove: 'panelAdopted', adoptId: message.adoptId });
    });
  }, [
    connection,
    adoption,
    openFromCapture,
    panelFramework,
    scheduleSave,
    registryScope,
    notifyTargetListeners,
    clearDragOverlay,
  ]);

  // Restore ONE saved window's fragment into this window's dock (used by the main boot and the
  // #swpRestoreKey secondary boot): seed the view-state + framework maps BEFORE the tree rebuild
  // (restore-before-subscribe), re-join link channels, roll everything back on a bad layout.
  const restoreFragment = useCallback(
    (controller: LayoutController, fragment: WorkspaceWindow): void => {
      const previousViewState = viewStateRef.current;
      const previousFramework = new Map(panelFramework);
      let mintedIds = false;
      restoringRef.current = true;
      try {
        viewStateRef.current = new Map(Object.entries(fragment.viewState));
        panelFramework.clear();
        for (const [panelId, framework] of Object.entries(fragment.panelFramework)) {
          const sources =
            Array.isArray(framework.linkSources) && framework.linkSources.length > 0
              ? [...framework.linkSources]
              : undefined;
          const settings = framework.settings;
          const instanceId = framework.instanceId;
          const linkKept = framework.linkKept;
          // A settings-only entry is kept: before ADR-0028 an entry without a channel was dropped
          // here, which would have discarded a panel whose only framework state is its overrides.
          // `instanceId` is on the same footing (ADR-0031), and this loop is the reason it has to be
          // named twice: it does not pass entries THROUGH, it rebuilds each one from fields it knows,
          // so a field missing here is dropped on every restore even though the document parser kept
          // it — links that survive a save and vanish on reload.
          if (
            sources !== undefined ||
            settings !== undefined ||
            instanceId !== undefined ||
            linkKept !== undefined
          ) {
            panelFramework.set(panelId, {
              ...(instanceId !== undefined && { instanceId }),
              ...(sources !== undefined && { linkSources: sources }),
              ...(settings !== undefined && { settings }),
              // ADR-0050 D3: named here too — this loop rebuilds each entry from the fields it knows.
              ...(linkKept !== undefined && { linkKept }),
            });
          }
        }
        controller.restore(fragment.layout, resolveMount);
        // Mint an identity for every restored panel that has none (ADR-0031). This is the one path
        // that CANNOT be driven off the framework entries: it rebuilds panels from a dock layout,
        // and in any document written before ADR-0031 a panel with neither a channel nor settings
        // has no entry at all — which is most panels. Enumerating entries would mint nothing and
        // leave the linking model's invariant (every live panel has an identity) empty on the first
        // restore of an existing workspace. Inside the `try`, so a layout that fails to restore
        // rolls the mints back with it.
        mintedIds = ensureInstanceIds(
          panelFramework,
          controller.panels().map((panel) => panel.id)
        );
        // Rejoin each restored panel's SOURCE channels on the worker bus so it re-syncs from their
        // retained context.
        // Additive since ADR-0031 — it joins and never leaves, which is safe only because both callers
        // gate on `controller.isEmpty()`, so this cannot run over a populated window. Worth saying:
        // `panelFramework.clear()` a few lines above reads like a full reset of link state, and it no
        // longer resets the bus.
        for (const [panelId, entry] of panelFramework) {
          panelLinks.seed(panelId, entry.linkSources ?? []);
        }
        // Hand the restored panel-scope overrides to the settings service (ADR-0028). NOT part of
        // `SettingsService.load()`: that runs off the connection status effect and applies once, long
        // before the workspace fragment exists, so panel values would never land.
        hydratePanelSettingsRef.current(panelFramework);
      } catch {
        // Structurally-valid-but-bad layout — restore rolls the dock tree back; roll the state
        // maps back too so they can't outlive a layout that was never installed. The mint debt goes
        // with them: a throw AFTER the mints (rejoining the bus, hydrating panel settings) would
        // otherwise schedule a save of the rolled-back — on a boot restore, empty — framework map,
        // dropping every panel's channel and overrides for this window.
        mintedIds = false;
        viewStateRef.current = previousViewState;
        panelFramework.clear();
        for (const [panelId, channel] of previousFramework) {
          panelFramework.set(panelId, channel);
        }
      } finally {
        restoringRef.current = false;
        if (mintedIds) {
          // The ids exist only in memory until a DOCUMENT write carries them, and neither of the
          // two gates in the way is open yet during a boot restore: `scheduleSave` is a no-op until
          // the load settles, and a window that is not (yet) the saver only publishes its fragment.
          // Publishing is still worth doing — a saver peer merges our fragment, ids and all — but it
          // does not discharge the debt, so record it and let whichever gate opens last pay it.
          mintedIdsUnsavedRef.current = true;
          scheduleSaveRef.current();
        }
      }
    },
    [connection, panelFramework, resolveMount]
  );

  const handleLayoutReady = useCallback(
    (controller: LayoutController): void => {
      controllerRef.current = controller;
      // Cross-window drag intent (#102): surface Dockview's tab-drag start (ref-indirected so
      // this callback's identity doesn't churn on the drag handler's deps). Disposed on
      // unmount like the onChange subscription below.
      offWillDragRef.current = controller.onWillDragPanel((panelId, nativeEvent) => {
        beginPanelDragRef.current(panelId, nativeEvent);
      });
      // Coalesce the link reconcile onto a microtask so a within-window MOVE that fires a synchronous
      // remove→add doesn't transiently forget the moved panel's channel (issue #58 item 1); it reads the
      // live set only after the burst settles. A genuine close still forgets, one tick later.
      const scheduleReconcile = coalesceReconcile(() => {
        // Reconcile drops a closed panel's whole framework entry — channel AND panel-scope settings
        // (ADR-0028). The settings service keeps its OWN value map keyed by panelId, so the document
        // and the live service would otherwise disagree within a session: reopen the panel and it
        // still resolves overrides the workspace has already discarded. Clear what was pruned.
        const before = new Set(panelFramework.keys());
        panelLinks.reconcile(new Set(controller.panels().map((panel) => panel.id)));
        for (const panelId of before) {
          if (!panelFramework.has(panelId)) {
            settingsService.applyExternal('panel', panelId, []);
          }
        }
      });
      // Wire autosave FIRST so no layout change is missed — including the pending views flushed just
      // below and any view the user opens while the saved workspace is still loading. The restore
      // itself is excluded via restoringRef so it isn't immediately saved back over itself.
      offChangeRef.current = controller.onChange(() => {
        scheduleReconcile();
        scheduleSave();
        cancelDragOnPanelCloseRef.current(); // a panel close mid-drag cancels the drag (#102)
        // …and mid-PICK ends the pick (ADR-0031 termination path 5). Same stream, same reason: a
        // polled check would leave a close-and-reopen movable inside the polling gap. The pick's
        // own check is keyed on the captured instance id, so a reopen under the same panel id reads
        // as gone rather than as never having left.
        cancelPickOnPanelCloseRef.current();
      });

      const queued = pendingViewsRef.current;
      pendingViewsRef.current = [];
      for (const viewId of queued) {
        openWith(controller, viewId);
      }

      // An ADOPTED window (cross-window move v1): skip the ENTIRE boot layout path — no restore,
      // no first-run defaults (design gate) — and announce readiness to the opener, retrying
      // until the panel arrives (or giving up; the source's own timeout reopens it there). The
      // announce starts only now: the layout controller is ready and the message loop is wired.
      if (adoption !== null) {
        settleLoad(); // nothing to load; keeps later logic consistent
        // An adopted window persists in v2: mint its saved key + claim its identity (epoch fences
        // its registry fragments) BEFORE announcing readiness — the panelOpen handler publishes
        // this window's fragment synchronously pre-ack, which needs the epoch bound (Codex !284).
        const adoptionKey = mintSavedKey();
        void claimWindowIdentity(initialModel.app.id, DEFAULT_WORKSPACE_ID, adoptionKey).then(
          (claim) => {
            if (disposedRef.current) {
              claim.release();
              return;
            }
            savedKeyRef.current = adoptionKey;
            windowEpochRef.current = claim.epoch;
            identityReleaseRef.current = (): void => {
              claim.release();
            };
            const announce = (): void => {
              connection.sendToWindow(adoption.opener, {
                swpMove: 'adoptReady',
                adoptId: adoption.adoptId,
              });
            };
            announce();
            announceTimerRef.current = setInterval(announce, ADOPT_READY_INTERVAL_MS);
          }
        );
        announceGiveUpRef.current = setTimeout(() => {
          announceGiveUpRef.current = undefined;
          if (announceTimerRef.current !== undefined) {
            clearInterval(announceTimerRef.current);
            announceTimerRef.current = undefined;
          }
        }, ADOPT_READY_GIVE_UP_MS);
        return;
      }

      // A RESTORED secondary (#swpRestoreKey, the OQ5 prompt's window.open): claim the saved
      // key's identity — denied ⇒ that window is already open somewhere (boot scratch); granted
      // ⇒ load the SHARED document and restore THIS window's own fragment (no capture handoff).
      // No prompt, no defaults in secondaries.
      if (restoreKey !== null) {
        void claimWindowIdentity(initialModel.app.id, DEFAULT_WORKSPACE_ID, restoreKey).then(
          (claim) => {
            if (disposedRef.current) {
              claim.release();
              return;
            }
            if (!claim.granted) {
              const scratchKey = mintSavedKey();
              void claimWindowIdentity(initialModel.app.id, DEFAULT_WORKSPACE_ID, scratchKey).then(
                (scratch) => {
                  if (disposedRef.current) {
                    scratch.release();
                    return;
                  }
                  savedKeyRef.current = scratchKey;
                  windowEpochRef.current = scratch.epoch;
                  identityReleaseRef.current = (): void => {
                    scratch.release();
                  };
                  // A freshly minted key holds exactly what this window holds and can clobber
                  // Same warming as the plain-boot scratch branch below, and in the same place —
                  // inside the claim, after the identity it depends on. A restore that lost its
                  // claim becomes an ordinary scratch window, and an ordinary scratch window is
                  // invisible to its peers until it says otherwise.
                  publishFragmentRef.current();
                  connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
                }
              );
              settleLoad();
              return;
            }
            savedKeyRef.current = restoreKey;
            windowEpochRef.current = claim.epoch;
            identityReleaseRef.current = (): void => {
              claim.release();
            };
            void connection.workspaces.load(workspaceDocId).then(
              (entry) => {
                if (disposedRef.current) {
                  return;
                }
                const parsed = entry?.document ? parseWorkspace(entry.document) : null;
                const fragment = parsed?.windows.find((w) => w.key === restoreKey);
                if (parsed) {
                  lastParsedRef.current = parsed; // saver-accession fallback state
                }
                if (!fragment) {
                  // A stale restore URL (the fragment was dismissed/pruned meanwhile): do NOT
                  // resurrect the key as an empty saved window (Codex !285) — release the claim
                  // and degrade to a scratch identity.
                  identityReleaseRef.current?.();
                  identityReleaseRef.current = undefined;
                  savedKeyRef.current = undefined;
                  windowEpochRef.current = 0;
                  const scratchKey = mintSavedKey();
                  void claimWindowIdentity(
                    initialModel.app.id,
                    DEFAULT_WORKSPACE_ID,
                    scratchKey
                  ).then((scratch) => {
                    if (disposedRef.current) {
                      scratch.release();
                      return;
                    }
                    savedKeyRef.current = scratchKey;
                    windowEpochRef.current = scratch.epoch;
                    identityReleaseRef.current = (): void => {
                      scratch.release();
                    };
                    // A restore key whose fragment is gone from the document degrades to a scratch
                    // window — the same state as the two branches below, so it warms the same way.
                    publishFragmentRef.current();
                    connection.broadcastToWindows({
                      swpRegistry: 'announce',
                      scope: registryScope,
                    });
                  });
                  settleLoad();
                  return;
                }
                if (controller.isEmpty()) {
                  connection.recordAction('workspace.load', {
                    detail: { id: workspaceDocId, window: restoreKey },
                  });
                  restoreFragment(controller, fragment);
                }
                // Read the document and restored this key's own fragment: this window now knows
                settleLoad();
                // Announce this window to the registry NOW (not just on the next change): the
                // main window clears its prompt entry when the fragment arrives live.
                publishFragmentRef.current();
                // …and ASK the others for theirs. Publishing is one-way: without this the mirror
                // stays empty until some peer happens to change, and anything that resolves a peer's
                // panel by name reads blank in the meantime — a restored panel that plainly still
                // follows its source, showing no sign of it (ADR-0031). The main window already does
                // this when it warms its own mirror; a secondary needs it for the same reason.
                connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
              },
              () => {
                // The load failed. ASK but do not TELL, exactly as the main path's rejection
                // handler does: this window holds a saved key and has restored nothing, so a
                // fragment from here would assert that the key is empty. An announce only asks,
                // and leaving it out was the same #171 shape one branch over.
                settleLoad();
                connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
              }
            );
          }
        );
        return;
      }

      // Claim the MAIN window identity first (layout-manager.md v2): granted ⇒ this window IS
      // w-main (restore it); denied ⇒ another live main exists — boot as an EMPTY scratch
      // secondary (fresh key, no restore, no defaults) so two normal windows never duplicate
      // the workspace or contend for it. Then restore the saved workspace unless the user
      // already opened something. A corrupt/incompatible document is caught and the shell
      // starts fresh (restore leaves the live layout untouched on a malformed snapshot).
      void claimWindowIdentity(initialModel.app.id, DEFAULT_WORKSPACE_ID, MAIN_WINDOW_KEY).then(
        (claim) => {
          if (disposedRef.current) {
            claim.release();
            return;
          }
          if (!claim.granted) {
            const scratchKey = mintSavedKey();
            void claimWindowIdentity(initialModel.app.id, DEFAULT_WORKSPACE_ID, scratchKey).then(
              (scratch) => {
                if (disposedRef.current) {
                  scratch.release();
                  return;
                }
                savedKeyRef.current = scratchKey;
                windowEpochRef.current = scratch.epoch;
                identityReleaseRef.current = (): void => {
                  scratch.release();
                };
                // WARM THE MIRROR, both ways — INSIDE the claim, because both halves depend on
                // the identity assigned just above. `publishFragment` bails while the epoch is 0
                // and the saved key undefined, and those are set one microtask after this branch
                // is entered: called outside, the publish is not stale, it is SILENT. (Which is
                // how the first version of this fix shipped a paragraph describing a broadcast
                // that never happened — the announce half worked and made it look fixed.)
                //
                //  - PUBLISH, so the other windows learn this one exists and what it holds. That
                //    is the direction "Move to window…" needs: without it, window 1 cannot offer
                //    a freshly-opened, still-empty window 2 as a destination.
                //  - ANNOUNCE, so they publish back. Publishing is one-way, and a window that has
                //    only booted has never had a layout CHANGE to publish off — which is the only
                //    other thing that triggers it.
                //
                // Without both, two windows are invisible to each other until one happens to open,
                // close or move a panel, and everything resolving a peer's panel by NAME reads
                // blank until then: the tab's link indicator, and the by-name link list, which
                // offers nothing at all.
                publishFragmentRef.current();
                connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
              }
            );
            settleLoad();
            return;
          }
          savedKeyRef.current = MAIN_WINDOW_KEY;
          windowEpochRef.current = claim.epoch;
          identityReleaseRef.current = (): void => {
            claim.release();
          };
          void connection.workspaces.load(workspaceDocId).then(
            (entry) => {
              // The load has settled: autosave may proceed from here (suppressed during restore below).
              settleLoad();
              if (disposedRef.current || !controller.isEmpty()) {
                return; // disposed, or the user already opened something during the load window
              }
              if (!entry || !entry.document) {
                // No saved workspace → open the app's default views (first-run layout). Suppress autosave
                // during the opens so a fresh session always starts from defaults until the user changes the
                // layout (which then persists). A present-but-empty saved layout is honoured by the restore
                // path below, so an intentional empty workspace is never re-seeded with defaults. The first
                // panel anchors the layout; the rest TILE into TWO columns — each 'below' references the
                // panel two slots earlier, so splits distribute across both columns instead of repeatedly
                // halving the anchor (a 5th default left the anchor at 1/8 height — #124 review).
                // The application's first run (ADR-0049), from the model as it stands now.
                const firstRun = modelRef.current.defaultWorkspace;
                // Only ids this model has: the rest are placed RELATIVE to the first, so an unknown
                // first id (a client reading an unvalidated document) used to open nothing at all.
                const defaultPanels = firstRun?.panels.filter(
                  // The notifications panel is the shell's, not the model's; a published document cannot
                  // name it (publish refuses an unknown first-run panel), so this is leniency only.
                  (id) => id === NOTIFICATIONS_PANEL_ID || modelRef.current.panels.has(id)
                );
                const defaultLinks = firstRun?.links;
                if (defaultPanels && defaultPanels.length > 0) {
                  restoringRef.current = true;
                  try {
                    const [anchor, ...rest] = defaultPanels;
                    if (anchor !== undefined) {
                      openWith(controller, anchor);
                      rest.forEach((panelId, i) => {
                        openWith(controller, panelId, {
                          referencePanelId: i < 2 ? anchor : (rest[i - 2] ?? anchor),
                          direction: i === 0 ? 'right' : 'below',
                        });
                      });
                    }
                    // First-run default EDGES (ADR-0031, replacing #92's default channels): a
                    // showcase app can ship "the blotter follows the watchlist" without the user
                    // drawing it. Resolved to instance ids here — eager minting is what makes that
                    // possible, since every opened panel already has one.
                    //
                    // Applied via `seed`, which records NO audit: a default is not a user action,
                    // the same reason the first-run `panel.open` is not audited. Only for panels
                    // that actually OPENED — `openWith` skips one with missing metadata, and a
                    // configured id that never opened must not ghost-join the bus. Under
                    // `restoringRef`, so this does not autosave until the first genuine user
                    // change; the panelFramework map is then serialized with the layout.
                    const opened = new Set(controller.panels().map((panel) => panel.id));
                    for (const [sinkId, sourceIds] of Object.entries(defaultLinks ?? {})) {
                      if (!opened.has(sinkId)) {
                        continue;
                      }
                      const sources = sourceIds
                        .filter((sourceId) => opened.has(sourceId))
                        .map((sourceId) => panelFramework.get(sourceId)?.instanceId)
                        .filter((id): id is string => id !== undefined);
                      if (sources.length === 0) {
                        continue;
                      }
                      panelLinks.seed(sinkId, sources);
                    }
                  } finally {
                    restoringRef.current = false;
                  }
                }
                return;
              }
              const parsed = parseWorkspace(entry.document);
              if (!parsed) {
                // Corrupt/incompatible document — start fresh rather than restore something we can't read.
                return;
              }
              // Retain the FULL parse (all windows): if this window later accedes as the saver, the
              // not-live fragments merge from here (and accession re-loads anyway).
              lastParsedRef.current = parsed;
              // This (lock-granted) main window restores ONLY ITS OWN fragment; the rest are offered
              // by the restore prompt (slice 2) and persist untouched meanwhile.
              const mainWindow = parsed.windows.find((w) => w.key === MAIN_WINDOW_KEY);
              if (!mainWindow) {
                return; // a doc with no main fragment (edge) — start fresh, fragments persist
              }
              connection.recordAction('workspace.load', { detail: { id: workspaceDocId } });
              restoreFragment(controller, mainWindow);
              // The OQ5 restore prompt: offer every OTHER saved window (none are live yet — this
              // main window just booted). Each Reopen click is its own user gesture (popup-safe).
              // Non-main saved windows that actually HOLD something. Offering "Reopen — 0 panels"
              // is an invitation to restore nothing; the saver PRUNES these from the document (see
              // `saveWorkspace`), so this filter is what the user sees while one is still in a
              // document written before that pruning existed. A live secondary whose user closed
              // its last panel could already produce one on the change path — the boot publish
              // (#171) only makes it common.
              const others = parsed.windows
                .filter((w) => w.key !== MAIN_WINDOW_KEY)
                .map((w) => ({ key: w.key, panelCount: countPanels(w.layout) }))
                .filter((w) => w.panelCount > 0);
              if (others.length > 0) {
                setRestorables(others);
              }
              // TELL, then ASK — both halves, because each fixes a different direction and an
              // announce cannot substitute for a publish: it carries no `savedKey`, so a peer that
              // receives one learns that SOMEBODY is asking, never who or what they hold.
              //
              // Publishing here fixes the direction an earlier round of this MR left broken while
              // its comment claimed otherwise: close window 1 while a scratch window 2 stays open,
              // then open a new window 1. It claims `w-main` and restores. The announce below gets
              // window 2 to publish, so window 1 sees window 2 — and window 2 still could not see
              // window 1, because nothing had told it. Safe from here: this runs after
              // `restoreFragment` above, so the fragment carries the restored layout rather than an
              // empty assertion about a key that holds something.
              //
              // The announce is unconditional on the document naming other saved windows. It used
              // to sit inside the branch above, but it is looking for SAVED peers to prompt about,
              // and a live peer need not be in the document at all. A live fragment arriving still
              // clears its prompt entry (Codex !285): `setRestorables` commits before this, and the
              // reply crosses a postMessage boundary.
              //
              // NOT "on every path": four early returns sit above this inside the same callback
              // (the user already opened something, no saved document, a corrupt document, a
              // document with no main fragment). Those still neither ask nor tell — the same #171
              // shape, for the main window, recorded rather than claimed fixed.
              publishFragmentRef.current();
              connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
            },
            () => {
              // The load failed (e.g. a request TIMEOUT — `workspaces.load` rejects on one, so this
              // is a slow boot, not an exotic state). ASK, but do not TELL. This window holds
              // `w-main`'s claim and has restored NOTHING, so a fragment from here would assert
              // that `w-main` is empty — and a saver peer applies a live fragment over the retained
              // one, rewriting the user's saved main layout to nothing. An announce only asks.
              //
              // Not publishing is the whole guard: an earlier round published here and added a
              // `layoutKnownRef` gate to make it safe, which was worse in three ways — the gate was
              // untested (deleting it left the suite green), it never un-latched, so a window whose
              // load timed out could never publish again for the rest of its life, and that broke
              // the pre-ack publish an adoption relies on to keep a moved panel from being in
              // neither window. Simply not publishing needs no gate and has no failure mode.
              //
              // A load timeout has a SEPARATE and larger problem this MR does not address: the
              // saver still writes, with `lastParsedRef` null, so the document collapses to this
              // window alone and every other saved window is dropped. Filed rather than fixed here.
              settleLoad();
              connection.broadcastToWindows({ swpRegistry: 'announce', scope: registryScope });
            }
          );
        }
      );
    },
    [
      openWith,
      connection,
      scheduleSave,
      panelLinks,
      adoption,
      initialModel.app.id,
      restoreFragment,
      restoreKey,
      settleLoad,
      registryScope,
    ]
  );

  // Tear down on unmount (e.g. logout): mark disposed (so a late load() bails), clear the autosave
  // timer, and drop the change subscription.
  useEffect(
    () => () => {
      disposedRef.current = true;
      if (saveTimerRef.current !== undefined) {
        clearTimeout(saveTimerRef.current);
      }
      offChangeRef.current?.();
      offWillDragRef.current?.();
      // Cross-window move hygiene (Codex !283): kill every pending-move timer (a late timeout
      // must not reopen against a disposed controller) and drop the held captures; stop an
      // adopted window's announce loop so no stale adoptReady outlives the shell.
      for (const pending of pendingMovesRef.current.values()) {
        if (pending.timer !== undefined) {
          clearTimeout(pending.timer);
        }
      }
      pendingMovesRef.current.clear();
      if (announceTimerRef.current !== undefined) {
        clearInterval(announceTimerRef.current);
        announceTimerRef.current = undefined;
      }
      if (announceGiveUpRef.current !== undefined) {
        clearTimeout(announceGiveUpRef.current);
        announceGiveUpRef.current = undefined;
      }
      // Pick hygiene (ADR-0031): a live pick must NOT outlive the shell. Its heartbeat renews the
      // overlay lease in every other window, and `windowBroadcast` is handled before the worker's
      // connection gate — so an orphaned interval leaves every other window click-blocked and
      // `inert` forever: their Cancel broadcasts an `end` no requester is left to honour, and the
      // next beat re-installs the overlay they just dismissed. The lease can never expire, because
      // it is being renewed. This is reachable on any session loss (`teardownShell` unmounts the
      // shell while the page and the worker port live) under a mode that is user-paced and
      // unbounded. `endOwnPickRef` clears the interval, drops the request and broadcasts the end.
      endOwnPickRef.current();
      if (pickTtlRef.current !== undefined) {
        clearTimeout(pickTtlRef.current);
        pickTtlRef.current = undefined;
      }
      // Drag hygiene (#102): kill the overlay TTL and a recorded drop's fallback tick.
      if (overlayTtlRef.current !== undefined) {
        clearTimeout(overlayTtlRef.current);
        overlayTtlRef.current = undefined;
      }
      if (pendingDropRef.current !== undefined) {
        clearTimeout(pendingDropRef.current.fallback);
        pendingDropRef.current = undefined;
      }
      // Registry/saver hygiene (Codex !284 round 2): a pending fragment publish must not fire
      // after the identity claim is released, and a save settling post-unmount must not enqueue
      // another WS_PUT (the saver lock is gone with this shell).
      if (publishTimerRef.current !== undefined) {
        clearTimeout(publishTimerRef.current);
        publishTimerRef.current = undefined;
      }
      saverRef.current = false;
      saveDirtyRef.current = false;
      // Release the held window-identity claim so a successor (e.g. a re-login shell in this
      // same window, or another window) can claim the saved key (Codex !284).
      identityReleaseRef.current?.();
      identityReleaseRef.current = undefined;
    },
    []
  );

  const openView = useCallback(
    (viewId: string, position?: OpenPanelSpec['position']): void => {
      // User-initiated panel open (catalog click/drag, a notification or row open-view action) — the
      // audit action. The first-run default layout + workspace restore open through openWith directly,
      // so those non-interactive opens are not recorded here. `position` is the catalog drag-out's
      // drop target (ADR-0022 §6); a plain click opens into the active group.
      connection.recordAction('panel.open', { panelId: viewId });
      const controller = controllerRef.current;
      if (controller) {
        openWith(controller, viewId, position);
      } else {
        pendingViewsRef.current.push(viewId);
      }
    },
    [openWith, connection]
  );
  // Keep the stable openView indirection current (used by the notification runtime's openPanel + row
  // open-view actions, which are created in effects keyed on the connection, not on openView).
  useEffect(() => {
    openViewRef.current = openView;
  }, [openView]);

  // Reload a panel on the current definition (the O8 breaking-change badge action): close then reopen so
  // it re-mounts against the latest model (openWith closes over the current model). The stale panel's
  // disposer unregisters its views/badge; the fresh mount registers anew.
  const reloadPanel = useCallback(
    (panelId: string): void => {
      const controller = controllerRef.current;
      if (!controller) {
        return;
      }
      controller.closePanel(panelId);
      openWith(controller, panelId);
      pendingReloadRef.current.delete(panelId); // reopened on the current model — no longer stale
      connection.recordAction('panel.reload', { panelId });
    },
    [openWith, connection]
  );
  useEffect(() => {
    reloadPanelRef.current = reloadPanel;
  }, [reloadPanel]);

  // Raise an FDC3-style intent (#69): resolve the panels that declare they handle it (`PanelModel.intents`),
  // then open the sole handler, disambiguate several via the picker modal, or WARN on none (never silent —
  // that was the whole point). The context is preserved + audited as a SAFE SUMMARY (never the full payload);
  // delivering it INTO the resolved view is a deferred follow-up. Builds the resolver from the LIVE model.
  const raiseIntent = useCallback(
    (intent: string, context?: IntentContext): void => {
      const handlers = createIntentResolver(modelRef.current.panels.values()).resolve(intent);
      const audit = { intent, contextType: context?.type, candidateCount: handlers.length };
      if (handlers.length === 0) {
        notificationRef.current?.center.raise({
          severity: 'warning',
          title: `No handler for “${intent}”`,
          body: 'No open-able panel declares this intent.',
        });
        connection.recordAction('intent.raise', { detail: { ...audit, outcome: 'no-handler' } });
        return;
      }
      if (handlers.length === 1) {
        const only = handlers[0];
        if (only !== undefined) {
          openView(only.panelId);
          connection.recordAction('intent.raise', {
            detail: { ...audit, selectedPanelId: only.panelId, outcome: 'resolved' },
          });
        }
        return;
      }
      const modal: IntentModalState = { intent, handlers, audit }; // ≥2 → the user disambiguates
      intentModalRef.current = modal;
      setIntentModal(modal);
    },
    [openView, connection]
  );

  // Dispatch an action's target to a shell effect (ADR-0019 Phase A/B). `openPanel` opens the referenced
  // panel; `intent` runs the in-app resolver (#69); the supported `builtin`s are `notifications` (the builtin
  // notification panel — the intended affordance vs the catalog/overflow toast) and `settings` (the global
  // settings dialog, #54). An unknown builtin no-ops, so a lowered menu item stays inert (issue #50).
  const dispatchAction = useCallback(
    (target: ActionTarget): void => {
      if (target.kind === 'openPanel') {
        openView(target.panel);
        return;
      }
      if (target.kind === 'intent') {
        raiseIntent(target.intent, target.context);
        return;
      }
      if (target.kind === 'command') {
        return; // command targets need the context + bind — dispatched through invokeAction, not here
      }
      if (target.kind === 'setting') {
        return; // a settings-backed toggle needs its scope + context — dispatched through invokeAction
      }
      if (target.action === 'notifications') {
        openView(NOTIFICATIONS_PANEL_ID);
      } else if (target.action === 'settings') {
        dialogServiceRef.current?.open('dialog.sc-settings');
      } else if (target.action === 'add-panel') {
        dialogServiceRef.current?.open('dialog.sc-panel-catalog');
      }
    },
    [openView, raiseIntent]
  );

  /**
   * Run `submit`, behind the target's `confirm` when it declares one.
   *
   * An unresolvable placeholder ABORTS: the user would otherwise be asked to say yes to a sentence
   * the author did not write, and the next thing that happens is a command.
   */
  const gateOnConfirm = useCallback(
    (target: { confirm?: string }, ctx: ExprContext, submit: () => void): void => {
      if (target.confirm === undefined) {
        submit();
        return;
      }
      const resolved = resolveConfirmMessage(target.confirm, ctx);
      if (resolved.kind === 'unresolved') {
        notificationRef.current?.center.raise({
          severity: 'warning',
          title: 'Not submitted',
          body: `The confirmation could not be shown: {${resolved.placeholder}} has no value here. Nothing was submitted.`,
        });
        return;
      }
      setConfirmPrompt({ message: resolved.message, run: submit });
      dialogServiceRef.current?.open(CONFIRM_DIALOG_ID);
    },
    []
  );

  // Invoke a scoped action against a surface's context (ADR-0019 B5a). Re-checks enablement (never fires a
  // disabled action), routes openPanel/builtin through the dispatcher, and — for a `command` target —
  // evaluates each `bind` expression against the context to prefill the command's form modal. Bind fails
  // closed: an eval error or an unresolved (undefined) value aborts, so a partially-prefilled form never opens.
  const paramsTokenRef = useRef(0);
  const openParamsForm = useCallback((invocation: Omit<ParamsInvocation, 'token'>): void => {
    // One identity per INVOCATION, minted before the round trip so the reply and the mounted form
    // agree about which one they belong to.
    const snapshot: ParamsInvocation = { ...invocation, token: ++paramsTokenRef.current };
    void resolveParamsDefaults(
      // eslint-disable-next-line @typescript-eslint/no-non-null-assertion -- created above, never null
      paramsLoaderRef.current!,
      PARAMS_DIALOG_ID,
      snapshot,
      modelRef.current.app.version
    ).then((outcome) => {
      if (outcome.kind === 'ignore') {
        return; // superseded by a newer invocation — that one owns the dialog now
      }
      if (outcome.kind === 'refuse') {
        notificationRef.current?.center.raise({
          severity: 'warning',
          title: 'Not opened',
          body: outcome.reason,
        });
        return;
      }
      setParamsInvocation({ ...snapshot, initialValues: outcome.values });
      dialogServiceRef.current?.open(PARAMS_DIALOG_ID);
    });
  }, []);

  const invokeAction = useCallback(
    (action: ActionModel, ctx: ExprContext, choice?: string): void => {
      if (!evaluateAction(action, ctx).enabled) {
        return;
      }
      const target = action.target;
      if (choice !== undefined) {
        // A DROPDOWN submits its pick (ADR-0029 §3) — it never reaches the command modal below. The
        // interpreter has already proved the invocation complete: exactly one param unbound, and this
        // is its value.
        const chosenCommand =
          target.kind === 'command' ? modelRef.current.commands.get(target.command) : undefined;
        if (target.kind === 'command' && chosenCommand && trackerRef.current) {
          submitChoice(target, chosenCommand, ctx, choice, {
            tracker: trackerRef.current,
            onFailure: (message) => {
              notificationRef.current?.center.raise({
                severity: 'warning',
                title: 'Not applied',
                body: message,
              });
            },
          });
        }
        // The framework's own picked action (#119). Until this branch existed a dropdown pick reached
        // ONLY a command, so a framework target with a choice fell through here and did nothing —
        // rendered, opened, listed its windows, and dropped the pick on the floor.
        //
        // The panel comes from the invocation CONTEXT, which is what makes one global action serve
        // every header: the surface says which panel it is, so a control pinned into `panel.prices`'s
        // header moves that panel and no other. No panel in context (a menu bar, say) means there is
        // nothing to move, and the pick is refused rather than guessed.
        // ADR-0031's two panel controls. Like the move control, the panel comes from the invocation
        // CONTEXT — that is what lets one global declaration serve every header — and a surface with
        // no panel (the menu bar) refuses rather than guessing.
        // The by-NAME route to the same edge (#173) — its own target rather than this one with a
        // choice attached, so the two are distinguishable at the dispatch boundary.
        if (target.kind === 'builtin' && target.action === 'link-panel-from-list') {
          const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
          if (typeof panelId !== 'string' || panelId === '') {
            return;
          }
          if (choice !== '') {
            panelLinks.link(panelId, choice);
            // Re-linking DISCHARGES any outstanding cut naming that source: the user has answered
            // the predicate, and a cut that outlived its purpose would undo the answer. Broadcast,
            // because the cut is cluster state — the saver that would replay it is usually another
            // window, so a window-local delete moves the failure one window over rather than fixing
            // it, and suppresses the replay for retained followers nobody re-linked.
            pendingCutsRef.current.delete(choice);
            connection.broadcastToWindows({
              swpLink: 'relink',
              scope: registryScope,
              instanceId: choice,
              at: Date.now(),
            });
            scheduleSave();
          }
          return;
        }
        if (target.kind === 'builtin' && target.action === 'move-to-window') {
          const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
          if (typeof panelId === 'string' && panelId !== '') {
            if (choice === NEW_WINDOW_VALUE) {
              // In the user's gesture, so the `window.open` inside stays popup-safe.
              movePanelToNewWindow(panelId);
            } else {
              movePanelToWindow(panelId, choice);
            }
          }
        }
        return;
      }
      if (target.kind === 'setting') {
        // A settings-backed toggle (ADR-0029 §2): the write IS the action. Scope comes from where the
        // action is declared (resolved onto the target at interpret time — a panel-header toggle
        // changes that panel), and the accessor is bound to the invocation context so the panel/view
        // keys resolve. `set` rejects a value the declaration does not permit, which is the same guard
        // the settings dialog already relies on.
        // The SAME derivation `presentAction` reads through (`toggleAccessor`), bound to the action's
        // write scope — not the surface's leaf context. Otherwise the control reads the cascade and
        // writes one scope up, so a narrower override makes the click a visible no-op.
        const accessor = toggleAccessor(settingsService, model.app.id, ctx, target.scope);
        // Awaited, and audited on the OUTCOME. `set` rejects a value the declaration does not permit
        // and a scope it does not declare — so a fire-and-forget write logged `setting.toggled` for a
        // toggle that visibly sprang back, which is an audit trail that says the opposite of what
        // happened. The server now rejects both shapes at publish (ActionControls), but the runtime
        // must still be honest about a write it did not make.
        const next = accessor.get(target.setting) !== true;
        void accessor.set(target.setting, next, target.scope).then(
          () => {
            connection.recordAction('setting.toggled', {
              detail: { id: target.setting, scope: target.scope, action: action.id, value: next },
            });
          },
          (error: unknown) => {
            connection.recordAction('setting.toggle-failed', {
              detail: {
                id: target.setting,
                scope: target.scope,
                action: action.id,
                reason: error instanceof Error ? error.message : String(error),
              },
            });
          }
        );
        return;
      }
      // The framework's own unlink control (ADR-0031) — a BUTTON, so it arrives with no choice and
      // must be handled here rather than in the pick branch above, where it would never be reached.
      // The panel comes from the invocation CONTEXT, which is what lets one global declaration serve
      // every header; a surface with no panel (the menu bar) has nothing to unlink and refuses.
      // The PICK (#173). A BUTTON, so it must live on the button path — the branch above returns
      // early for anything with a `choice`, and a control with no value never reaches it. This is
      // the second time this exact placement bug has been written in this file (`unlink-panel`
      // below was unreachable from its own control for the same reason), and both times every unit
      // test passed: the header action strip does not render under the unit harness's metadata, so
      // only an e2e can see it. In the user's own gesture, so nothing inside is popup-gated.
      if (target.kind === 'builtin' && target.action === 'link-panel') {
        const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
        if (typeof panelId === 'string' && panelId !== '') {
          beginPickRef.current(panelId);
        }
        return;
      }
      if (target.kind === 'builtin' && target.action === 'search') {
        const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
        const viewId = (ctx['view'] as { id?: unknown } | undefined)?.id;
        if (typeof panelId !== 'string' || typeof viewId !== 'string') {
          return;
        }
        // Absent means the view cannot search, and the guard already hid the control — so this is the
        // belt to that braces rather than a path a user reaches.
        viewSearchesRef.current.get(`${panelId}/${viewId}`)?.();
        return;
      }
      if (target.kind === 'builtin' && target.action === 'columns') {
        const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
        const viewId = (ctx['view'] as { id?: unknown } | undefined)?.id;
        if (typeof panelId !== 'string' || typeof viewId !== 'string') {
          return;
        }
        // Absent means no table view is mounted under that key, and the guard already hid the control.
        viewColumnsRef.current.get(`${panelId}/${viewId}`)?.();
        return;
      }
      if (target.kind === 'builtin' && target.action === 'refresh') {
        const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
        const viewId = (ctx['view'] as { id?: unknown } | undefined)?.id;
        if (typeof panelId !== 'string' || typeof viewId !== 'string') {
          return;
        }
        const viewKey = `${panelId}/${viewId}`;
        const refresh = viewRefreshesRef.current.get(viewKey);
        // A view that registered none cannot be refreshed — and the guard already hid the control,
        // so this is the belt to that braces rather than a path a user reaches.
        if (refresh === undefined || refreshingViewsRef.current.has(viewKey)) {
          return;
        }
        refreshingViewsRef.current.add(viewKey);
        repaintToolbars();
        void refresh()
          .then((outcome) => {
            // Every outcome is terminal, and the ones that are not `applied` are the reason the
            // round trip exists: a control that silently did nothing is a control that looks
            // broken. `cancelled` says the connection went away, which the shell already shows.
            if (outcome !== 'applied' && outcome !== 'cancelled') {
              toastNotifier.show({
                key: `refresh:${viewKey}:${String(Date.now())}`,
                severity: 'warning',
                title: 'Could not refresh',
                body: refreshMessage(outcome),
                actions: [],
                onClose: () => undefined,
              });
            }
          })
          .finally(() => {
            refreshingViewsRef.current.delete(viewKey);
            repaintToolbars();
          });
        return;
      }
      if (target.kind === 'builtin' && target.action === 'unlink-panel') {
        const panelId = (ctx['panel'] as { id?: unknown } | undefined)?.id;
        if (typeof panelId === 'string' && panelId !== '') {
          const cut = panelLinks.unlinkAll(panelId);
          if (cut) {
            pendingCutsRef.current.set(cut.instanceId, cut);
            // The local half is already applied; this reaches the followers in OTHER windows, which
            // this window may not write directly (the saver takes each peer's framework map from
            // that peer's own fragment, so a local edit to it is silently overwritten).
            connection.broadcastToWindows({ swpLink: 'cut', scope: registryScope, cut });
            scheduleSave();
          }
        }
        return;
      }
      if (target.kind !== 'command') {
        dispatchAction(target);
        return;
      }
      if (target.bulk === 'per-row') {
        // Fan the command out over the current selection (B4a-2): one submission per selected row, with a
        // preflight + capped concurrency + a partial-failure summary (see bulk-invoke.ts). The enablement
        // check above (which includes the action's `selection` bounds) has already gated the row count.
        const bulkCommand = modelRef.current.commands.get(target.command);
        const bulkTracker = trackerRef.current;
        if (!bulkCommand || !bulkTracker) {
          return;
        }
        // Behind the confirm when one is declared. This is the ADR's own flagship example — "Cancel
        // {selection.count} order(s)?" — and a fan-out over a selection is the invocation MOST worth
        // pausing over, so a gate that skipped it would be missing from the case it was drawn for.
        gateOnConfirm(target, ctx, () => {
          void invokeBulkPerRow(
            bulkCommand,
            target.bind,
            ctx,
            selectionRows(ctx),
            selectionCount(ctx),
            {
              tracker: bulkTracker,
              raise: (notification) => notificationRef.current?.center.raise(notification),
            }
          );
        });
        return;
      }
      if (target.bulk === 'array') {
        // One command carrying a `list` param collected from the selection (#67 slice 3). Open the command
        // form prefilled (invocation mode `form`) so the user reviews the collected list before submitting;
        // a preflight abort (unreadable rows / unresolved bind) raises a warning and opens nothing.
        const arrayCommand = modelRef.current.commands.get(target.command);
        const arrayTracker = trackerRef.current;
        if (!arrayCommand || !arrayTracker) {
          return;
        }
        const result = collectArrayBulkValues(
          arrayCommand,
          target.bind,
          ctx,
          selectionRows(ctx),
          selectionCount(ctx)
        );
        if (!result.ok) {
          notificationRef.current?.center.raise(result.error);
          return;
        }
        if (target.mode === 'submit') {
          // ONE command carrying the collected list, submitted without review. The publish rule that
          // required `form` here existed only while `submit` was deferred (ADR-0029 §9b).
          gateOnConfirm(target, ctx, () => {
            submitAndReport(arrayCommand, result.values, {
              tracker: arrayTracker,
              onFailure: (message) => {
                notificationRef.current?.center.raise({
                  severity: 'warning',
                  title: `${arrayCommand.title ?? arrayCommand.id}: not applied`,
                  body: message,
                });
              },
            });
          });
          return;
        }
        openParamsForm({
          command: arrayCommand,
          initialValues: result.values,
          tracker: arrayTracker,
          subject: subjectOf(ctx),
          ...(action.scopedId !== undefined ? { actionId: action.scopedId } : {}),
          ...(action.subjectTable !== undefined ? { tableRef: action.subjectTable } : {}),
        });
        return;
      }
      const command = modelRef.current.commands.get(target.command);
      const tracker = trackerRef.current;
      if (!command || !tracker) {
        return;
      }
      const initialValues: Record<string, unknown> = {};
      if (target.bind) {
        for (const [param, expr] of Object.entries(target.bind)) {
          let value: unknown;
          try {
            value = expr.eval(ctx);
          } catch {
            return; // a bind expression that errors at runtime aborts the invocation
          }
          if (value === undefined) {
            return; // an unresolved bind aborts rather than opening a half-prefilled form
          }
          initialValues[param] = value;
        }
      }
      if (target.mode === 'submit') {
        // No form: everything the command needs is bound, so the invocation is complete by
        // construction — the same reason a toggle and a dropdown open none.
        gateOnConfirm(target, ctx, () => {
          submitAndReport(command, initialValues, {
            tracker,
            onFailure: (message) => {
              notificationRef.current?.center.raise({
                severity: 'warning',
                title: `${command.title ?? command.id}: not applied`,
                body: message,
              });
            },
          });
        });
        return;
      }
      openParamsForm({
        command,
        initialValues,
        tracker,
        subject: subjectOf(ctx),
        // The §7 identity and subject table, both settled at INTERPRET time from the declaration site
        // — the shell never has to rediscover which view an action came from, and the id is the one
        // spelling the server routes on.
        ...(action.scopedId !== undefined ? { actionId: action.scopedId } : {}),
        ...(action.subjectTable !== undefined ? { tableRef: action.subjectTable } : {}),
      });
    },
    [
      dispatchAction,
      openParamsForm,
      gateOnConfirm,
      // The framework's picked move (#119) calls these; without them `invokeActionRef` can hold a
      // stale transaction while `executeDropRef` holds the fresh one — the drag path and the menu
      // path diverging is the exact failure this slice set out to remove.
      movePanelToWindow,
      movePanelToNewWindow,
    ]
  );

  // Metadata-declared global actions (not lowered from a menu); rendered as the menu bar's trailing group.
  const globalActions = useMemo<ActionModel[]>(
    () => model.actions.atScope({ kind: 'global' }),
    [model]
  );

  // Keep the dispatcher ref current for the early-defined view-toolbar mounter, and repaint every mounted
  // toolbar on a model change (METADATA_UPDATE) so its actions track the live definition (B3b). The
  // `modelRef.current = model` effect runs first (defined earlier), so a re-render reads the fresh model.
  useEffect(() => {
    invokeActionRef.current = invokeAction;
  }, [invokeAction]);
  useEffect(() => {
    for (const rerender of toolbarRerendersRef.current) {
      rerender();
    }
  }, [model]);

  // Live metadata adoption (doc 05): re-fetch + re-interpret on a METADATA_UPDATE push, and on
  // reconnect (the push is best-effort and a detached client may have missed one — server contract).
  // getMetadata is sent with no etag so the server returns the new definition, never not_modified.
  useEffect(() => {
    let active = true;
    // Issue-generation gate: refreshes can overlap (a reconnect and an update push), and getMetadata
    // returns the active version at the time the server handles it, so the latest-issued request
    // reflects the newest state. Apply only its response — an earlier one resolving later must not
    // overwrite a newer model.
    let latest = 0;
    // Re-adopt an additive metadata change into already-open panels in place (O8), and badge a breaking
    // change for reload (dynamic-loading.md). Reads the imperative registries; the menu/catalog update
    // rides the setModel re-render separately.
    const orchestrateReadoption = (prev: AppModel, next: AppModel): void => {
      const controller = controllerRef.current;
      if (!controller) {
        return;
      }
      const pending = pendingReloadRef.current;
      const openIds = new Set(controller.panels().map((spec) => spec.id));
      for (const id of [...pending]) {
        if (!openIds.has(id)) {
          pending.delete(id); // the user closed a badged panel — drop its stale pending entry
        }
      }
      for (const spec of controller.panels()) {
        const panelId = spec.id;
        if (panelId === NOTIFICATIONS_PANEL_ID) {
          continue; // the framework notification panel isn't metadata-driven
        }
        const badge = panelBadgesRef.current.get(panelId);
        // A panel already badged for an earlier breaking / needs-reload change is running on a STALE
        // definition (older than the current model); keep it badged until the user reloads it. A later
        // additive/unchanged delta must not clear a pending reload.
        if (pending.has(panelId)) {
          badge?.show();
          continue;
        }
        const prevPanel = prev.panels.get(panelId);
        const nextPanel = next.panels.get(panelId);
        const change = classifyPanelChange(prevPanel, nextPanel, prev, next);
        if (change === 'breaking') {
          pending.add(panelId);
          badge?.show();
          continue;
        }
        if (change === 'unchanged' || !prevPanel || !nextPanel) {
          badge?.hide();
          continue;
        }
        // Additive: re-adopt only the views that actually changed, so an unrelated update in the panel
        // doesn't clobber (e.g. a form the user is mid-edit). A changed view with no readopt seam, or one
        // that can't adopt the change in place, badges the panel for reload instead.
        const changed = changedViewIds(prevPanel, nextPanel, prev, next);
        let allAdopted = true;
        for (const leaf of panelViews(nextPanel)) {
          if (!changed.has(leaf.id)) {
            continue;
          }
          const readopt = viewReadoptsRef.current.get(`${panelId}/${leaf.id}`);
          if (!readopt || readopt(leaf) === 'needs-reload') {
            allAdopted = false;
          }
        }
        if (allAdopted) {
          badge?.hide();
        } else {
          pending.add(panelId);
          badge?.show();
        }
      }
    };
    const refresh = (): void => {
      const generation = ++latest;
      // Read through a CALL, not by testing `active` and `latest` directly. Both are mutable
      // closure state, but TypeScript narrows them at the first check and does not widen again
      // across an `await` — so a direct re-test reads as "always falsy" to the type-aware lint,
      // which is precisely the belief that makes the race invisible.
      const stale = (): boolean => !active || generation !== latest;
      void connection
        .getMetadata()
        .then(async (result) => {
          if (active && generation === latest && result.definition) {
            const next = await interpret(result.definition);
            // Re-check what the guard above already checked. `interpret` awaits the icon-set chunk
            // (ADR-0030), so this continues in a later microtask than the one that passed the guard,
            // and by then a newer refresh may have superseded this one or the effect may have torn
            // down. The chunk is normally already resolved, which makes the window a single
            // microtask — the kind of race that passes every test right up until it doesn't.
            if (stale()) {
              return;
            }
            // Read AFTER the await, so re-adoption diffs against the model actually on screen.
            const prev = modelRef.current;
            // Set the ref eagerly (the [model] effect lags a render) so re-adoption's fresh accessors —
            // editing.getCommand, the form readopt — resolve against the new catalog.
            const adopted = withEventLog(next, next.eventLog);
            modelRef.current = adopted;
            setModel(adopted);
            // Close any open row menu / command modal / intent picker (ADR-0019 B4b/B5a, #69): a breaking
            // update may badge the panel + change its rows' actions / the command / the intent handlers, so a
            // transient surface must never leave a stale action clickable, a form bound to an out-of-date
            // command, or a picker that would open a panel the new metadata no longer maps to this intent.
            setRowMenu(null);
            // The parameter form closes here too, and this is the ONE thing that closes it — ADR-0029
            // §9's snapshot survives a selection change and an owner panel closing, but not its own
            // command's contract changing underneath it. The snapshot holds a command definition the
            // new catalog may no longer agree with, and submitting against a stale one is exactly the
            // "form bound to an out-of-date command" this close was written for.
            closeParamsForm();
            // A still-open picker is a raise that never reached pick/cancel — audit it as force-closed so
            // every raise records exactly one outcome (#69, Codex). Read the ref, not the stale closure.
            const pendingIntent = intentModalRef.current;
            intentModalRef.current = null; // consume it before the async audit so nothing double-counts
            if (pendingIntent !== null) {
              connection.recordAction('intent.raise', {
                detail: { ...pendingIntent.audit, outcome: 'metadata-refresh' },
              });
            }
            setIntentModal(null);
            // The ADOPTED model, not the raw one: `prev` was itself adopted, so re-adopting against
            // `next` would read the framework's own panels as REMOVED — the log would badge for
            // reload, then be classified as gone, on every metadata refresh.
            orchestrateReadoption(prev, adopted);
          }
        })
        .catch((e: unknown) => {
          // A failed re-fetch (e.g. the session dropped) leaves the current model; the next update or
          // reconnect retries. A failed INTERPRET (e.g. a pushed major-2 document, interpreter.ts's
          // metadataVersion gate, or the icon-set chunk failing to load) also lands here — surface it
          // rather than swallowing; routing it to the full incompatibility screen is ADR-0022
          // follow-up work.
          console.error('[metadata] refresh failed; keeping the current model', e);
        });
    };
    const offUpdate = connection.onMetadataUpdate(refresh);
    let sawDisconnect = false;
    const offStatus = connection.onStatus((status) => {
      if (status.state === 'disconnected') {
        sawDisconnect = true;
      } else if (status.state === 'connected' && sawDisconnect) {
        sawDisconnect = false;
        refresh();
      }
    });
    return () => {
      active = false;
      offUpdate();
      offStatus();
    };
  }, [connection]);

  // Window-side telemetry (doc 10 §Client): a collector observes Long Animation Frames + reconnects
  // and samples the open-panel count each tick, shipping coarse health metrics through the connection
  // (the worker batches them into CLIENT_METRICS at ≤ 1 Hz). row_count is intentionally omitted — the
  // per-store registry isn't threaded through the keep-alive mount path, and the server's authoritative
  // swp.subscriptions.rows gauge (slice 1) already covers row capacity per session.
  useEffect(
    () =>
      createTelemetryCollector(connection, {
        gauges: () => ({ panelCount: controllerRef.current?.panels().length ?? 0 }),
      }),
    [connection]
  );

  const themeWidgetHost = useMemo(() => ({ engine, settingsLoaded }), [engine, settingsLoaded]);
  // Cheap; recomputed each render (a theme switch bumps state → re-render → fresh resolved tokens).
  const antdTheme = deriveAntdTheme(engine.tokens(), engine.mode());
  const dockviewClass = engine.mode() === 'dark' ? 'dockview-theme-dark' : 'dockview-theme-light';

  return (
    // ONE provider for the whole shell. Every `ActionControl` — the eleven that exist and any added
    // later — resolves its dropdown runtime from here; the per-surface half (which container, which
    // instance, whose selection) is declared at each surface's own root. Four review rounds each
    // found another control that had not been passed a runtime as a prop; this is the shape that
    // makes that impossible rather than the list that has to stay complete.
    <DropdownOptionsProvider
      runtime={{
        // eslint-disable-next-line @typescript-eslint/no-non-null-assertion -- created at boot
        loader: () => paramsLoaderRef.current!,
        metadataVersion: () => modelRef.current.app.version,
        // Empty: the shell holds no filtered-view ETag of its own, and §7 compares only a NON-EMPTY
        // one. An ETag we cannot source honestly would be a comparison against a value we invented.
        metadataEtag: () => '',
        timeoutMsFor: (id: string) => modelRef.current.commands.get(id)?.timeoutMs,
        // The framework's own values (#119): the live windows behind "Move to window…". Read from
        // the registry mirror at render, like every other dropdown reads its list — `notifyTargetListeners`
        // redraws the surfaces when a window comes or goes.
        localOptionsFor: (action, surface) =>
          action.id === LINK_PANEL_FROM_LIST_ACTION
            ? // The sink is the surface's own panel: a panel header sets `instance` to the panel id,
              // and a surface without one (the menu bar) gets an empty list rather than a guess.
              // `panelOfSurface` rather than an exact container match — the overflow menu nests the
              // surface as `panel-header:menu`, so an exact test answered undefined and rendered a
              // blank submenu.
              linkCandidatesFor(panelOfSurface(surface))
            : action.id === MOVE_TO_WINDOW_ACTION
              ? moveTargetOptions(
                  mirrorRef.current.liveEntries().map((entry) => ({
                    windowId: entry.runtimeWindowId,
                    savedKey: entry.fragment.savedKey,
                    panelIds: entry.fragment.panelIds,
                  })),
                  (panelId) => modelRef.current.panels.get(panelId)?.title
                )
              : undefined,
      }}
    >
      <ConfigProvider theme={antdTheme}>
        <ThemeEngineContext.Provider value={themeWidgetHost}>
          <DialogHost
            accessor={chromeAccessor}
            presentationOptions={dialogPresentationOptions}
            content={dialogContent}
            serviceRef={dialogServiceRef}
            onPresentAs={(id, presentation) => {
              connection.recordAction('dialog.present', { detail: { id, presentation } });
            }}
            windowOpener={dialogWindowOpener}
            onWindowBlocked={(id, fallback) => {
              // Environmental failure, not a user action — a client-raised toast, no ACTION_LOG.
              toastNotifier.show({
                key: `sc-dialog-popup-blocked-${id}`,
                severity: 'warning',
                title: 'Pop-up blocked',
                body: `The browser blocked the detached window; opened as ${PRESENTATION_PHRASES[fallback]} instead. Allow pop-ups for this site to use detached dialogs.`,
                actions: [],
                onClose: () => undefined,
              });
            }}
          >
            <div ref={rootRef} className="sc-app-shell" style={SHELL_STYLE}>
              <div className="sc-app-topbar" style={TOPBAR_STYLE}>
                <MenuBar
                  menus={model.menus}
                  actions={model.actions}
                  globalActions={globalActions}
                  labelStyle={menubarLabelStyle}
                  settingsService={settingsService}
                  appId={model.app.id}
                  bound={boundRuntimeFor('app')}
                  invoke={(action, choice) => {
                    // The menu bar has only the app/global context (no selection/row) — a global command
                    // action binds from literals or fails closed.
                    invokeAction(action, buildScopeContext({ appId: model.app.id }), choice);
                  }}
                />
                <div style={{ marginLeft: 'auto' }} />
                <TopbarPins
                  service={settingsService}
                  appId={model.app.id}
                  declarations={model.settings}
                  actions={settingActions}
                  actionRegistry={model.actions}
                  invokeAction={(action, choice) => {
                    invokeAction(action, buildScopeContext({ appId: model.app.id }), choice);
                  }}
                  bound={boundRuntimeFor('app')}
                  labelStyle={topbarLabelStyle}
                  settingsLoaded={settingsLoaded}
                  onCommit={(id, value) => {
                    // Audit continuity: the theme axes keep their historical theme.select shape
                    // (#89-era switcher); any other pinned commit audits like a dialog row.
                    if (id === 'theme.color' || id === 'theme.density') {
                      connection.recordAction('theme.select', {
                        detail: { axis: id === 'theme.color' ? 'color' : 'density', value },
                      });
                    } else {
                      connection.recordAction('setting.change', {
                        detail: { id, scope: 'global', value },
                      });
                    }
                  }}
                />
                <LabeledAction
                  name="add-panel"
                  size="small"
                  labelStyle={topbarLabelStyle}
                  action={{
                    label: 'Add Panel',
                    // `satisfies`: framework chrome, drawn before connect, so it must be a built-in
                    // and not merely a valid `IconRef` (ADR-0030).
                    icon: 'plus' satisfies BuiltinIcon,
                    description: 'Add a panel to the layout',
                    onInvoke: () => {
                      dialogServiceRef.current?.open('dialog.sc-panel-catalog');
                    },
                  }}
                />
                <LabeledAction
                  name="settings"
                  size="small"
                  labelStyle={topbarLabelStyle}
                  action={{
                    label: 'Settings',
                    // `satisfies`: framework chrome, drawn before connect, so it must be a built-in
                    // and not merely a valid `IconRef` (ADR-0030).
                    icon: 'settings' satisfies BuiltinIcon,
                    description: 'Application settings',
                    onInvoke: () => {
                      dialogServiceRef.current?.open('dialog.sc-settings');
                    },
                  }}
                />
              </div>
              {dragOverlay !== null && (
                <div
                  data-testid="drag-overlay"
                  role="region"
                  aria-label={`Drop to move ${dragOverlay.title} here`}
                  style={{
                    position: 'fixed',
                    inset: 0,
                    zIndex: 1000,
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    background: 'var(--sc-color-overlay)',
                  }}
                  onDragOver={(e) => {
                    e.preventDefault(); // required: makes this a legal HTML5 drop target
                    e.dataTransfer.dropEffect = 'move';
                  }}
                  onDrop={(e) => {
                    e.preventDefault();
                    // The REF is authoritative at event time (Codex MR !287 round 1): a replacement,
                    // lease expiry, or windowClosed clear may not have re-rendered yet while the DOM
                    // overlay still catches the drop — never send for a superseded/expired drag.
                    const overlay = dragOverlayRef.current;
                    clearDragOverlay();
                    if (overlay === null) {
                      return;
                    }
                    // Ask the SOURCE to execute its move transaction toward us (host-stamped sender).
                    connection.sendToWindow(overlay.sourceWindowId, {
                      swpDrag: 'drop',
                      scope: registryScope,
                      dragId: overlay.dragId,
                      panelId: overlay.panelId,
                    });
                  }}
                >
                  <div
                    style={{
                      padding: '16px 24px',
                      borderRadius: '8px',
                      border: '2px dashed var(--sc-color-primary)',
                      background: 'var(--sc-color-bg-elevated)',
                      color: 'var(--sc-color-text)',
                      fontSize: '14px',
                      pointerEvents: 'none',
                    }}
                  >
                    Drop to move “{dragOverlay.title}” here
                  </div>
                </div>
              )}
              {restorables.length > 0 && (
                <div
                  className="sc-restore-prompt"
                  data-testid="restore-prompt"
                  role="region"
                  aria-label="Reopen saved windows"
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: '8px',
                    padding: '4px 8px',
                    borderBottom: '1px solid var(--sc-color-border)',
                    background: 'var(--sc-color-bg-surface)',
                    fontSize: '12px',
                  }}
                >
                  <span>
                    This workspace has{' '}
                    {restorables.length === 1 ? 'a saved window' : 'saved windows'}:
                  </span>
                  {restorables.map((r) => (
                    <span
                      key={r.key}
                      style={{ display: 'inline-flex', alignItems: 'center', gap: '2px' }}
                    >
                      <button
                        type="button"
                        data-testid={`restore-window-${r.key}`}
                        disabled={reopening.has(r.key)}
                        onClick={() => {
                          reopenWindow(r.key);
                        }}
                      >
                        Reopen window ({r.panelCount} {r.panelCount === 1 ? 'panel' : 'panels'})
                      </button>
                      <button
                        type="button"
                        aria-label="Dismiss saved window"
                        data-testid={`dismiss-window-${r.key}`}
                        onClick={() => {
                          dismissWindow(r.key);
                        }}
                      >
                        ✕
                      </button>
                    </span>
                  ))}
                  {restorables.length > 1 && (
                    <button
                      type="button"
                      data-testid="restore-all-windows"
                      onClick={() => {
                        // Best-effort from ONE gesture: browsers may block the 2nd+ popup — blocked
                        // windows simply remain listed (no all-or-nothing; layout-manager.md v2).
                        for (const r of restorables) {
                          reopenWindow(r.key);
                        }
                      }}
                    >
                      Reopen all
                    </button>
                  )}
                </div>
              )}
              <div className="sc-app-body" style={BODY_STYLE}>
                <main className="sc-app-main" style={MAIN_STYLE}>
                  <LayoutHost
                    className={dockviewClass}
                    onReady={handleLayoutReady}
                    linkIndicator={linkIndicator}
                    moveTargets={moveTargets}
                    externalDragType={CATALOG_DRAG_TYPE}
                    onExternalDrop={openView}
                  />
                </main>
              </div>
            </div>
            {/* Pick mode's overlay (ADR-0031 slice 5). A SIBLING of `.sc-app-shell`, not a child like
          the drag's: `inert` is inherited by a whole subtree and cannot be un-set on a descendant, so
          an overlay inside the node we inert would have its own Cancel button go dead — the "state
          that looks right and is never reachable" shape this codebase keeps paying for. */}
            {/* The pick announcement, in a region that is already MOUNTED when the text arrives.
          A live region inserted with its content already present is generally not announced, and
          the windows that need this most are the ones whose user did not act — they get no focus
          move and no dialog role, so this is their only notice that the window has entered a mode
          (ADR-0031 §Accessibility). Off-screen rather than hidden: `display:none` is invisible to
          assistive tech too. */}
            <div
              aria-live="polite"
              data-testid="pick-announcement"
              style={{
                position: 'absolute',
                width: 1,
                height: 1,
                overflow: 'hidden',
                clip: 'rect(0 0 0 0)',
                whiteSpace: 'nowrap',
              }}
            >
              {pickOverlay === null || pickOverlay.own
                ? // The requesting window hears it from the dialog it is focused into; saying it
                  // twice is noise. This region is for the windows that get neither.
                  ''
                : `Pick a panel for ${
                    model.panels.get(pickOverlay.panelId)?.title ?? pickOverlay.panelId
                  } to follow.`}
            </div>
            {pickOverlay !== null && (
              // The pick IS a pointer gesture. The keyboard route to the same edge is the by-name
              // list in the panel header's overflow menu (#173), which is also the only route to a
              // panel that is not on screen. This surface still carries a focusable Cancel and a
              // document-level Escape (below); what it cannot have is a key meaning "the panel
              // under the pointer".
              // eslint-disable-next-line jsx-a11y/click-events-have-key-events -- pointer-only by design; see above
              <div
                data-testid="pick-overlay"
                className="sc-pick-overlay"
                // Role follows where focus goes. In the REQUESTING window focus moves in, so modal
                // semantics are accurate; elsewhere focus is deliberately left where the user put it
                // — destroying someone's focus position in a window they did not act in is its own
                // harm — so it is a labelled region and the announcement rides the live region below.
                // An `aria-modal` that never receives focus would simply be a lie.
                role={pickOverlay.own ? 'dialog' : 'region'}
                {...(pickOverlay.own ? { 'aria-modal': true } : {})}
                aria-label={`Pick a panel for ${
                  model.panels.get(pickOverlay.panelId)?.title ?? pickOverlay.panelId
                } to follow`}
                style={{
                  position: 'fixed',
                  inset: 0,
                  zIndex: 1000,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  background: 'var(--sc-color-overlay)',
                  cursor: 'crosshair',
                }}
                onClick={(event) => {
                  // Only a click on the overlay ITSELF is a pick. The Cancel button's own
                  // `stopPropagation` is what actually carries this today — this guard is the
                  // structural half, and it is what keeps the property if any future child of the
                  // overlay becomes interactive without remembering to stop the event.
                  if (event.target !== event.currentTarget) {
                    return;
                  }
                  const overlay = pickOverlayRef.current;
                  if (overlay === null) {
                    return;
                  }
                  // GEOMETRY, not hit testing. `inert` — which the overlay puts on the shell root
                  // so focus cannot wander into covered content — removes that whole subtree from
                  // `document.elementsFromPoint`: probed in Chromium, where the stack collapses from
                  // `[overlay, panel, root, BODY, HTML]` to `[overlay, BODY, HTML]`. So an overlay
                  // that protects focus cannot ask the browser what is underneath it, and the first
                  // version of this — which did ask — could never pick anything at all. Measuring
                  // rectangles asks nothing of hit testing. The decision itself is pure and tested.
                  // DOM order, which carries no stacking meaning — see `pickTargetAt` on ties.
                  const panelId = pickTargetAt(event.clientX, event.clientY, [
                    ...pickCandidates('[data-sc-panel]', 'scPanel'),
                    ...pickCandidates('[data-sc-panel-tab]', 'scPanelTab'),
                  ]);
                  if (panelId === null) {
                    return; // empty dock space is not a cancel — the user simply missed
                  }
                  const panel = modelRef.current.panels.get(panelId);
                  if (panel === undefined) {
                    // Not the same thing as a panel that emits nothing. The candidate list DROPS an
                    // undeclared panel rather than naming it ("an id is not a name"); here the user
                    // has clicked a real thing on screen, so it must be answered, but with what is
                    // actually wrong.
                    setPickNotice(`That panel isn’t part of this application.`);
                    return;
                  }
                  // The SAME verdict the by-name list reaches, from the same function (ADR-0032
                  // §4): the sink is the panel that STARTED the pick, whose id the `start` message
                  // already carries, and the app model is identical in every window so a foreign
                  // requester resolves here. Two spellings of "can this source help this sink" is
                  // how a panel reads disabled in the list and links from the overlay.
                  const sink = modelRef.current.panels.get(overlay.panelId);
                  const inertReason = inertReasonFor(
                    panelEmitTypes(panel),
                    sink === undefined ? EMPTY_TYPES : panelConsumeTypes(sink)
                  );
                  if (inertReason !== undefined) {
                    // Refused HERE, where the fact lives and with no round trip. The list disables
                    // such a candidate with the reason; the overlay has no disabled state, so this
                    // is the equivalent — and saying nothing would be the "silently doesn't link"
                    // failure that rule exists to prevent.
                    setPickNotice(`“${panel.title}” ${inertReason}.`);
                    return;
                  }
                  const instanceId = panelFramework.get(panelId)?.instanceId;
                  if (instanceId === undefined) {
                    setPickNotice(`“${panel.title}” cannot be followed yet.`);
                    return;
                  }
                  // Point-to-point, and the SAME path when we are the requester: `windowSend` has no
                  // self-exclusion, so the intra-window pick — the common case — runs the identical
                  // code rather than a shortcut that could rot while the cross-window path works.
                  connection.sendToWindow(overlay.sourceWindowId, {
                    swpPick: 'picked',
                    scope: registryScope,
                    pickId: overlay.pickId,
                    instanceId,
                  });
                }}
              >
                <div
                  style={{
                    padding: '16px 24px',
                    borderRadius: '8px',
                    border: '2px dashed var(--sc-color-primary)',
                    background: 'var(--sc-color-bg-elevated)',
                    color: 'var(--sc-color-text)',
                    fontSize: '14px',
                    display: 'flex',
                    flexDirection: 'column',
                    gap: '8px',
                    alignItems: 'center',
                    // The hint sits in the MIDDLE of the screen, which is where a user aims at a
                    // panel. Without this it is the click target for every centre click and the
                    // overlay's own handler never runs — the pick simply does nothing, in the most
                    // natural place to click. (Found by e2e; the drag's hint is transparent to the
                    // pointer for the same reason.) The Cancel button opts back IN below.
                    pointerEvents: 'none',
                  }}
                >
                  <span aria-live="polite" data-testid="pick-hint">
                    {pickNotice ??
                      `Click the panel “${
                        model.panels.get(pickOverlay.panelId)?.title ?? pickOverlay.panelId
                      }” should follow`}
                  </span>
                  <button
                    type="button"
                    data-testid="pick-cancel"
                    // Focused imperatively (below) only in the window that STARTED the pick, which
                    // is where the user is looking and where they just acted. In the others, Tab
                    // reaches it in one press because everything else in the document is inert —
                    // and moving focus there would destroy the user's place in a window they did
                    // not act in. `autoFocus` would say all of that as a boolean the linter cannot
                    // read; the effect can also put focus BACK where it came from when the pick ends.
                    ref={pickCancelRef}
                    style={{ pointerEvents: 'auto' }}
                    onClick={(event) => {
                      event.stopPropagation();
                      cancelPickRef.current();
                    }}
                  >
                    Cancel
                  </button>
                </div>
              </div>
            )}
            {/* Form/notification panels render here (issue #49): portalled into their Dockview container's host,
          but their React fibers live under this ConfigProvider, so AntD is themed and there's one root. */}
            <PortalOutlet mounts={portalMounts} />
            {/* The row action menu (ADR-0019 B4b): a single fixed-position overlay opened at a grid row right-click. */}
            {rowMenu !== null && (
              <RowActionMenu
                actions={rowMenu.actions}
                ctx={rowMenu.ctx}
                appId={model.app.id}
                // The row menu is a POINT-IN-TIME invocation (§2 amendment) — it closes on invoke, so
                // it renders the state read when it opened and never a pending one. Keyed by the view
                // so an entry it begins is the same entry the inline control is waiting on.
                bound={boundRuntimeFor(rowMenu.viewKey)}
                x={rowMenu.x}
                y={rowMenu.y}
                settingsService={settingsService}
                onInvoke={(action, ctx, choice) => {
                  invokeAction(action, ctx, choice);
                }}
                onDismiss={() => {
                  setRowMenu(null);
                }}
              />
            )}
            {/* The intent disambiguation picker (#69): shown only when a raised intent has ≥2 handler panels. */}
            <IntentDisambiguationModal
              intent={intentModal?.intent ?? null}
              handlers={intentModal?.handlers ?? []}
              onPick={(panelId) => {
                if (intentModal !== null) {
                  openView(panelId);
                  connection.recordAction('intent.raise', {
                    detail: {
                      ...intentModal.audit,
                      selectedPanelId: panelId,
                      outcome: 'disambiguated',
                    },
                  });
                }
                intentModalRef.current = null;
                setIntentModal(null);
              }}
              onCancel={() => {
                if (intentModal !== null) {
                  connection.recordAction('intent.raise', {
                    detail: { ...intentModal.audit, outcome: 'cancelled' },
                  });
                }
                intentModalRef.current = null;
                setIntentModal(null);
              }}
            />
          </DialogHost>
        </ThemeEngineContext.Provider>
      </ConfigProvider>
    </DropdownOptionsProvider>
  );
}
