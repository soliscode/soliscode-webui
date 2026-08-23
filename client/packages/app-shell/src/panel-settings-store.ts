/**
 * The panel-scope half of the settings store (ADR-0028, #146).
 *
 * `panel`-scope values do not live in the settings resource — that resource is not addressable at
 * panel scope by design (`SwpEndpoint` admits only `global` and `app:<trustedAppId>`, holding a
 * cross-APP boundary), and a `panelId` alone is not an identity: panel ids are deliberately not
 * unique workspace-wide, so two windows may show the same panel. The identity of "this panel" is
 * `(window key, panelId)`, and the only document that knows it is the workspace.
 *
 * So a composite store routes by scope: `global`/`app` to the connection resource unchanged, `panel`
 * into the workspace's per-window `panelFramework[panelId].settings`.
 *
 * The store only MUTATES the map; scheduling the workspace save is the host's job, driven from a
 * settings subscription. That keeps this free of React lifecycle entirely — the host builds its
 * service in a render-phase initializer, where the compiler lint forbids both dereferencing a ref and
 * mutating a state value, so anything ref-shaped passed in here would be rejected there.
 *
 * **Panel writes resolve on ENQUEUE, not on durable save**, and that is a real difference from the
 * connection arm. The workspace saver is debounced and swallows failures, so there is no completion
 * to await and no rejection to surface — a panel override cannot report a persistence failure the way
 * a global one can. That matches everything else in the workspace (layout, view state and the link
 * channel are all already best-effort); it is stated here because `SettingsService` treats
 * `store.save()` as its durability boundary and the settings row surfaces a rejection from it, so at
 * panel scope that error path is simply inert.
 */
import type { Scope, ScopedValue, SettingsStore, Unsubscribe } from '@soliscode/settings';

import type { PanelFramework } from './workspace-document.js';

export interface PanelSettingsBackend {
  /** The live per-panel framework map — mutated in place, shared with serialize/restore. */
  framework: Map<string, PanelFramework>;
}

/** Every panel-scope value currently in the framework map, as the service's flat shape. */
export function panelScopedValues(framework: Map<string, PanelFramework>): ScopedValue[] {
  const out: ScopedValue[] = [];
  for (const [panelId, entry] of framework) {
    for (const [id, value] of Object.entries(entry.settings ?? {})) {
      out.push({ scope: 'panel', key: panelId, id, value });
    }
  }
  return out;
}

/**
 * Wrap a store so `panel` scope is served from the workspace and everything else is delegated.
 *
 * `load()` deliberately returns only the delegate's values: the workspace fragment does not exist yet
 * when the service loads (that runs off the connection status effect, while restore happens later),
 * and `load` applies its result once. Panel values are handed over separately through
 * `applyExternal('panel', …)` when the fragment arrives — see `panelScopedValues`.
 */
export function withPanelScope(
  delegate: SettingsStore,
  backend: PanelSettingsBackend
): SettingsStore {
  const entryFor = (panelId: string): PanelFramework => backend.framework.get(panelId) ?? {};

  const store: SettingsStore = {
    load: () => delegate.load(),

    save: (value: ScopedValue) => {
      if (value.scope !== 'panel') {
        return delegate.save(value);
      }
      const entry = entryFor(value.key);
      backend.framework.set(value.key, {
        ...entry,
        settings: { ...entry.settings, [value.id]: value.value },
      });
      return Promise.resolve();
    },

    remove: (scope: Scope, key: string, id: string) => {
      if (scope !== 'panel') {
        return delegate.remove(scope, key, id);
      }
      const entry = backend.framework.get(key);
      if (entry?.settings === undefined) {
        return Promise.resolve();
      }
      // Clear the ONE id, never the entry: the entry also holds the link channel, and dropping it
      // here would unlink a panel as a side effect of resetting one of its settings.
      // Built by filtering rather than deleting: a dynamically-computed delete is banned by lint,
      // and rebuilding makes the "one id, never the entry" rule obvious at a glance.
      const rest = Object.fromEntries(Object.entries(entry.settings).filter(([key]) => key !== id));
      backend.framework.set(key, {
        ...entry,
        ...(Object.keys(rest).length > 0 ? { settings: rest } : { settings: undefined }),
      });
      return Promise.resolve();
    },
  };

  // Only forward the cross-window feed, which is global/app by nature: panel state is per-window by
  // definition, so fanning it between windows would reintroduce the collision this design avoids.
  if (delegate.subscribe !== undefined) {
    store.subscribe = (onExternal): Unsubscribe => delegate.subscribe?.(onExternal) ?? (() => {});
  }
  return store;
}

/**
 * A cheap change signature over every panel-scope value, for deciding whether a settings mutation
 * actually touched the workspace. The service's change feed carries global and app writes too, and
 * rewriting an unchanged workspace document on each of those would be pure noise.
 */
export function panelSignature(framework: Map<string, PanelFramework>): string {
  return JSON.stringify(
    [...framework]
      // Entries with no settings are skipped entirely rather than mapped to `{}`: a link-only panel
      // would otherwise appear in the signature, so linking or unlinking one changed it — and the
      // next unrelated global write would then schedule a workspace save for a panel-scope change
      // that never happened.
      .filter(([, entry]) => entry.settings !== undefined && Object.keys(entry.settings).length > 0)
      .map(([panelId, entry]) => [panelId, entry.settings] as const)
      .sort(([a], [b]) => a.localeCompare(b))
  );
}
