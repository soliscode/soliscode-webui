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
      // ADR-0045 D4: the panel contract sits ABOVE these packages and below app-shell. One of them
      // importing it (even a type, tsPreCompilationDeps) would close a cycle through the contract.
      name: 'panel-sdk-sits-above-the-core-packages',
      severity: 'error',
      from: {
        path: '^client/packages/(protocol|connection|data|expr|theme|components|layout|settings)/',
      },
      // The workspace path for a resolved import; the bare name for one whose package does not (yet)
      // declare the dependency, which depcruise records unresolved.
      to: { path: '^(client/packages/panel-sdk/|@soliscode/panel-sdk$)' },
    },
    {
      // ADR-0045 D9: an in-repo pack is the PROOF that the public contract is enough for a real panel,
      // so it may import only the contract and the shared modules (D4/D10) — never a private workspace
      // package. A building block it needs that is not SDK API is a contract gap: close it in the SDK.
      name: 'packs-use-only-the-public-contract',
      severity: 'error',
      // The shipped code: a pack's own tests may use the test runner and node built-ins.
      from: { path: '^client/packs/([^/]+)/src/', pathNot: '[.]test[.]tsx?$' },
      to: {
        pathNot: [
          '^client/packs/$1/',
          '^(client/packages/panel-sdk/|@soliscode/panel-sdk$)',
          // The shared modules: one instance each, provided by the shell (D10)
          // (a pnpm path ends `node_modules/<name>/`, after its `.pnpm/<name>@<version>/` store segment).
          '(^|/)node_modules/(react|react-dom|antd|echarts)/',
          '^(react|react-dom|antd|echarts)($|/)',
        ],
      },
    },
    {
      // ADR-0052 D4: a DECLARED core view type (the KPI tile, #278) is the doc 16 G4 proof for core types,
      // so its mount may import only the public contract and the shared modules, exactly as a pack may.
      // And markdown-it (ADR-0054 D1), bundled, not shared: an out-of-repo pack could bundle it too.
      name: 'core-panels-use-only-the-public-contract',
      severity: 'error',
      from: {
        path: '^client/packages/app-shell/src/core-panels/',
        pathNot: '[.]test[.]tsx?$',
      },
      to: {
        pathNot: [
          '^client/packages/app-shell/src/core-panels/',
          '^(client/packages/panel-sdk/|@soliscode/panel-sdk$)',
          '(^|/)node_modules/(react|react-dom|antd|echarts)/',
          '^(react|react-dom|antd|echarts)($|/)',
          '(^|/)node_modules/markdown-it/',
          '^markdown-it($|/)',
        ],
      },
    },
    {
      // ADR-0046 D2: a pack is installed into webui.packs.dir and loaded through /packs, never compiled
      // into anything. The bare name too: once the dependency is gone, a re-added import is recorded
      // unresolved, by its package name.
      name: 'nothing-imports-a-pack',
      severity: 'error',
      from: { path: '^client/(packages|apps|fixtures)/' },
      to: { path: '^(client/packs/|@soliscode/pack-)' },
    },
    {
      name: 'only-apps-import-app-shell',
      severity: 'error',
      comment: 'app-shell is the composition root (doc 12): only apps/ entries may import it.',
      from: { path: '^client/packages/(?!app-shell)' },
      to: { path: '^(client/packages/app-shell|@soliscode/app-shell$)' },
    },
  ],
  options: {
    // A workspace import (`@soliscode/x`) resolves through the pnpm link to `client/packages/x/dist/...`.
    // Not FOLLOWED (a build output has nothing to check), but kept in the graph, so the cross-package
    // rules above can see the edge. Excluding `dist` dropped every such edge, and those rules checked
    // nothing for a package import (#273).
    doNotFollow: { path: '(node_modules|(^|/)dist/)' },
    exclude: { path: '(^|/)(coverage|src/gen)/' },
    tsPreCompilationDeps: true,
  },
};
