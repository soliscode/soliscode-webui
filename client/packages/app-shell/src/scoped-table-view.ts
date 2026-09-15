import type { ViewModel } from './interpreter.js';
import type { ParamSink } from './link-coordinator.js';
import type { MountedView } from './panel-host.js';
import { splitViewScope, type ViewScope } from './view-scope.js';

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
  initialValues: Readonly<Record<string, string>> = {}
): MountedView & { params: ParamSink } {
  const declared = view.params ?? {};
  let values: Record<string, string | undefined> = { ...initialValues };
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
        // ONE atomic write, never per-name. A composite scope applied in two steps opens a
        // subscription on a half-updated key, which matches nothing or — worse — matches the wrong
        // rows for one frame (ADR-0033 §3, the reason ParamSink takes a whole set).
        const merged: Record<string, string | undefined> = { ...values, ...next };
        const changed = Object.keys(declared).some((name) => merged[name] !== values[name]);
        if (!changed) {
          return;
        }
        values = merged;
        render();
      },
    },
  };
}
