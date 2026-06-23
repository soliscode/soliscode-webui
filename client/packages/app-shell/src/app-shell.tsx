/**
 * AppShell: the metadata-driven composition root (doc 05 §Metadata-driven app shell). Given the
 * interpreted {@link AppModel} and a {@link ConnectionClient}, it renders the chrome — the menu bar
 * and view catalog — and opens views as Dockview panels through the {@link LayoutController}. Each
 * table view's panel hosts a vanilla SolisGrid wired to a live subscription; the high-rate data plane
 * never flows through React (doc 05). Opening a view that is already open focuses its panel.
 */
import {
  CHANNEL_NONE,
  LayoutHost,
  type LayoutController,
  type LinkMembership,
  type MountForContent,
  type OpenPanelSpec,
  type PanelVisibility,
} from '@soliscode/layout';
import {
  createAntdToastNotifier,
  createAudioContextPlayer,
  createNotificationRuntime,
  type CommandDefinition,
  type NotificationRuntime,
  type SoundPlayer,
  type ToastNotifier,
} from '@soliscode/components';
import {
  CommandTracker,
  createFrameScheduler,
  createTelemetryCollector,
  type ConnectionClient,
  type FrameScheduler,
} from '@soliscode/connection';
import { createConnectionThemeStore, ThemeEditor } from '@soliscode/settings';
import { ThemeEngine } from '@soliscode/theme';
import { Button, ConfigProvider, Modal } from 'antd';
import { useCallback, useEffect, useMemo, useRef, useState, type ReactElement } from 'react';

import { deriveAntdTheme } from './antd-theme.js';
import { mountChartView } from './chart-view.js';
import { MenuBar, PanelCatalog } from './chrome.js';
import { mountFormView } from './form-view.js';
import {
  interpret,
  panelCatalog,
  type AppModel,
  type LayoutNode,
  type PanelModel,
  type ViewModel,
} from './interpreter.js';
import { mountNotificationPanel } from './notification-view.js';
import { createPanelHost, type PanelHost } from './panel-host.js';
import { mountTableView, type TableEditingServices } from './table-view.js';
import { ThemeSwitcher } from './theme-switcher.js';
import {
  createLinkCoordinator,
  wireViewLinking,
  type LinkCoordinator,
} from './link-coordinator.js';
import { createLinkMembership } from './link-membership.js';
import { parseWorkspace, serializeWorkspace, type PanelFramework } from './workspace-document.js';

/** The builtin notification panel id (notification-center.md); not part of metadata. */
const NOTIFICATIONS_PANEL_ID = 'panel.sc-notifications';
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
};

export interface AppShellProps {
  model: AppModel;
  connection: ConnectionClient;
  /** Test seam: override the toast/sound backends. Production uses AntD + Web Audio. */
  notificationBackends?: { notifier: ToastNotifier; player: SoundPlayer };
  /**
   * Panel ids to open on a FRESH session (no saved workspace) — a first-run/default layout. Opened with
   * autosave suppressed, so a fresh session always starts here until the user changes the layout (which
   * then persists and restores). A saved workspace (even an intentionally empty one) takes precedence.
   * Pass a stable array reference. Demo/showcase apps use this; the dev-harness leaves it unset.
   */
  defaultPanels?: string[];
}

/**
 * True when a panel's layout tree contains a `chart` view. Such panels open keep-alive (stay mounted
 * while hidden) so the chart pauses painting instead of being torn down + re-subscribed on every tab
 * switch (charts.md visibility gating); grid/form panels keep the default unmount-on-hide.
 */
function panelHasChart(panel: PanelModel): boolean {
  const has = (node: LayoutNode): boolean =>
    node.kind === 'view'
      ? node.view.type === 'chart'
      : node.children.some((child) => has(child.node));
  return has(panel.layout);
}

/**
 * True when a panel's layout tree contains a view with panel-linking (ADR-0016). Such panels open
 * keep-alive too: a linked panel must stay mounted while hidden so it can still **consume** context a
 * co-channel panel broadcasts (and keep its bus membership) — otherwise the link would break whenever
 * the panel isn't the active tab. Conservative on purpose: an emit-only panel doesn't strictly need it
 * (a hidden panel can't be clicked), but keep-mounting any linked panel is the simple, safe direction.
 */
function panelHasLinking(panel: PanelModel): boolean {
  const has = (node: LayoutNode): boolean =>
    node.kind === 'view'
      ? node.view.linking !== undefined
      : node.children.some((child) => has(child.node));
  return has(panel.layout);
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
  commands: Map<string, CommandDefinition>,
  makeHost: (viewKey: string) => PanelHost,
  editing: TableEditingServices,
  theme: ThemeEngine,
  frames: FrameScheduler,
  linkMembership: LinkMembership,
  visibility?: PanelVisibility
): () => void {
  const disposers: Array<() => void> = [];
  // One link coordinator per panel (ADR-0016): owns the panel's single linkBus.onContext registration
  // and fans context to each view's consume reaction; emit is gated on the panel's channel membership.
  const coordinator = createLinkCoordinator(connection, panel.id, linkMembership);
  const render = (node: LayoutNode, parent: HTMLElement): void => {
    if (node.kind === 'split') {
      const split = document.createElement('div');
      split.className = 'sc-panel-split';
      split.style.cssText = `display:flex;flex-direction:${node.direction};flex:1 1 0;min-width:0;min-height:0`;
      for (const child of node.children) {
        const cell = document.createElement('div');
        cell.style.cssText = `flex:${String(child.size)} 1 0;min-width:0;min-height:0;display:flex;flex-direction:column`;
        split.appendChild(cell);
        render(child.node, cell);
      }
      parent.appendChild(split);
      return;
    }
    const viewEl = document.createElement('div');
    viewEl.className = 'sc-panel-view';
    viewEl.dataset['view'] = node.view.id;
    viewEl.style.cssText = 'flex:1 1 0;min-width:0;min-height:0;position:relative;overflow:hidden';
    parent.appendChild(viewEl);
    disposers.push(
      mountViewContent(
        viewEl,
        `${panel.id}/${node.view.id}`,
        node.view,
        connection,
        tracker,
        commands,
        makeHost,
        editing,
        theme,
        frames,
        coordinator,
        visibility
      )
    );
  };
  container.style.cssText = 'display:flex;flex-direction:column;height:100%';
  // Identify the panel's content by id (panel-scoped selectors for tests + debugging; panel linking).
  container.dataset['scPanel'] = panel.id;
  render(panel.layout, container);
  return () => {
    for (const dispose of disposers) {
      dispose();
    }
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
  commands: Map<string, CommandDefinition>,
  makeHost: (viewKey: string) => PanelHost,
  editing: TableEditingServices,
  theme: ThemeEngine,
  frames: FrameScheduler,
  coordinator: LinkCoordinator,
  visibility?: PanelVisibility
): () => void {
  if (view.type === 'table') {
    const host = makeHost(viewKey);
    const disposeView = mountTableView(container, view, connection, frames, host, editing, theme);
    // Panel linking (ADR-0016): bridge this view's user selection + filter overlay ↔ the bus per its
    // metadata `linking`.
    const disposeLink = wireViewLinking(view.linking, host.selection, host.link, coordinator);
    return () => {
      disposeLink();
      disposeView();
    };
  }
  if (view.type === 'form') {
    const command = commands.get(view.command ?? '');
    if (command && tracker) {
      return mountFormView(container, command, tracker);
    }
    container.textContent = `Form view "${view.title}" references an unknown command.`;
    return () => {};
  }
  if (view.type === 'chart') {
    const host = makeHost(viewKey);
    const disposeView = mountChartView(
      container,
      view,
      connection,
      theme,
      frames,
      host,
      visibility
    );
    // Panel linking (ADR-0016): a chart consumes context via `resubscribe` — re-scoping its
    // subscription to the linked instrument through the host's link overlay.
    const disposeLink = wireViewLinking(view.linking, host.selection, host.link, coordinator);
    return () => {
      disposeLink();
      disposeView();
    };
  }
  // editor/custom ship in later phases (doc 02/05); a clear placeholder beats a blank region.
  container.textContent = `View "${view.title}" uses type "${view.type}", which is not yet supported.`;
  return () => {};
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

const TOPBAR_STYLE = {
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  gap: '8px',
  borderBottom: '1px solid var(--sc-color-border)',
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

export function AppShell({
  model: initialModel,
  connection,
  notificationBackends,
  defaultPanels,
}: AppShellProps): ReactElement {
  // The interpreted model is state, not just a prop: the shell adopts metadata changes live (doc 05)
  // by re-fetching and re-interpreting, so newly-published views appear in the menu/catalog without a
  // reload. Open panels live in the layout and are untouched by a model change.
  const [model, setModel] = useState<AppModel>(initialModel);
  // Latest model behind a ref so an already-open editable grid's command lookup stays current after a
  // live metadata update (the editing services read this, not a captured model snapshot).
  const modelRef = useRef<AppModel>(initialModel);
  useEffect(() => {
    modelRef.current = model;
  }, [model]);
  // Theme engine per window (theme-engine.md): constructed once (pure — built-ins + the app's default
  // ids), then an effect registers the app themes, writes the active theme's tokens to `:root` so the
  // browser cascades all `--sc-*` styling, and re-applies on a live METADATA_UPDATE. A tick re-renders
  // on theme change so the AntD ConfigProvider + dockview class re-derive.
  const [engine] = useState(
    () =>
      new ThemeEngine({
        defaultColor: initialModel.defaultThemes.light,
        defaultDark: initialModel.defaultThemes.dark,
        defaultDensity: initialModel.defaultThemes.density,
        // User themes persist over the connection's WS_* resource CRUD (ADR-0017); the engine itself
        // stays connection-free — the store impl lives in @soliscode/settings. The store binds
        // `connection` once here, which is sound because `connection` is per-window stable (a session
        // swap re-creates the whole React root); the engine outlives any connection identity change.
        store: createConnectionThemeStore(connection),
      })
  );
  // Whether the theme editor modal is open.
  const [themesOpen, setThemesOpen] = useState(false);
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
    engine.registerThemes(model.themes);
    engine.applyTo(document.documentElement.style);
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
      void engine.loadUserThemes().catch(() => {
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
  // Stable indirection to the latest openView (kept current by an effect below), so the notification
  // runtime's openPanel (overflow toast → panel) and row open-view actions don't churn the runtime.
  const openViewRef = useRef<(viewId: string) => void>(() => undefined);
  // The latest sound declarations, so a runtime recreated on a connection change is seeded with them
  // (not reset to none until the next metadata update). Maintained by the model effect below.
  const soundsRef = useRef(model.sounds);
  // Key the runtime effect on the backend identities (not the wrapper object) so a parent re-render
  // passing a fresh `notificationBackends` literal can't churn the runtime; undefined in production.
  const injectedNotifier = notificationBackends?.notifier;
  const injectedPlayer = notificationBackends?.player;
  useEffect(() => {
    const runtime = createNotificationRuntime({
      source: connection,
      notifier: injectedNotifier ?? createAntdToastNotifier(),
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
  }, [connection, injectedNotifier, injectedPlayer]);
  // Adopt metadata sound declarations live (a metadata update can change the sound map), and keep the
  // seed ref current for a future runtime recreation.
  useEffect(() => {
    soundsRef.current = model.sounds;
    notificationRef.current?.sound.map.configure(model.sounds);
  }, [model]);
  const controllerRef = useRef<LayoutController | undefined>(undefined);
  // The chrome is clickable before Dockview's onReady wires the controller; queue views requested in
  // that window and flush them once it is ready, so an eager first click is never silently dropped.
  const pendingViewsRef = useRef<string[]>([]);
  const saveTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const offChangeRef = useRef<(() => void) | undefined>(undefined);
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
  const [panelFramework] = useState<Map<string, string>>(() => new Map());
  // Defined ahead of the panel-mount builders so a panel's PanelHost.setViewState calls the real
  // scheduleSave directly (no ref indirection, no mount-time no-op window).
  const saveWorkspace = useCallback((): void => {
    const controller = controllerRef.current;
    if (!controller) {
      return;
    }
    // Prune view state to panels still open, so closed panels don't accumulate in the envelope. Keys
    // are `${panelId}/${viewId}` (a panel can host several views), so prune by the panel-id prefix.
    const live = new Set(controller.panels().map((panel) => panel.id));
    const viewState = Object.fromEntries(
      [...viewStateRef.current].filter(([key]) => live.has(key.split('/')[0] ?? key))
    );
    // Framework state is keyed by panelId directly; prune to live panels so closed panels don't linger.
    const frameworkDoc: Record<string, PanelFramework> = Object.fromEntries(
      [...panelFramework]
        .filter(([panelId]) => live.has(panelId))
        .map(([panelId, linkChannel]) => [panelId, { linkChannel }])
    );
    const document = serializeWorkspace(controller.serialize(), viewState, frameworkDoc);
    void connection.workspaces
      .save(DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, document)
      .then((stored) => {
        // Publish the saved revision as a data attribute — a deterministic signal that a save reached
        // the server (used by the e2e; a hook for a future save indicator). Skip if rejected/unmounted.
        if (stored && !disposedRef.current && rootRef.current) {
          rootRef.current.dataset.workspaceSavedRevision = String(stored.revision);
        }
        if (stored) {
          connection.recordAction('workspace.save', {
            detail: { id: DEFAULT_WORKSPACE_ID, revision: stored.revision },
          });
        }
      });
  }, [connection, panelFramework]);

  const scheduleSave = useCallback((): void => {
    // Don't autosave while restoring (saving the layout back over itself) or before the initial load
    // has settled (a window in which we might still restore the saved document over the current one).
    if (restoringRef.current || !loadSettledRef.current) {
      return;
    }
    if (saveTimerRef.current !== undefined) {
      clearTimeout(saveTimerRef.current);
    }
    saveTimerRef.current = setTimeout(saveWorkspace, AUTOSAVE_DEBOUNCE_MS);
  }, [saveWorkspace]);

  // Panel-linking membership (ADR-0016): the bridge the layout tabs drive — joins/leaves the worker
  // bus, persists the framework-owned panel state, audits, and notifies tabs. Stable across renders;
  // mutates panelFramework in place (the same map the serialize/restore paths read).
  const linkMembership = useMemo(
    () => createLinkMembership(connection, panelFramework),
    [connection, panelFramework]
  );
  // Persist on every link change: the picker's set() / a reconcile leaves no layout change to trigger
  // the autosave, so subscribe here (deferred — not during render) and schedule the workspace save.
  useEffect(
    () =>
      linkMembership.subscribe(() => {
        scheduleSave();
      }),
    [linkMembership, scheduleSave]
  );

  // Mounts the builtin notification panel over this window's store; a row's open-view action opens that
  // view. Stable (reads refs only), so it can be a dependency without churning openWith/resolveMount.
  const mountNotifications = useCallback((container: HTMLElement): (() => void) => {
    const center = notificationRef.current?.center;
    if (!center) {
      container.textContent = 'Notifications are unavailable.';
      return () => undefined;
    }
    return mountNotificationPanel(container, center, (action) => {
      if (action.type === 'open-view' && action.target) {
        openViewRef.current(action.target);
      }
    });
  }, []);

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
      const panel = model.panels.get(panelId);
      if (!panel) {
        return;
      }
      controller.openPanel({
        id: panelId,
        title: panel.title,
        contentId: panelId,
        position,
        keepMounted: panelHasChart(panel) || panelHasLinking(panel),
        mount: (container, visibility) =>
          mountPanel(
            container,
            panel,
            connection,
            trackerRef.current,
            model.commands,
            (viewKey) => createPanelHost(viewKey, viewStateRef.current, scheduleSave),
            editingServices,
            engine,
            frames,
            linkMembership,
            visibility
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
      linkMembership,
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
            mountPanel(
              container,
              panel,
              connection,
              trackerRef.current,
              model.commands,
              (viewKey) => createPanelHost(viewKey, viewStateRef.current, scheduleSave),
              editingServices,
              engine,
              frames,
              linkMembership,
              visibility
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
      linkMembership,
    ]
  );

  const handleLayoutReady = useCallback(
    (controller: LayoutController): void => {
      controllerRef.current = controller;
      // Wire autosave FIRST so no layout change is missed — including the pending views flushed just
      // below and any view the user opens while the saved workspace is still loading. The restore
      // itself is excluded via restoringRef so it isn't immediately saved back over itself.
      offChangeRef.current = controller.onChange(() => {
        linkMembership.reconcile(new Set(controller.panels().map((panel) => panel.id)));
        scheduleSave();
      });

      const queued = pendingViewsRef.current;
      pendingViewsRef.current = [];
      for (const viewId of queued) {
        openWith(controller, viewId);
      }

      // Restore the saved workspace unless the user already opened something (the click window above
      // or while the WS_GET is in flight). A corrupt/incompatible document is caught and the shell
      // starts fresh (restore leaves the live layout untouched on a malformed snapshot).
      void connection.workspaces.load(DEFAULT_WORKSPACE_ID).then(
        (entry) => {
          // The load has settled: autosave may proceed from here (suppressed during restore below).
          loadSettledRef.current = true;
          if (disposedRef.current || !controller.isEmpty()) {
            return; // disposed, or the user already opened something during the load window
          }
          if (!entry || !entry.document) {
            // No saved workspace → open the app's default views (first-run layout). Suppress autosave
            // during the opens so a fresh session always starts from defaults until the user changes the
            // layout (which then persists). A present-but-empty saved layout is honoured by the restore
            // path below, so an intentional empty workspace is never re-seeded with defaults. The first
            // panel anchors the layout; the rest TILE around it (right, then below) so the demo lands on
            // several panels at once rather than a stack of tabs.
            if (defaultPanels && defaultPanels.length > 0) {
              restoringRef.current = true;
              try {
                const [anchor, ...rest] = defaultPanels;
                if (anchor !== undefined) {
                  openWith(controller, anchor);
                  rest.forEach((panelId, i) => {
                    openWith(controller, panelId, {
                      referencePanelId: anchor,
                      direction: i === 0 ? 'right' : 'below',
                    });
                  });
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
          connection.recordAction('workspace.load', { detail: { id: DEFAULT_WORKSPACE_ID } });
          const previousViewState = viewStateRef.current;
          // Snapshot the framework map's entries for rollback; it's mutated IN PLACE (the membership
          // shares the same map instance), so we restore entries rather than reassign the ref.
          const previousFramework = new Map(panelFramework);
          restoringRef.current = true;
          try {
            // Seed the view-state + framework maps BEFORE restore so each panel's mount sees its
            // persisted state synchronously (restore-before-subscribe) and its tab shows the right
            // channel, then rebuild the dock tree.
            viewStateRef.current = new Map(Object.entries(parsed.viewState));
            panelFramework.clear();
            for (const [panelId, framework] of Object.entries(parsed.panelFramework)) {
              if (
                typeof framework.linkChannel === 'string' &&
                framework.linkChannel !== CHANNEL_NONE
              ) {
                panelFramework.set(panelId, framework.linkChannel);
              }
            }
            controller.restore(parsed.layout, resolveMount);
            // Rejoin each restored panel's channel on the worker bus so it re-syncs from retained context.
            for (const [panelId, channel] of panelFramework) {
              connection.linkBus.join(panelId, channel);
            }
          } catch {
            // Structurally-valid-but-bad layout — restore rolls the dock tree back; roll the view-state
            // + framework maps back too so they can't outlive a layout that was never installed.
            viewStateRef.current = previousViewState;
            panelFramework.clear();
            for (const [panelId, channel] of previousFramework) {
              panelFramework.set(panelId, channel);
            }
          } finally {
            restoringRef.current = false;
          }
        },
        () => {
          // The load failed (e.g. session ended); allow autosave for later changes.
          loadSettledRef.current = true;
        }
      );
    },
    [
      openWith,
      connection,
      resolveMount,
      scheduleSave,
      defaultPanels,
      linkMembership,
      panelFramework,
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
    },
    []
  );

  const openView = useCallback(
    (viewId: string): void => {
      // User-initiated panel open (menu/catalog click, a notification or row open-view action) — the
      // audit action. The first-run default layout + workspace restore open through openWith directly,
      // so those non-interactive opens are not recorded here.
      connection.recordAction('panel.open', { panelId: viewId });
      const controller = controllerRef.current;
      if (controller) {
        openWith(controller, viewId);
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

  const panelTitle = useCallback(
    (panelId: string): string =>
      panelId === NOTIFICATIONS_PANEL_ID
        ? NOTIFICATIONS_PANEL.title
        : (model.panels.get(panelId)?.title ?? panelId),
    [model]
  );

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
    const refresh = (): void => {
      const generation = ++latest;
      void connection
        .getMetadata()
        .then((result) => {
          if (active && generation === latest && result.definition) {
            setModel(interpret(result.definition));
          }
        })
        .catch(() => {
          // A failed re-fetch (e.g. the session dropped) leaves the current model; the next update or
          // reconnect retries.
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

  // Cheap; recomputed each render (a theme switch bumps state → re-render → fresh resolved tokens).
  const antdTheme = deriveAntdTheme(engine.tokens(), engine.mode());
  const dockviewClass = engine.mode() === 'dark' ? 'dockview-theme-dark' : 'dockview-theme-light';

  return (
    <ConfigProvider theme={antdTheme}>
      <div ref={rootRef} className="sc-app-shell" style={SHELL_STYLE}>
        <div className="sc-app-topbar" style={TOPBAR_STYLE}>
          <MenuBar menus={model.menus} panelTitle={panelTitle} onOpenPanel={openView} />
          <ThemeSwitcher
            engine={engine}
            onSelect={(axis, value) => {
              connection.recordAction('theme.select', { detail: { axis, value } });
            }}
          />
          <Button
            size="small"
            data-themes-open=""
            onClick={() => {
              setThemesOpen(true);
            }}
          >
            Themes…
          </Button>
          <Modal
            open={themesOpen}
            title="Themes"
            footer={null}
            // destroyOnHidden unmounts the editor on close, so its unmount effect reverts any open
            // live preview (a closed dialog never leaves a previewed-but-unsaved theme applied).
            destroyOnHidden
            onCancel={() => {
              setThemesOpen(false);
            }}
          >
            <ThemeEditor
              engine={engine}
              onAction={(action, detail) => {
                connection.recordAction(action, { detail });
              }}
            />
          </Modal>
        </div>
        <div className="sc-app-body" style={BODY_STYLE}>
          <PanelCatalog
            panels={
              model.panels.has(NOTIFICATIONS_PANEL_ID)
                ? panelCatalog(model)
                : [...panelCatalog(model), NOTIFICATIONS_PANEL]
            }
            onOpenPanel={openView}
          />
          <main className="sc-app-main" style={MAIN_STYLE}>
            <LayoutHost
              className={dockviewClass}
              onReady={handleLayoutReady}
              linkMembership={linkMembership}
            />
          </main>
        </div>
      </div>
    </ConfigProvider>
  );
}
