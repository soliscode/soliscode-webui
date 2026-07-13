/**
 * Mounts a `form` view: renders the React {@link CommandForm} for the view's bound command into the
 * Dockview panel container. Unlike the table panel (a vanilla SolisGrid on the data plane), forms are
 * low-rate React UI (doc 05), so this owns a React root and unmounts it on panel close. The command is
 * resolved through the fresh `getCommand` accessor (not a captured snapshot), so a live metadata update
 * sees the current catalog; {@link MountedView.readopt} re-renders the form when the command's params
 * change additively (O8, ADR-0021).
 */
import { CommandForm, type CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/connection';
import type { ThemeEngine } from '@soliscode/theme';
import { createRoot } from 'react-dom/client';

import type { ViewModel } from './interpreter.js';
import type { MountedView, ViewAdoptResult } from './panel-host.js';
import { ThemedAntdRoot } from './themed-root.js';

export function mountFormView(
  container: HTMLElement,
  view: ViewModel,
  tracker: CommandTracker,
  getCommand: (id: string) => CommandDefinition | undefined,
  theme: ThemeEngine
): MountedView {
  const command = getCommand(view.command ?? '');
  if (!command) {
    container.textContent = `Form view "${view.title}" references an unknown command.`;
    return { dispose: () => {} };
  }
  const root = createRoot(container);
  // Wrap in the app's live AntD theme — this root is outside the shell's ConfigProvider (issue #64).
  root.render(
    <ThemedAntdRoot engine={theme}>
      <CommandForm command={command} tracker={tracker} />
    </ThemedAntdRoot>
  );
  return {
    dispose: () => {
      // Defer so we never unmount synchronously inside a React render/commit (Dockview may dispose a panel
      // mid-cycle) — React warns on a synchronous root unmount during render.
      queueMicrotask(() => {
        root.unmount();
      });
    },
    // Additive re-adoption (O8): the command binding is unchanged (a rebinding is breaking and badged by
    // the shell), but its params/title may have grown — re-render on the current definition. A command
    // that vanished from the catalog can't be re-rendered here, so the shell reloads the panel instead.
    readopt: (nextView: ViewModel): ViewAdoptResult => {
      const next = getCommand(nextView.command ?? '');
      if (!next) {
        return 'needs-reload';
      }
      root.render(
        <ThemedAntdRoot engine={theme}>
          <CommandForm command={next} tracker={tracker} />
        </ThemedAntdRoot>
      );
      return 'adopted';
    },
  };
}
