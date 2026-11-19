/**
 * A command's param rules (metadataVersion 1.34, ADR-0055 D1/D2): `visibleWhen`, `requiredWhen` and
 * `enabledWhen`, evaluated over the values the form would SEND. The server twin is `ParamRuleSet`
 * (webui-command), and `metadata/vectors/command-rules/rules.json` pins the pair.
 *
 * Visibility is decided first, in dependency order (a param's `visibleWhen` after every param it reads,
 * ties in declaration order), and a hidden param reads as absent to every later rule. `requiredWhen` and
 * `enabledWhen` then read the visible values. A rule's type error is false; an exhausted budget is a field
 * error on the oversized param, never false, since a false `requiredWhen` would let an oversized value
 * switch a requirement off. `enabledWhen` is presentation and never rejects: an exhausted one reads as
 * disabled.
 */
import type { CommandValue } from '@soliscode/connection';
import { compile, ExprBudgetError, memberPathsOf, type CompiledExpr } from '@soliscode/expr';

/** The one root a rule reads. */
const ROOT = 'params';

/** The rule keys a param may declare, raw (trimmed, non-empty) sources. */
export interface ParamRuleSources {
  readonly id: string;
  readonly visibleWhen?: string;
  readonly requiredWhen?: string;
  readonly enabledWhen?: string;
}

/** What the rules decided for one set of values. */
export interface RuleOutcome {
  /** The params not hidden by a `visibleWhen`. */
  readonly visible: ReadonlySet<string>;
  /** The visible params a `requiredWhen` made required (a declared `required` is the field's own). */
  readonly required: ReadonlySet<string>;
  /** The visible params whose `enabledWhen` holds (or that declare none). */
  readonly enabled: ReadonlySet<string>;
  /** One message per param an exhausted budget is attributed to; non-empty means the form cannot submit. */
  readonly errors: ReadonlyMap<string, string>;
}

/** A command's compiled rules. */
export interface CompiledRules {
  /** Whether any param declares a rule: a form with none skips the evaluation entirely. */
  readonly any: boolean;
  evaluate(wire: Readonly<Record<string, CommandValue>>): RuleOutcome;
}

interface CompiledRule {
  readonly expr: CompiledExpr;
  /** The ids it reads as `params.<id>`, for attributing an exhausted concatenation. */
  readonly reads: ReadonlySet<string>;
}

/** A rule that failed to parse (a document publish did not check): it reads as false (ADR-0055 D10). */
const NEVER: CompiledRule = { expr: compile('false'), reads: new Set() };

const BUDGET_MESSAGE = 'is too large to evaluate a rule';

function compileRule(
  paramId: string,
  key: string,
  source: string | undefined
): CompiledRule | undefined {
  if (source === undefined) {
    return undefined;
  }
  try {
    const expr = compile(source, { budget: true });
    return { expr, reads: memberPathsOf(expr, ROOT) ?? new Set() };
  } catch {
    console.warn(`[forms] param '${paramId}' ${key} does not parse; it reads as false`);
    return NEVER;
  }
}

/**
 * The order visibility is decided in: params with no `visibleWhen` first, in declaration order, then each
 * rule-bearing param once every param it reads is decided, ties in declaration order. `undefined` when
 * the rules form a cycle (publish refuses one; the client then hides every param left in it).
 */
export function visibilityOrder(params: readonly ParamRuleSources[]): string[] | undefined {
  const order: string[] = [];
  const pending = new Map<string, ReadonlySet<string>>();
  for (const p of params) {
    if (p.visibleWhen === undefined) {
      order.push(p.id);
    } else {
      let reads: ReadonlySet<string> = new Set();
      try {
        reads = memberPathsOf(compile(p.visibleWhen), ROOT) ?? new Set();
      } catch {
        // unparseable: reads nothing here, and reads as false when evaluated
      }
      pending.set(p.id, reads);
    }
  }
  while (pending.size > 0) {
    const next = [...pending].find(([, reads]) =>
      [...reads].every((d) => order.includes(d) || !pending.has(d))
    );
    if (next === undefined) {
      return undefined;
    }
    pending.delete(next[0]);
    order.push(next[0]);
  }
  return order;
}

/**
 * A wire value as a rule reads it (ADR-0055 D2): int64 and timestamp (epoch micros) as numbers, a decimal
 * as the number nearest its digits, every zero +0, a list element by element.
 */
export function ruleValue(value: CommandValue): unknown {
  switch (value.t) {
    case 'int64':
    case 'timestamp':
      return plusZero(Number(value.v));
    case 'decimal':
      return plusZero(Number(value.v));
    case 'float64':
      return plusZero(value.v);
    case 'list':
      return value.v.map(ruleValue);
    case 'bytes':
      return undefined;
    default:
      return value.v;
  }
}

function plusZero(n: number): number {
  return n === 0 ? 0 : n;
}

/** Compile a command's rules once; evaluate them per change. */
export function compileRules(params: readonly ParamRuleSources[]): CompiledRules {
  const byId = new Map(params.map((p) => [p.id, p]));
  const order = visibilityOrder(params);
  const cyclic = new Set(
    order === undefined ? params.filter((p) => p.visibleWhen).map((p) => p.id) : []
  );
  const ordered = order ?? params.filter((p) => !cyclic.has(p.id)).map((p) => p.id);
  const compiled = new Map(
    params.map((p) => [
      p.id,
      {
        visible: compileRule(p.id, 'visibleWhen', p.visibleWhen),
        required: compileRule(p.id, 'requiredWhen', p.requiredWhen),
        enabled: compileRule(p.id, 'enabledWhen', p.enabledWhen),
      },
    ])
  );
  const any = params.some(
    (p) =>
      p.visibleWhen !== undefined || p.requiredWhen !== undefined || p.enabledWhen !== undefined
  );
  return {
    any,
    evaluate(wire) {
      const values: Record<string, unknown> = Object.create(null) as Record<string, unknown>;
      for (const [id, value] of Object.entries(wire)) {
        if (byId.has(id)) {
          values[id] = ruleValue(value);
        }
      }
      const ctx = { [ROOT]: values };
      const errors = new Map<string, string>();
      const visible = new Set<string>();
      for (const id of ordered) {
        const rule = compiled.get(id)?.visible;
        if (rule === undefined || holds(rule, ctx, values, errors)) {
          visible.add(id);
        } else {
          Reflect.deleteProperty(values, id); // a hidden param reads as absent to every later rule
        }
      }
      for (const id of cyclic) {
        Reflect.deleteProperty(values, id);
      }
      const required = new Set<string>();
      const enabled = new Set<string>();
      for (const id of params.map((p) => p.id)) {
        if (!visible.has(id)) {
          continue;
        }
        const rules = compiled.get(id);
        if (rules?.required !== undefined && holds(rules.required, ctx, values, errors)) {
          required.add(id);
        }
        if (rules?.enabled === undefined || enabledHolds(rules.enabled, ctx)) {
          enabled.add(id);
        }
      }
      return { visible, required, enabled, errors };
    },
  };
}

/** A rule's truth; an exhausted budget records its field errors and reads as true (the form cannot submit). */
function holds(
  rule: CompiledRule,
  ctx: Record<string, unknown>,
  values: Record<string, unknown>,
  errors: Map<string, string>
): boolean {
  try {
    return rule.expr.bool(ctx);
  } catch (e) {
    if (!(e instanceof ExprBudgetError)) {
      throw e;
    }
    const readAs = e.readAs;
    const blamed =
      readAs?.startsWith(`${ROOT}.`) === true
        ? [readAs.slice(ROOT.length + 1)]
        : [...rule.reads].filter((id) => Object.hasOwn(values, id)).sort();
    for (const id of blamed) {
      if (!errors.has(id)) {
        errors.set(id, BUDGET_MESSAGE);
      }
    }
    return true;
  }
}

/** `enabledWhen` is presentation: the server never reads it, so an exhausted budget disables rather than rejects. */
function enabledHolds(rule: CompiledRule, ctx: Record<string, unknown>): boolean {
  try {
    return rule.expr.bool(ctx);
  } catch {
    return false;
  }
}
