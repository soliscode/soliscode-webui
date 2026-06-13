# client/apps

Vite applications (pnpm workspace `client/apps/*`, doc 12 §monorepo layout).

- **dev-harness** — component playground / manual test app; lands in M1
  (docs/design/system/14-implementation-plan.md), grows with each component.

Example end-user apps live under the repo-root `examples/` tree, not here.

(This file keeps the otherwise-empty directory under version control so the
workspace glob and `pnpm arch` resolve in a fresh checkout.)
