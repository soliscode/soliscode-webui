/**
 * One error boundary per portal entry (ADR-0045 D4 §Containment, #273).
 *
 * Every portal — the form and notification views, the panel headers and toolbars, and now pack panels
 * through `ctx.render` — renders from ONE place into the shell's single React tree. In React 19 an
 * uncaught render error unmounts the root, so before this one throwing panel blanked every panel and the
 * chrome. Each entry is wrapped, and a caught error becomes THAT entry's problem state.
 *
 * Keyed by the registration's token, so a remounted panel (a reload, a reopen) gets a fresh boundary
 * rather than a latched error. Errors outside rendering (event handlers, effects after commit, async
 * callbacks) are not boundary errors; a pack reports those through `ctx.reportProblem`.
 */
import { Component, type ErrorInfo, type ReactNode } from 'react';
import { createPortal } from 'react-dom';

interface Props {
  readonly label: string;
  readonly children: ReactNode;
}

interface State {
  readonly error: Error | undefined;
}

class PortalBoundary extends Component<Props, State> {
  override state: State = { error: undefined };

  static getDerivedStateFromError(error: unknown): State {
    return { error: error instanceof Error ? error : new Error(String(error)) };
  }

  override componentDidCatch(error: Error, info: ErrorInfo): void {
    console.error(`panel '${this.props.label}' failed while rendering`, error, info.componentStack);
  }

  override render(): ReactNode {
    const { error } = this.state;
    if (error === undefined) {
      return this.props.children;
    }
    return (
      <div className="sc-panel-problem" role="alert">
        <div className="sc-panel-problem__title">This panel stopped working.</div>
        <div className="sc-panel-problem__detail">{error.message}</div>
      </div>
    );
  }
}

/**
 * Every open portal, each in its own {@link PortalBoundary} (keyed by its registration token). The ONE
 * place the shell renders portals, so the containment rule cannot be skipped by a new call site.
 */
export function PortalOutlet({
  mounts,
}: {
  readonly mounts: ReadonlyMap<string, { host: HTMLElement; node: ReactNode; token: number }>;
}): ReactNode {
  return [...mounts].map(([key, { host, node, token }]) =>
    createPortal(
      <PortalBoundary key={token} label={key}>
        {node}
      </PortalBoundary>,
      host,
      key
    )
  );
}
