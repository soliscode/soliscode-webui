# Instructions for Codex and other agents

This project's conventions are written for Claude Code and apply to every agent. Read them before
reviewing or changing anything:

- [`CLAUDE.md`](CLAUDE.md): build gates, conventions, and where this project departs from the shared
  rules.
- `~/.claude/plugins/marketplaces/soliscode-0.1.17/claude-plugin/rules.md`: the rules every SolisCode
  project shares (tasks, GitLab issues, where issue #N is task T-N; branches; reviews; commits), from
  the Claude Code plugin `soliscode`, pinned to soliscode-parent 0.1.17 in `.claude/settings.json`.
  Where `CLAUDE.md` departs from them, `CLAUDE.md` wins.
- `~/.claude/plugins/marketplaces/soliscode-0.1.17/claude-plugin/review-standard.md`: how a change is
  reviewed, by you and by the `soliscode:code-reviewer` and `soliscode:design-reviewer` agents alike
  (`~/.claude/plugins/marketplaces/soliscode-0.1.17/claude-plugin/agents/` has their briefs). Its
  second half is the "Review focus" of [`.claude/soliscode-project.md`](.claude/soliscode-project.md):
  what to read first, what to look for in this project, and the read-only commands you may run.
- [`.claude/rules/`](.claude/rules/): subsystem rules (`server.md`, `client.md`, `release.md`); each
  file's `paths:` header says which part of the tree it governs.
- [`.claude/review-discipline.md`](.claude/review-discipline.md): how claims are verified here. A
  structural claim carries the command that proves it; a safety claim ("X cannot happen") needs an
  enumeration or an impossibility, never an example.
- [`docs/design/`](docs/design/README.md): the authoritative specs and ADRs.

When reviewing, verify each finding against the code and cite `path:line`. Give each a severity
(Blocker, Major, Minor, Nit) and end with a verdict (APPROVE or CHANGES REQUESTED). A wrong finding
costs more than a missed nit.
