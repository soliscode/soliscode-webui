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
      // This list is NOT redundant with no-unsanitized below, in two distinct ways:
      //   1. it is stricter where they overlap — no-unsanitized permits a literal-string sink write,
      //      this bans innerHTML/outerHTML/document.write outright (doc 09 makes it categorical for
      //      the grid's imperative cell writers);
      //   2. it covers `srcdoc`, which no-unsanitized's default sink list does NOT check.
      // (2) is why this is a list to maintain rather than a superset argument: no-unsanitized's
      // coverage is whatever upstream's defaults are, so anything we claim beyond them is ours to
      // enforce. The canary in tools/eslint-security/selftest.mjs pins every sink named here and in
      // doc 09 by actually linting it — that is what caught `srcdoc` being an overclaim.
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
        {
          property: 'srcdoc',
          message: 'XSS surface (doc 09): an iframe srcdoc is parsed as HTML in this origin.',
        },
        { object: 'document', property: 'write', message: 'XSS surface (doc 09).' },
      ],
      // Streaming code is promise-heavy; a floating promise in the connection layer is a bug.
      '@typescript-eslint/no-floating-promises': 'error',
    },
  },

  // --- Security lint (#139 slice 1) -------------------------------------------------------
  // The lint half of the client security gate, run by `pnpm lint`. Dataflow analysis (Semgrep) is
  // slice 2 of #139 and is NOT in the tree yet — nothing below depends on it. See doc 09
  // §Browser-side for what is and is not covered today.

  // HTML-injection sinks, with taint tracking through local variables: catches the assignment form
  // (`el.innerHTML = dirty`) AND the method form (`insertAdjacentHTML`, `document.write/writeln`,
  // `Range.createContextualFragment`), which the property blacklist above cannot see. Its default
  // sink list does NOT include `srcdoc` — that one is banned categorically above.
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
      // is built on keyed row/column maps. The real object-injection risk here — a hostile key
      // reaching the expression evaluator — is covered by packages/expr's own prototype-safety
      // tests (`row["constructor"]` resolves to undefined).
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
      // Both suites named explicitly. A bare `e2e/**` misses the demo app's `e2e-system/` (see its
      // `e2e:system` script and turbo's lint inputs); a wildcard `e2e*/**` would silently adopt any
      // future `e2e-helpers/`-style directory holding real code. Add new suites here deliberately.
      '**/e2e/**/*.ts',
      '**/e2e-system/**/*.ts',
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

  // Config files and package build scripts (the `codegen` tasks): lint without type information,
  // since neither is part of any tsconfig project — with the type-aware layer on, the parser has no
  // program to consult and errors outright. Still LINTED, unlike generated output, which is ignored:
  // a build script is code, and it runs in the build.
  //
  // This must stay LAST. A later flat config wins, and the block above turns `projectService` on for
  // everything, so the same override placed earlier is silently re-enabled.
  {
    // The panel SDK's build preset (`@soliscode/panel-sdk/vite`, #275) is the same kind of file: plain JS
    // run by a pack's Vite build under Node, shipped as-is rather than compiled.
    files: [
      '**/*.config.{ts,mts,js,mjs,cjs}',
      'eslint.config.mjs',
      '**/scripts/*.mjs',
      'client/packages/panel-sdk/{vite.mjs,vite.d.mts,test-setup.mjs}',
      // The schema package's CLI and build step (#277): plain Node scripts, shipped or run as-is.
      'client/packages/app-schema/{bin,scripts}/*.mjs',
    ],
    extends: [tseslint.configs.disableTypeChecked],
    // These run under Node, not in the browser environment the rest of the config assumes.
    languageOptions: { globals: { console: 'readonly', process: 'readonly', URL: 'readonly' } },
  },
  {
    // The kit's test setup (#276) runs in the pack's test DOM (jsdom), so it sees the DOM globals.
    files: ['client/packages/panel-sdk/test-setup.mjs'],
    languageOptions: {
      globals: { window: 'readonly', document: 'readonly', HTMLCanvasElement: 'readonly' },
    },
  }
);
