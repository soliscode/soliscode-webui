/**
 * Mounts a `form` view: registers the React {@link CommandForm} for the view's bound command to render
 * through the app-shell's ONE React tree via the {@link MountPortal} seam (issue #49) — no per-panel
 * React root, and it inherits the shell's `ConfigProvider` (AntD theming). Forms are low-rate React UI
 * (doc 05), unlike the table panel's vanilla SolisGrid on the data plane. The command is resolved through
 * the fresh `getCommand` accessor (not a captured snapshot), so a live metadata update sees the current
 * catalog; {@link MountedView.readopt} re-renders the form when the command's params change additively
 * (O8, ADR-0021), and re-reads the view's `layout` and `onSuccess` (ADR-0055 D9).
 *
 * From 1.34 (ADR-0055) the form reads its sections and `onSuccess` from the view, raises a reject or
 * timeout through the host's notifications, and `close` closes the panel. A form that edits a row is
 * mounted by {@link mountRowEditForm} instead.
 */
import { CommandForm, type CommandDefinition, type FormNotice } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/data';

import type { ViewModel } from './interpreter.js';
import type { MountedView, PanelHost, ViewAdoptResult } from './panel-host.js';
import type { MountPortal } from './portal-mount.js';

export function mountFormView(
  container: HTMLElement,
  view: ViewModel,
  viewKey: string,
  tracker: CommandTracker,
  getCommand: (id: string) => CommandDefinition | undefined,
  mountPortal: MountPortal,
  host?: PanelHost
): MountedView {
  if (view.form?.invalidRowBinding !== undefined) {
    // A partial or malformed row binding renders a problem, never an empty amend form (ADR-0055 D10).
    container.textContent = view.form.invalidRowBinding;
    return { dispose: () => {} };
  }
  const command = getCommand(view.command ?? '');
  if (!command) {
    container.textContent = `Form view "${view.title ?? view.id}" references an unknown command.`;
    return { dispose: () => {} };
  }
  // A dedicated host inside the panel container; the app-shell portals the form React tree into it. dispose
  // unregisters ONLY (never empties the host — React 19 throws unmounting a portal after an external
  // replaceChildren of its target; Dockview detaching the leaf later is fine).
  const portalHost = document.createElement('div');
  portalHost.className = 'sc-form-portal-host';
  portalHost.style.cssText = 'height:100%;min-height:0;overflow:auto';
  container.replaceChildren(portalHost);
  const portal = mountPortal(viewKey, portalHost);
  const renderOn = (definition: CommandDefinition, current: ViewModel): void => {
    const onSuccess = current.form?.onSuccess ?? 'keep';
    portal.render(
      <CommandForm
        command={definition}
        tracker={tracker}
        onSuccess={onSuccess}
        {...(current.form?.layout === undefined ? {} : { layout: current.form.layout })}
        {...(host?.notify === undefined ? {} : { notify: (n: FormNotice) => host.notify?.(n) })}
        onClose={() => host?.requestClose?.()}
      />
    );
  };
  renderOn(command, view);
  return {
    dispose: () => {
      portal.dispose();
    },
    // Additive re-adoption (O8): the command binding is unchanged (a rebinding is breaking and badged by
    // the shell), but its params/title, and the view's layout and onSuccess, may have changed — re-render on
    // the current definitions into the same host (preserving form state). A command that vanished can't be
    // re-rendered here → the shell reloads.
    readopt: (nextView: ViewModel): ViewAdoptResult => {
      const next = getCommand(nextView.command ?? '');
      if (!next) {
        return 'needs-reload';
      }
      renderOn(next, nextView);
      return 'adopted';
    },
  };
}
