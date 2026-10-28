/**
 * The finance pack's read-only panel context (#296, shared since #297). A panel that must neither
 * select nor send mounts with this, never the shell's context.
 */
import type { PanelContext } from '@soliscode/panel-sdk';

/**
 * The part of the panel context a READ-ONLY finance panel uses (the depth chart, #296; the tape,
 * #297). It has no `selection`, and of the settings only `get` and `watch` (no `set` or `reset`, which
 * persist): a panel mounted with it selects nothing and sends nothing. `bound` is a pure lookup.
 */
export type ReadOnlyContext = Pick<
  PanelContext,
  'data' | 'bound' | 'options' | 'theme' | 'visibility' | 'reportProblem'
> & { readonly settings: Pick<PanelContext['settings'], 'get' | 'watch'> };

/**
 * Read-only by construction (design round 6): the mount receives a NEW object holding only these
 * members, never the shell's context, so no code after this point has a reference through which
 * `ctx.selection` could be reached (a computed key, `Object.values`, a cast, an alias). This function
 * and each panel's mount arrow are the only places the full context is in scope; tests pin this
 * object's exact keys, that building it never reads `selection`, and each panel's arrow.
 */
export function narrowContext(ctx: PanelContext): ReadOnlyContext {
  return {
    data: ctx.data,
    bound: ctx.bound.bind(ctx),
    options: ctx.options,
    settings: {
      get: ctx.settings.get.bind(ctx.settings),
      watch: ctx.settings.watch.bind(ctx.settings),
    },
    theme: ctx.theme,
    visibility: ctx.visibility,
    reportProblem: ctx.reportProblem.bind(ctx),
  };
}
