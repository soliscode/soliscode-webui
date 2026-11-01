import type { ConnectionClient, FrameScheduler } from '@soliscode/connection';

import type { ViewModel } from './interpreter.js';
import type { ParamSink } from './link-coordinator.js';
import type { MountedView, PanelHost } from './panel-host.js';
import { mountParamControls, type ParamControlsHost } from './param-controls.js';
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
  mountInner: (
    into: HTMLElement,
    scope: ViewScope,
    innerHost: PanelHost | undefined
  ) => MountedView,
  host?: PanelHost,
  /**
   * Where a param's `control` renders, and what its choice list subscribes through (#323): the
   * record view's strip, in the view toolbar. It sits OUTSIDE the grid this wrapper remounts on a
   * re-scope, so a pick re-scopes the list without tearing down the dropdown that made it. Absent ⇒
   * every param is link-driven only.
   */
  controls?: ParamControlsHost & { connection: ConnectionClient; frames: FrameScheduler }
): MountedView & { params: ParamSink } {
  const declared = view.params ?? {};
  // Restore the persisted scope, DECLARED params only — a stale document's leftovers are not this
  // view's state. Without this a linked panel shows the right rows and then reloads back to UNSET,
  // because this wrapper owns the values and nothing else remembers them.
  let values: Record<string, string | undefined> = restore(host?.initialViewState, declared);
  let inner: MountedView | undefined;
  // The ONE stored view state, shared with the inner grid. The host's `setViewState` REPLACES, and
  // the grid writes only its own keys (sort, filter, columns…) while this wrapper writes `params`, so
  // writing through the host separately had each erase the other: one sort dropped the persisted
  // scope, and a re-scope dropped the sort and layout (#317 review). Both now write this merge.
  let stored: Record<string, unknown> = isRecord(host?.initialViewState)
    ? { ...host.initialViewState }
    : {};
  const save = (): void => {
    host?.setViewState(stored);
  };
  /**
   * The host the inner grid sees: its writes keep the params, and its `initialViewState` is the state
   * NOW — a re-scope remounts the grid, and the outer host's value is the one from panel mount.
   */
  const innerHost = (): PanelHost | undefined =>
    host === undefined
      ? undefined
      : {
          ...host,
          initialViewState: { ...stored },
          setViewState: (state: unknown) => {
            stored = { ...(isRecord(state) ? state : {}), ...paramsOf(stored) };
            save();
          },
        };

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
    inner = mountInner(host, scope, innerHost());
  };

  render();

  /** The ONE writer: the strip's picks and a `parameter` reaction both land here. */
  let refreshControls: () => void = () => undefined;
  const setParams = (next: Readonly<Record<string, string | undefined>>): void => {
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
    // Merged, not replaced: the grid's sort and layout outlive a re-scope.
    stored = { ...stored, params: complete } satisfies ScopedTableState;
    save();
    render();
    // A link moves the dropdown: the strip renders the slot, so it re-reads it on every change.
    refreshControls();
  };

  const paramControls =
    controls === undefined
      ? undefined
      : mountParamControls({
          viewId: view.id,
          declared,
          connection: controls.connection,
          frames: controls.frames,
          host,
          controls,
          values: () => values,
          setParams,
        });
  if (paramControls !== undefined) {
    refreshControls = paramControls.refresh;
  }

  return {
    dispose: () => {
      refreshControls = () => undefined;
      paramControls?.dispose();
      inner?.dispose();
      inner = undefined;
      body.remove();
    },
    params: { set: setParams },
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

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

/** The `params` entry of a stored state, or nothing — so a merge never writes `params: undefined`. */
function paramsOf(state: Record<string, unknown>): ScopedTableState {
  const params = state['params'];
  return isRecord(params) ? { params: params as Record<string, string> } : {};
}
