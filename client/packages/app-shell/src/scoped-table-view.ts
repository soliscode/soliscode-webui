import type { ViewModel } from './interpreter.js';
import type { ParamSink } from './link-coordinator.js';
import type { MountedView, PanelHost } from './panel-host.js';
import { splitViewScope, type ViewScope } from './view-scope.js';

/** What a scoped table view persists: the same shape the record view stores (ADR-0033). */
interface ScopedTableState {
  params?: Record<string, string>;
}

/**
 * A table view whose subscription is SCOPED by declared params (ADR-0035, metadataVersion 1.15).
 *
 * It owns the param values and hands out the {@link ParamSink} a `parameter` reaction writes, so "the
 * link moves the list" is the same one-state property ADR-0033 built for the record view — one slot
 * the control and the link share, not two pieces of state kept in step.
 *
 * **A re-scope REMOUNTS.** ADR-0035 §4 is explicit that a param change clears rather than diffs:
 * diffing across a re-scope would emit a delete for every row of the old directory and an insert for
 * every row of the new one — the right screen reached by the wrong story — and would leave the grid's
 * selection, scroll position and pending edits pointing at rows that no longer mean what they meant.
 * Remounting says "this is a different thing" in the only way a grid cannot misread.
 *
 * Before any value arrives the view is UNSET, and says so rather than showing an unscoped table. A
 * scoped table with no scope is not a broader query — it would be every directory at once, which is
 * the read the param exists to prevent.
 */
export function mountScopedTableView(
  container: HTMLElement,
  view: ViewModel,
  mountInner: (host: HTMLElement, scope: ViewScope) => MountedView,
  host?: PanelHost
): MountedView & { params: ParamSink } {
  const declared = view.params ?? {};
  // Restore the persisted scope, DECLARED params only — a stale document's leftovers are not this
  // view's state. Without this a linked panel shows the right rows and then reloads back to UNSET,
  // because this wrapper owns the values and nothing else remembers them.
  let values: Record<string, string | undefined> = restore(host?.initialViewState, declared);
  let inner: MountedView | undefined;

  const body = document.createElement('div');
  body.style.cssText = 'height:100%;min-height:0;display:flex;flex-direction:column';
  container.replaceChildren(body);

  const unset = (): HTMLElement => {
    const el = document.createElement('div');
    el.className = 'sc-view-unset';
    el.dataset['testid'] = 'scoped-table-unset';
    el.style.cssText = 'padding:24px;color:var(--sc-color-text-muted,#888);font-size:13px';
    el.textContent = 'Nothing selected — link this panel to a list, or pick a value.';
    return el;
  };

  const render = (): void => {
    inner?.dispose();
    inner = undefined;
    const scope = splitViewScope(declared, values, view.sourceParams);
    if (scope === undefined) {
      body.dataset['state'] = 'unset';
      body.replaceChildren(unset());
      return;
    }
    body.dataset['state'] = 'scoped';
    const host = document.createElement('div');
    host.style.cssText = 'flex:1;min-height:0';
    body.replaceChildren(host);
    inner = mountInner(host, scope);
  };

  render();

  return {
    dispose: () => {
      inner?.dispose();
      inner = undefined;
      body.remove();
    },
    params: {
      set: (next) => {
        // A WHOLE answer or nothing — the same rule the record view applies, and it was only a
        // comment here while the code merged partials. Composing a scope from a partial write opens
        // a subscription on a half-updated key: it matches nothing, or worse matches the wrong rows
        // for one frame (ADR-0033 §3, the reason ParamSink takes a whole set at all).
        const complete: Record<string, string> = {};
        for (const name of Object.keys(declared)) {
          const value = next[name];
          if (value === undefined) {
            return; // not a whole answer for this view — ignore it rather than compose one
          }
          complete[name] = value;
        }
        if (Object.keys(complete).every((name) => values[name] === complete[name])) {
          return; // re-delivering the same context must not tear down and re-open a subscription
        }
        values = complete;
        host?.setViewState({ params: complete } satisfies ScopedTableState);
        render();
      },
    },
  };
}

/** The persisted scope, restricted to params this view still declares. */
function restore(
  state: unknown,
  declared: Readonly<Record<string, unknown>>
): Record<string, string | undefined> {
  const persisted = (state as ScopedTableState | undefined)?.params;
  const out: Record<string, string | undefined> = {};
  if (persisted === undefined) {
    return out;
  }
  for (const name of Object.keys(declared)) {
    const value = persisted[name];
    if (typeof value === 'string' && value !== '') {
      out[name] = value;
    }
  }
  return out;
}
