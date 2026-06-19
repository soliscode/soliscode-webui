/**
 * Mounts a `form` panel: renders the React {@link CommandForm} for a command into the Dockview panel
 * container. Unlike the table panel (a vanilla SolisGrid on the data plane), forms are low-rate React UI
 * (doc 05), so this owns a React root and unmounts it on panel close.
 */
import { CommandForm, type CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/connection';
import { createRoot } from 'react-dom/client';

export function mountFormView(
  container: HTMLElement,
  command: CommandDefinition,
  tracker: CommandTracker
): () => void {
  const root = createRoot(container);
  root.render(<CommandForm command={command} tracker={tracker} />);
  return () => {
    // Defer so we never unmount synchronously inside a React render/commit (Dockview may dispose a panel
    // mid-cycle) — React warns on a synchronous root unmount during render.
    queueMicrotask(() => {
      root.unmount();
    });
  };
}
