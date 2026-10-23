# Static fixture packs (#275)

Installed beside the built `probe` pack by `tools/e2e-monolith.sh` for the dev-harness suite. Not a
workspace package: nothing builds them.

- `stale/`: an install whose `pack-index.json` names a version the declaration does not, so the UI
  server REPORTS it in `/packs/index.json` (`bundle: null`, `problem`) instead of serving it. The pack
  spec asserts the shell shows that reason.
