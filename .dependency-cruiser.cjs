/**
 * Architecture rules for the client workspace — the dependency-cruiser analog of the
 * server-side ArchUnit layering rule (doc 12 §Maven structure). Package graph per
 * doc 12 tree and doc 05 layering: React renders chrome; the data plane bypasses React.
 *
 * Run: pnpm arch  (validates client/packages and client/apps)
 */
module.exports = {
  forbidden: [
    {
      name: 'no-circular',
      severity: 'error',
      comment: 'Circular dependencies between modules are always a defect.',
      from: {},
      to: { circular: true },
    },
    {
      name: 'protocol-stands-alone',
      severity: 'error',
      comment:
        '@soliscode/protocol is the dependency root (doc 12): generated types + codec only, ' +
        'no imports from other workspace packages.',
      from: { path: '^client/packages/protocol/src' },
      to: { path: '^client/packages/(?!protocol)' },
    },
    {
      name: 'connection-is-react-free',
      severity: 'error',
      comment:
        'The connection layer runs in the SharedWorker (doc 05, ADR-0005) — it must never ' +
        'import React or DOM-rendering packages.',
      from: { path: '^client/packages/connection/src' },
      to: { dependencyTypes: ['npm'], path: '^(react|react-dom)$' },
    },
    {
      name: 'data-stores-are-react-free',
      severity: 'error',
      comment:
        'PanelStores are plain TS outside React (doc 05 §State model). React hooks over ' +
        'stores live in a dedicated react/ subtree of @soliscode/data, nothing else may import React.',
      from: { path: '^client/packages/data/src/(?!react/)' },
      to: { dependencyTypes: ['npm'], path: '^(react|react-dom)$' },
    },
    {
      name: 'only-apps-import-app-shell',
      severity: 'error',
      comment: 'app-shell is the composition root (doc 12): only apps/ entries may import it.',
      from: { path: '^client/packages/(?!app-shell)' },
      to: { path: '^client/packages/app-shell' },
    },
  ],
  options: {
    doNotFollow: { path: 'node_modules' },
    exclude: { path: '(^|/)(dist|coverage|src/gen)/' },
    tsPreCompilationDeps: true,
  },
};
