# Instructions for Codex and other agents

This project's conventions are written for Claude Code and apply to every agent. Read them before
reviewing or changing anything:

- [`CLAUDE.md`](CLAUDE.md): build gates, conventions, and the MR workflow.
- [`.claude/rules/`](.claude/rules/): subsystem rules (`server.md`, `client.md`, `release.md`); each
  file's `paths:` header says which part of the tree it governs.
- [`.claude/review-discipline.md`](.claude/review-discipline.md): how claims are verified here. A
  structural claim carries the command that proves it; a safety claim ("X cannot happen") needs an
  enumeration or an impossibility, never an example.
- [`docs/design/`](docs/design/README.md): the authoritative specs and ADRs.

When reviewing, verify each finding against the code and cite `path:line`. Give each a severity
(Blocker, Major, Minor, Nit) and end with a verdict (APPROVE or CHANGES REQUESTED for an MR;
ALL CLEAR or CHANGES REQUESTED for a design). A wrong finding costs more than a missed nit.
