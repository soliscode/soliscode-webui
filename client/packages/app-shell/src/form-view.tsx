/**
 * Mounts a `form` view: registers the React {@link CommandForm} for the view's bound command to render
 * through the app-shell's ONE React tree via the {@link MountPortal} seam (issue #49) — no per-panel
 * React root, and it inherits the shell's `ConfigProvider` (AntD theming). Forms are low-rate React UI
 * (doc 05), unlike the table panel's vanilla SolisGrid on the data plane. The command is resolved through
 * the fresh `getCommand` accessor (not a captured snapshot), so a live metadata update sees the current
 * catalog; {@link MountedView.readopt} re-renders the form when the command's params change additively
 * (O8, ADR-0021).
 */
import { CommandForm, type CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/data';

import type { ViewModel } from './interpreter.js';
import type { MountedView, ViewAdoptResult } from './panel-host.js';
import type { MountPortal } from './portal-mount.js';

export function mountFormView(
  container: HTMLElement,
  view: ViewModel,
  viewKey: string,
  tracker: CommandTracker,
  getCommand: (id: string) => CommandDefinition | undefined,
  mountPortal: MountPortal
): MountedView {
  const command = getCommand(view.command ?? '');
  if (!command) {
    container.textContent = `Form view "${view.title ?? view.id}" references an unknown command.`;
    return { dispose: () => {} };
  }
  // A dedicated host inside the panel container; the app-shell portals the form React tree into it. dispose
  // unregisters ONLY (never empties the host — React 19 throws unmounting a portal after an external
  // replaceChildren of its target; Dockview detaching the leaf later is fine).
  const host = document.createElement('div');
  host.className = 'sc-form-portal-host';
  host.style.cssText = 'height:100%;min-height:0;overflow:auto';
  container.replaceChildren(host);
  const portal = mountPortal(viewKey, host);
  portal.render(<CommandForm command={command} tracker={tracker} />);
  return {
    dispose: () => {
      portal.dispose();
    },
    // Additive re-adoption (O8): the command binding is unchanged (a rebinding is breaking and badged by
    // the shell), but its params/title may have grown — re-render on the current definition into the same
    // host (preserving form state). A command that vanished can't be re-rendered here → the shell reloads.
    readopt: (nextView: ViewModel): ViewAdoptResult => {
      const next = getCommand(nextView.command ?? '');
      if (!next) {
        return 'needs-reload';
      }
      portal.render(<CommandForm command={next} tracker={tracker} />);
      return 'adopted';
    },
  };
}
