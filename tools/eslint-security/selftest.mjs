#!/usr/bin/env node
// Asserts that the client security lint (#139 slice 1) is actually LIVE.
//
// Why this exists: a lint gate fails silently. Reorder the flat-config blocks, widen a `files:`
// glob, or land a plugin bump that renames a rule, and `pnpm lint` still goes green — it just
// stops checking. Nothing in the build would notice. This pins the resolved policy per file path
// (ESLint's own `calculateConfigForFile`, i.e. what the linter would really apply) rather than
// re-testing the plugins, which is upstream's job.
//
// Run: `pnpm lint:selftest` (CI: quality:client).
import { ESLint } from 'eslint';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');

// Representative paths. These need not exist — calculateConfigForFile resolves on path shape,
// which is exactly the `files:`-glob behaviour under test.
const SRC = 'client/packages/components/src/grid.ts';
const TSX = 'client/packages/app-shell/src/app-shell.tsx';
const TEST = 'client/packages/components/src/grid.test.ts';
const E2E = 'client/apps/dev-harness/e2e/workspace.spec.ts';
const CONFIG = 'client/packages/components/vite.config.ts';

/** [file, rule, expected severity] — 2 = error, 0 = off. */
const EXPECTED = [
  // The XSS sinks doc 09 §Browser-side is about: blocking everywhere, source and tests alike.
  [SRC, 'no-unsanitized/property', 2],
  [SRC, 'no-unsanitized/method', 2],
  [TEST, 'no-unsanitized/property', 2],
  [E2E, 'no-unsanitized/method', 2],
  // The hand-rolled categorical ban stays layered under no-unsanitized (see eslint.config.mjs).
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
  [TEST, 'security/detect-non-literal-fs-filename', 0],
  [E2E, 'security/detect-non-literal-regexp', 0],
  [CONFIG, 'security/detect-unsafe-regex', 0],
  [TEST, 'security/detect-eval-with-expression', 2], // narrow scoping, not a blanket test exemption

  // React security subset — TSX only.
  [TSX, 'react/no-danger', 2],
  [TSX, 'react/jsx-no-script-url', 2],
  [TSX, 'react/jsx-no-target-blank', 2],
];

const eslint = new ESLint({ cwd: root });
const severityOf = (config, rule) => {
  const entry = config.rules?.[rule];
  if (entry === undefined) return 0; // absent === off
  return Array.isArray(entry) ? entry[0] : entry;
};

const configs = new Map();
const failures = [];
for (const [file, rule, want] of EXPECTED) {
  if (!configs.has(file)) {
    configs.set(file, await eslint.calculateConfigForFile(path.join(root, file)));
  }
  const got = severityOf(configs.get(file), rule);
  if (got !== want) {
    failures.push(
      `  ${rule} on ${file}: expected severity ${String(want)}, resolved ${String(got)}`
    );
  }
}

if (failures.length > 0) {
  console.error(
    `eslint security self-test FAILED — the security lint policy is not what the config claims:\n${failures.join('\n')}\n\n` +
      `Either a flat-config block moved/regressed, or the policy changed deliberately — if the\n` +
      `latter, update EXPECTED in ${path.relative(root, fileURLToPath(import.meta.url))} in the same commit.`
  );
  process.exit(1);
}

console.log(`eslint security self-test OK — ${String(EXPECTED.length)} rule/path assertions hold.`);
