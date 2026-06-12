// Shared flat config for all @soliscode/* packages (doc 12 §Client build).
// Type-aware linting via typescript-eslint projectService; React rules apply
// once component packages land. Architecture rules live in .dependency-cruiser.cjs.
import eslint from '@eslint/js';
import tseslint from 'typescript-eslint';
import reactHooks from 'eslint-plugin-react-hooks';
import jsxA11y from 'eslint-plugin-jsx-a11y';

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

  // React rules — scoped to TSX so worker/store packages carry no React assumptions.
  {
    files: ['**/*.tsx'],
    plugins: {
      'react-hooks': reactHooks,
      'jsx-a11y': jsxA11y,
    },
    rules: {
      ...reactHooks.configs.recommended.rules,
      // Q5 (WCAG 2.1 AA): static half of the a11y gate; axe-core Playwright checks are the other half.
      ...jsxA11y.flatConfigs.recommended.rules,
    },
  },

  // Config files: lint without type information (not part of any tsconfig project).
  {
    files: ['**/*.config.{ts,mts,js,mjs,cjs}', 'eslint.config.mjs'],
    extends: [tseslint.configs.disableTypeChecked],
  }
);
