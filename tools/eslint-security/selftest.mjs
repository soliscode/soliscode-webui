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
// Run: `pnpm lint:selftest` (CI: build:client).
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
// `// expect: <ruleId>` binds to the NEXT line. lintText cannot be used here — the type-aware
// config resolves through projectService, which rejects a path that is not really in a tsconfig
// project — so this writes a real file into a package and removes it again.

const CANARY = `/* Generated by tools/eslint-security/selftest.mjs. Deleted immediately. Never commit. */
export function sinks(el: HTMLElement, f: HTMLIFrameElement, dirty: string): void {
  // expect: no-unsanitized/property
  el.innerHTML = dirty;
  // expect: no-restricted-properties
  el.outerHTML = '';
  // expect: no-restricted-properties
  f.srcdoc = dirty;
  // expect: no-unsanitized/method
  el.insertAdjacentHTML('beforeend', dirty);
  // expect: no-unsanitized/method
  document.write(dirty);
  // expect: security/detect-eval-with-expression
  eval(dirty);
}

export const Sinks = ({ h, u }: { h: string; u: string }): JSX.Element => (
  <div>
    {/* expect: react/no-danger */}
    <div dangerouslySetInnerHTML={{ __html: h }} />
    {/* expect: react/jsx-no-target-blank */}
    <a href={u} target="_blank">t</a>
    {/* expect: react/jsx-no-script-url */}
    <a href="javascript:alert(1)">s</a>
  </div>
);
`;

const canaryPath = path.join(root, 'client/packages/app-shell/src/__security-canary.tmp.tsx');
try {
  fs.writeFileSync(canaryPath, CANARY);
  const [result] = await new ESLint({ cwd: root }).lintFiles([canaryPath]);
  const reported = new Set(
    (result?.messages ?? []).map((m) => `${String(m.line)}:${m.ruleId ?? ''}`)
  );

  CANARY.split('\n').forEach((line, i) => {
    const want = /expect:\s*([\w@/-]+)/.exec(line)?.[1];
    if (want === undefined) return;
    const target = i + 2; // 1-indexed, and the expectation binds to the next line
    if (!reported.has(`${String(target)}:${want}`)) {
      const got = [...reported]
        .filter((r) => r.startsWith(`${String(target)}:`))
        .map((r) => r.split(':')[1] || '(none)');
      failures.push(
        `canary: line ${String(target)} (${CANARY.split('\n')[target - 1]?.trim() ?? ''}) — ` +
          `expected ${want}, got ${got.length > 0 ? got.join(', ') : 'NOTHING (sink is unchecked)'}`
      );
    }
  });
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
