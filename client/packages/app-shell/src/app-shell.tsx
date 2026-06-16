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
  type WorkspaceLayout,
} from '@soliscode/layout';
import type { ConnectionClient } from '@soliscode/connection';
import { useCallback, useEffect, useRef, type ReactElement } from 'react';

import { MenuBar, ViewCatalog } from './chrome.js';
import { viewCatalog, type AppModel, type ViewModel } from './interpreter.js';
import { mountTableView } from './table-view.js';

export interface AppShellProps {
  model: AppModel;
  connection: ConnectionClient;
}

/** Mounts a view's content into its panel container by panel type; returns the panel disposer. */
function mountView(
  container: HTMLElement,
  view: ViewModel,
  connection: ConnectionClient
): () => void {
  if (view.panelType === 'table') {
    return mountTableView(container, view, connection);
  }
  // chart/form/editor/composite/custom ship in later phases (doc 02/05); render a clear placeholder
  // rather than an empty panel so an unimplemented view type is obvious, not silently blank.
  container.textContent = `View "${view.title}" uses panel type "${view.panelType}", which is not yet supported.`;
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

export function AppShell({ model, connection }: AppShellProps): ReactElement {
  const controllerRef = useRef<LayoutController | undefined>(undefined);
  // The chrome is clickable before Dockview's onReady wires the controller; queue views requested in
  // that window and flush them once it is ready, so an eager first click is never silently dropped.
  const pendingViewsRef = useRef<string[]>([]);
  const saveTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const offChangeRef = useRef<(() => void) | undefined>(undefined);

  const openWith = useCallback(
    (controller: LayoutController, viewId: string): void => {
      const view = model.views.get(viewId);
      if (!view) {
        return;
      }
      controller.openPanel({
        id: viewId,
        title: view.title,
        contentId: viewId,
        mount: (container) => mountView(container, view, connection),
      });
    },
    [model, connection]
  );

  // Rebuilds a restored panel's content from its persisted content id (= a view id), reusing the same
  // mount path as opening a view. A content id with no matching view resolves to undefined, so the
  // layout's restore renders that panel empty rather than failing.
  const resolveMount = useCallback<MountForContent>(
    (contentId) => {
      const view = model.views.get(contentId);
      return view ? (container) => mountView(container, view, connection) : undefined;
    },
    [model, connection]
  );

  const saveWorkspace = useCallback((): void => {
    const controller = controllerRef.current;
    if (!controller) {
      return;
    }
    const document = JSON.stringify(controller.serialize());
    void connection.workspaces.save(DEFAULT_WORKSPACE_ID, DEFAULT_WORKSPACE_NAME, document);
  }, [connection]);

  const scheduleSave = useCallback((): void => {
    if (saveTimerRef.current !== undefined) {
      clearTimeout(saveTimerRef.current);
    }
    saveTimerRef.current = setTimeout(saveWorkspace, AUTOSAVE_DEBOUNCE_MS);
  }, [saveWorkspace]);

  const handleLayoutReady = useCallback(
    (controller: LayoutController): void => {
      controllerRef.current = controller;
      const queued = pendingViewsRef.current;
      pendingViewsRef.current = [];
      for (const viewId of queued) {
        openWith(controller, viewId);
      }

      // Restore the saved workspace (unless the user already opened something in the click window),
      // then start autosaving on layout changes. Wiring onChange *after* restore avoids re-saving the
      // just-restored layout; a corrupt/incompatible saved document is caught and the shell starts fresh
      // (restore leaves the live layout untouched on a malformed snapshot).
      void connection.workspaces.load(DEFAULT_WORKSPACE_ID).then(
        (entry) => {
          if (entry && entry.document && controller.isEmpty()) {
            try {
              controller.restore(JSON.parse(entry.document) as WorkspaceLayout, resolveMount);
            } catch {
              // Corrupt or incompatible saved layout — ignore it and start with an empty workspace.
            }
          }
          offChangeRef.current = controller.onChange(scheduleSave);
        },
        () => {
          // The load failed (e.g. session ended); still enable autosave so later changes persist.
          offChangeRef.current = controller.onChange(scheduleSave);
        }
      );
    },
    [openWith, connection, resolveMount, scheduleSave]
  );

  // Tear down the autosave timer + change subscription when the shell unmounts (e.g. on logout).
  useEffect(
    () => () => {
      if (saveTimerRef.current !== undefined) {
        clearTimeout(saveTimerRef.current);
      }
      offChangeRef.current?.();
    },
    []
  );

  const openView = useCallback(
    (viewId: string): void => {
      const controller = controllerRef.current;
      if (controller) {
        openWith(controller, viewId);
      } else {
        pendingViewsRef.current.push(viewId);
      }
    },
    [openWith]
  );

  const viewTitle = useCallback(
    (viewId: string): string => model.views.get(viewId)?.title ?? viewId,
    [model]
  );

  return (
    <div className="sc-app-shell" style={SHELL_STYLE}>
      <MenuBar menus={model.menus} viewTitle={viewTitle} onOpenView={openView} />
      <div className="sc-app-body" style={BODY_STYLE}>
        <ViewCatalog views={viewCatalog(model)} onOpenView={openView} />
        <main className="sc-app-main" style={MAIN_STYLE}>
          <LayoutHost className="dockview-theme-light" onReady={handleLayoutReady} />
        </main>
      </div>
    </div>
  );
}
