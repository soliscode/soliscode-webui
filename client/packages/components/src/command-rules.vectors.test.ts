/**
 * The TS half of `metadata/vectors/command-rules/rules.json` (ADR-0055 D2): each case's rules are compiled
 * by {@link compileRules} and evaluated over its typed wire params, and the client's verdict (would the form
 * submit?) is each visible field's own contract with its effective requiredness, plus no exhausted budget.
 * The Java half, `CommandRulesVectorTest`, drives the same cases through `CommandRouter`. A `serverOnly`
 * case (the shape gate, the audit) is the server's alone: the form never builds such a frame.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import type { CommandValue } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { compileField, fromCommandValue, type ParamDeclaration } from './field-contract.js';
import { compileRules, type ParamRuleSources } from './param-rules.js';

const FILE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/command-rules/rules.json'
);

type Declaration = ParamDeclaration & ParamRuleSources;

interface RulesCase {
  name: string;
  params: Declaration[];
  wire: Record<string, { t: string; v: unknown }>;
  visible: string[] | null;
  required: string[] | null;
  sent: string[] | null;
  enabled: string[] | null;
  outcome: 'accepted' | { fieldErrors: string[] } | { client: unknown; server: unknown };
  serverOnly?: boolean;
}

function wireValue(raw: { t: string; v: unknown }): CommandValue {
  switch (raw.t) {
    case 'int64':
    case 'timestamp':
      return { t: raw.t, v: BigInt(raw.v as string) };
    case 'list':
      return { t: 'list', v: (raw.v as { t: string; v: unknown }[]).map(wireValue) };
    case 'string': {
      const v = raw.v as string | { $repeat: [string, number] };
      return { t: 'string', v: typeof v === 'string' ? v : v.$repeat[0].repeat(v.$repeat[1]) };
    }
    default:
      return raw as CommandValue;
  }
}

const sorted = (ids: Iterable<string>): string[] => [...ids].sort();

const doc = JSON.parse(readFileSync(FILE, 'utf8')) as { cases: RulesCase[] };

describe('command-rules vectors (client half, ADR-0055 D2)', () => {
  it('the corpus reaches us', () => {
    expect(doc.cases.filter((c) => c.serverOnly !== true).length).toBeGreaterThanOrEqual(15);
  });

  for (const c of doc.cases.filter((x) => x.serverOnly !== true)) {
    it(c.name, () => {
      const rules = compileRules(c.params);
      const wire = Object.fromEntries(Object.entries(c.wire).map(([k, v]) => [k, wireValue(v)]));
      const outcome = rules.evaluate(wire);
      const required = new Set(outcome.required);
      for (const p of c.params) {
        if (p.required === true && outcome.visible.has(p.id)) {
          required.add(p.id);
        }
      }
      expect(sorted(outcome.visible)).toEqual(sorted(c.visible ?? []));
      expect(sorted(required)).toEqual(sorted(c.required ?? []));
      expect(sorted(outcome.enabled)).toEqual(sorted(c.enabled ?? []));
      expect(sorted(Object.keys(wire).filter((id) => outcome.visible.has(id)))).toEqual(
        sorted(c.sent ?? [])
      );
      const errors = new Set(outcome.errors.keys());
      for (const p of c.params) {
        if (!outcome.visible.has(p.id)) {
          continue;
        }
        const contract = compileField({ ...p, required: required.has(p.id) });
        const value = wire[p.id];
        if (
          contract.validate(value === undefined ? undefined : fromCommandValue(value)) !== undefined
        ) {
          errors.add(p.id);
        }
      }
      const expected =
        typeof c.outcome === 'object' && 'client' in c.outcome ? c.outcome.client : c.outcome;
      if (expected === 'accepted') {
        expect(sorted(errors)).toEqual([]);
      } else {
        expect(sorted(errors)).toEqual(sorted((expected as { fieldErrors: string[] }).fieldErrors));
      }
    });
  }
});
