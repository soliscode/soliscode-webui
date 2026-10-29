/**
 * The finance pack's contract-1 context for a panel that must not send (#299, ADR-0048 D4). Its own
 * module, apart from `read-only-context.ts`: this one copies `selection` (the order book needs it), and
 * the read-only panels' scans ban that word in every module they import.
 */
import type { PanelContext, PanelContext2 } from '@soliscode/panel-sdk';

/**
 * Contract 1's context from contract 2's: every member but `commands` (#299, ADR-0048 D4). The pack is
 * contract 2 for the ladder's sake, so the shell hands EVERY finance mount a context with `commands`;
 * each panel that must not send (the candlestick and the order book, which keeps `selection`) is
 * registered through this, so the key is absent from what it receives. Listed, not spread-and-dropped:
 * a contract-1 member added later and not copied here fails to compile.
 */
export function withoutCommands(ctx: PanelContext2): PanelContext {
  return {
    data: ctx.data,
    bound: (slot) => ctx.bound(slot),
    options: ctx.options,
    settings: ctx.settings,
    theme: ctx.theme,
    visibility: ctx.visibility,
    regionLabel: ctx.regionLabel,
    selection: ctx.selection,
    render: (node) => {
      ctx.render(node);
    },
    reportProblem: (problem) => {
      ctx.reportProblem(problem);
    },
  };
}
