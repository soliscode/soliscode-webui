#!/usr/bin/env node
// Asserts that the client security lint (#139 slice 1) is actually LIVE, in two independent ways.
//
// Why this exists: a lint gate fails in silence, and it does so in two different places.
//
//   1. POLICY — reorder the flat-config blocks, widen a `files:` glob, or land a plugin bump that
//      renames a rule, and `pnpm lint` still goes green; it just stops checking. Pinned below with
//      ESLint's own `calculateConfigForFile`, i.e. what the linter would really apply per path.
//   2. COVERAGE — a rule can be correctly enabled and still not cover the sink you believe it
//      covers. This is not hypothetical: the first revision of this MR claimed `no-unsanitized`
//      covered iframe `srcdoc`. It does not (that sink is not in its defaults), so `srcdoc` was
//      documented as blocked while linting clean. The canary catches that class by linting a real
//      fixture with one violation per claimed sink and asserting the expected rule fires on it.
//
// Rule of thumb: anything doc 09 §Browser-side claims is blocked belongs in CANARY below.
//
// Run: `pnpm lint:selftest` (the gate `security-lint-selftest`).
import { ESLint } from 'eslint';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(import.meta.url);
const root = path.resolve(path.dirname(here), '../..');
const failures = [];

// ---------------------------------------------------------------------------------------------
// 1. Policy: which rules resolve at which severity, per file path.
// ---------------------------------------------------------------------------------------------

// These paths need not exist — calculateConfigForFile resolves on path shape, which is exactly the
// `files:`-glob behaviour under test.
const SRC = 'client/packages/components/src/grid.ts';
const TSX = 'client/packages/app-shell/src/app-shell.tsx';
const TEST = 'client/packages/components/src/grid.test.ts';
const E2E = 'client/apps/dev-harness/e2e/workspace.spec.ts';
const E2E_SYSTEM = 'client/apps/demo/e2e-system/charts.spec.ts';
const CONFIG = 'client/packages/components/vite.config.ts';

/** [file, rule, expected severity] — 2 = error, 0 = off. */
const POLICY = [
  // The XSS sinks doc 09 §Browser-side is about: blocking everywhere, source and tests alike.
  [SRC, 'no-unsanitized/property', 2],
  [SRC, 'no-unsanitized/method', 2],
  [TEST, 'no-unsanitized/property', 2],
  [E2E, 'no-unsanitized/method', 2],
  [SRC, 'no-restricted-properties', 2],

  // security/* promoted off its shipped `warn` — a warning does not fail `pnpm lint`.
  [SRC, 'security/detect-eval-with-expression', 2],
  [SRC, 'security/detect-unsafe-regex', 2],
  [SRC, 'security/detect-bidi-characters', 2],
  [SRC, 'security/detect-non-literal-regexp', 2],
  // ...minus the two rules subtracted with cause.
  [SRC, 'security/detect-object-injection', 0],
  [SRC, 'security/detect-possible-timing-attacks', 0],

  // Node-surface + ReDoS rules are scoped off where the input is repo-controlled, and ONLY there.
  // e2e-system is included deliberately: a bare `e2e/**` glob misses the demo app's system suite,
  // which is how this exemption was inconsistent in the first revision of this MR.
  [TEST, 'security/detect-non-literal-fs-filename', 0],
  [E2E, 'security/detect-non-literal-regexp', 0],
  [E2E_SYSTEM, 'security/detect-non-literal-regexp', 0],
  [E2E_SYSTEM, 'security/detect-unsafe-regex', 0],
  [CONFIG, 'security/detect-unsafe-regex', 0],
  // Narrow scoping, not a blanket test exemption:
  [TEST, 'security/detect-eval-with-expression', 2],
  [E2E_SYSTEM, 'security/detect-eval-with-expression', 2],

  // React security subset — TSX only.
  [TSX, 'react/no-danger', 2],
  [TSX, 'react/jsx-no-script-url', 2],
  [TSX, 'react/jsx-no-target-blank', 2],
];

const eslint = new ESLint({ cwd: root });
const severityOf = (config, rule) => {
  const entry = config.rules?.[rule];
  if (entry === undefined) return 0; // absent === off
  const level = Array.isArray(entry) ? entry[0] : entry;
  return { off: 0, warn: 1, error: 2 }[level] ?? level; // normalise string severities
};

const configs = new Map();
for (const [file, rule, want] of POLICY) {
  if (!configs.has(file)) {
    configs.set(file, await eslint.calculateConfigForFile(path.join(root, file)));
  }
  const got = severityOf(configs.get(file), rule);
  if (got !== want) {
    failures.push(
      `policy: ${rule} on ${file} — expected severity ${String(want)}, resolved ${String(got)}`
    );
  }
}

// ---------------------------------------------------------------------------------------------
// 2. Canary: does each claimed sink actually report?
// ---------------------------------------------------------------------------------------------
// Every row of the doc 09 "Client static analysis" table must appear here, or the table is making
// a claim nothing checks. `expect: <ruleId>` comments bind to the next non-expect line, and stack —
// a sink covered by two rules asserts both, so neither can quietly stop covering it.
//
// lintText cannot be used: the type-aware config resolves through projectService, which rejects a
// path that is not really in a tsconfig project. So this writes a real file and removes it again.
//
// U+202E (right-to-left override) is built from its code point, never written literally: a literal
// one here would be exactly the invisible-reordering trick the rule exists to catch, and it would
// sit in a file that `pnpm lint` does not cover (eslint runs per-package, so tools/ is unlinted).
const RLO = String.fromCodePoint(0x202e);

const CANARY = `/* Generated by tools/eslint-security/selftest.mjs. Deleted immediately. Never commit. */
export function sinks(el: HTMLElement, f: HTMLIFrameElement, r: Range, dirty: string): void {
  // expect: no-unsanitized/property
  // expect: no-restricted-properties
  el.innerHTML = dirty;
  // expect: no-unsanitized/property
  // expect: no-restricted-properties
  el.outerHTML = dirty;
  // expect: no-restricted-properties
  f.srcdoc = dirty;
  // expect: no-unsanitized/method
  el.insertAdjacentHTML('beforeend', dirty);
  // expect: no-unsanitized/method
  // expect: no-restricted-properties
  document.write(dirty);
  // expect: no-unsanitized/method
  document.writeln(dirty);
  // expect: no-unsanitized/method
  r.createContextualFragment(dirty);
  // expect: security/detect-eval-with-expression
  eval(dirty);
  // expect: security/detect-non-literal-regexp
  const dynamic = new RegExp(dirty);
  // expect: security/detect-unsafe-regex
  const catastrophic = /^(a+)+$/;
  // expect: security/detect-bidi-characters
  const reordered = 'benign${RLO}suffix';
  void dynamic;
  void catastrophic;
  void reordered;
}

export const Sinks = ({ h, u }: { h: string; u: string }): JSX.Element => (
  <div>
    {/* expect: react/no-danger */}
    <div dangerouslySetInnerHTML={{ __html: h }} />
    {/* expect: react/no-danger */}
    {/* expect: react/no-danger-with-children */}
    <div dangerouslySetInnerHTML={{ __html: h }}>child</div>
    {/* expect: react/jsx-no-target-blank */}
    <a href={u} target="_blank">t</a>
    {/* expect: react/jsx-no-script-url */}
    <a href="javascript:alert(1)">s</a>
  </div>
);
`;

// The `finally` below is exception-safe but not signal-safe: SIGINT/SIGKILL mid-run can leave the
// fixture behind. Two belts — it is gitignored (so a stray copy cannot be committed), and it is
// removed on the way IN as well as out. A survivor is loud rather than silent either way: it is a
// file full of deliberate violations sitting in a linted package.
const canaryPath = path.join(root, 'client/packages/app-shell/src/__security-canary.tmp.tsx');
fs.rmSync(canaryPath, { force: true });
try {
  fs.writeFileSync(canaryPath, CANARY);
  const [result] = await new ESLint({ cwd: root }).lintFiles([canaryPath]);

  // severity === 2 only. A rule downgraded to `warn` still produces a message, and `pnpm lint` does
  // not fail on warnings — counting those would let the canary pass on a gate that no longer blocks.
  const blocking = (result?.messages ?? []).filter((m) => m.severity === 2);
  const reported = new Set(blocking.map((m) => `${String(m.line)}:${m.ruleId ?? ''}`));
  const onLine = (n) => blocking.filter((m) => m.line === n).map((m) => m.ruleId ?? '(core)');

  const lines = CANARY.split('\n');
  let pending = [];
  lines.forEach((line, i) => {
    const want = /expect:\s*([\w@/-]+)/.exec(line)?.[1];
    if (want !== undefined) {
      pending.push(want);
      return;
    }
    if (pending.length === 0) return;
    const target = i + 1; // 1-indexed
    for (const rule of pending) {
      if (!reported.has(`${String(target)}:${rule}`)) {
        const got = onLine(target);
        failures.push(
          `canary: line ${String(target)} (${line.trim()}) — expected ${rule}, got ` +
            (got.length > 0 ? got.join(', ') : 'NOTHING (sink is unchecked)')
        );
      }
    }
    pending = [];
  });
  if (pending.length > 0) {
    failures.push(`canary: trailing expect(s) with no line to bind to: ${pending.join(', ')}`);
  }
} finally {
  fs.rmSync(canaryPath, { force: true });
}

// ---------------------------------------------------------------------------------------------

if (failures.length > 0) {
  console.error(
    `eslint security self-test FAILED — the security lint is not what the config and doc 09 claim:\n` +
      failures.map((f) => `  ${f}`).join('\n') +
      `\n\nA 'policy:' failure means a flat-config block moved or a glob changed shape. A 'canary:'\n` +
      `failure means a sink doc 09 claims is blocked is not actually blocked. If the change was\n` +
      `deliberate, update ${path.relative(root, here)} and doc 09 in the same commit.`
  );
  process.exit(1);
}

console.log(
  `eslint security self-test OK — ${String(POLICY.length)} policy assertions, ` +
    `${String((CANARY.match(/expect:/g) ?? []).length)} sink canaries.`
);
