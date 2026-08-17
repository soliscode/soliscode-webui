// Shared flat config for all @soliscode/* packages (doc 12 §Client build).
// Type-aware linting via typescript-eslint projectService; React rules apply
// once component packages land. Architecture rules live in .dependency-cruiser.cjs.
import eslint from '@eslint/js';
import tseslint from 'typescript-eslint';
import reactHooks from 'eslint-plugin-react-hooks';
import jsxA11y from 'eslint-plugin-jsx-a11y';
import noUnsanitized from 'eslint-plugin-no-unsanitized';
import security from 'eslint-plugin-security';
import react from 'eslint-plugin-react';

export default tseslint.config(
  {
    ignores: [
      '**/dist/**',
      '**/coverage/**',
      '**/node_modules/**',
      '**/src/gen/**', // buf-generated protocol sources (doc 12: never linted, never committed)
      '.turbo/**',
    ],
  },

  eslint.configs.recommended,
  ...tseslint.configs.strictTypeChecked,
  {
    languageOptions: {
      parserOptions: {
        projectService: true,
        tsconfigRootDir: import.meta.dirname,
      },
    },
    rules: {
      // doc 09 §Browser-side: XSS — rendering goes through React/textContent, never innerHTML.
      // Deliberately NESTED with no-unsanitized below, not duplicated: no-unsanitized permits a
      // literal-string sink write, this bans the three sinks outright (doc 09 makes it categorical
      // for the grid's imperative cell writers). The strict rule can never pass where the loose one
      // fails, so the pair cannot drift into disagreeing about what is legal.
      'no-restricted-properties': [
        'error',
        {
          property: 'innerHTML',
          message: 'XSS surface (doc 09): use textContent or React rendering.',
        },
        {
          property: 'outerHTML',
          message: 'XSS surface (doc 09): use textContent or React rendering.',
        },
        { object: 'document', property: 'write', message: 'XSS surface (doc 09).' },
      ],
      // Streaming code is promise-heavy; a floating promise in the connection layer is a bug.
      '@typescript-eslint/no-floating-promises': 'error',
    },
  },

  // --- Security lint (#139 slice 1) -------------------------------------------------------
  // The static half of the client security gate; Semgrep (tools/semgrep) carries the dataflow
  // half. Both run under `pnpm lint` / `pnpm sast` — see doc 09 §Browser-side.

  // HTML-injection sinks, dataflow-aware: covers the assignment AND method forms of every sink
  // (insertAdjacentHTML, Range.createContextualFragment, srcdoc, document.write/writeln), which the
  // hand-rolled property blacklist above cannot see.
  noUnsanitized.configs.recommended,

  // eval / new Function / non-literal require / ReDoS / bidi-character (Trojan Source) smuggling.
  // Relevant beyond the obvious: @soliscode/expr is a real evaluator whose results reach app-shell
  // and bulk-invoke.
  security.configs.recommended,
  {
    rules: {
      // The pack ships every rule at `warn`, and `pnpm lint` does not fail on warnings — so as
      // shipped it is advisory, not a gate. Promote wholesale, then subtract. Failing closed also
      // means a rule added by a future plugin bump arrives blocking rather than silently ignored;
      // the version is lockfile-pinned, so that can only happen on a deliberate upgrade.
      ...Object.fromEntries(
        Object.keys(security.rules).map((name) => [`security/${name}`, 'error'])
      ),

      // Unusable under `noUncheckedIndexedAccess`: fires on every `obj[key]` read, and this codebase
      // is built on keyed row/column maps. Real object-injection risk is covered by the expr
      // evaluator's own prototype-safety tests (packages/expr) and by the Semgrep rules.
      'security/detect-object-injection': 'off',

      // Pure identifier-name heuristic (/token|secret|password|hash|key/i on a comparison). Every
      // match in this repo is a monotonic sequence counter guarding a stale reply — `selectionToken`
      // (grid.ts), `token` from `tokenSeq += 1` (portal-registry.ts) — not a secret. Browser-side
      // timing attacks are also outside doc 09's threat model: the comparands are values the client
      // already holds.
      'security/detect-possible-timing-attacks': 'off',
    },
  },
  {
    // Tests, e2e specs and build config are not an attack surface: they run on developer/CI machines
    // over repo-controlled input (fixture paths under protocol/ and metadata/, module ids in the Vite
    // build graph). The Node-surface rules and the ReDoS heuristic report only that shape here.
    files: [
      '**/*.test.{ts,tsx}',
      '**/*.bench.ts',
      '**/e2e/**/*.ts',
      '**/*.config.{ts,mts,js,mjs,cjs}',
    ],
    rules: {
      'security/detect-non-literal-fs-filename': 'off',
      'security/detect-non-literal-regexp': 'off',
      'security/detect-non-literal-require': 'off',
      'security/detect-child-process': 'off',
      'security/detect-unsafe-regex': 'off',
    },
  },

  // React rules — scoped to TSX so worker/store packages carry no React assumptions.
  {
    files: ['**/*.tsx'],
    plugins: {
      'react-hooks': reactHooks,
      'jsx-a11y': jsxA11y,
      react,
    },
    settings: {
      // Pinned rather than 'detect': react is a devDependency of the component packages, not of the
      // repo root where this config resolves from.
      react: { version: '19.2' },
    },
    rules: {
      ...reactHooks.configs.recommended.rules,
      // Q5 (WCAG 2.1 AA): static half of the a11y gate; axe-core Playwright checks are the other half.
      ...jsxA11y.flatConfigs.recommended.rules,
      // Security subset of eslint-plugin-react only. The full `react/recommended` set is a separate
      // (quality, not security) decision — most of it duplicates what TS already proves.
      'react/no-danger': 'error',
      'react/no-danger-with-children': 'error',
      'react/jsx-no-script-url': 'error',
      'react/jsx-no-target-blank': ['error', { enforceDynamicLinks: 'always' }],
    },
  },

  // Config files: lint without type information (not part of any tsconfig project).
  {
    files: ['**/*.config.{ts,mts,js,mjs,cjs}', 'eslint.config.mjs'],
    extends: [tseslint.configs.disableTypeChecked],
  }
);
