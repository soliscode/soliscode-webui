---
name: codex-review
description: Run the Codex review of the current branch against main (the project's MR review gate), verify its findings, and post them with resolutions to the MR. Use before merging any MR, or for a retroactive review of a merged one.
argument-hint: "<MR number> [base ref]"
---

# Codex review of the current branch

Codex runs through its CLI. The `codex mcp-server` MCP route was removed from codex-cli, so don't
configure it. Codex reads `AGENTS.md`, which points it at `CLAUDE.md`, `.claude/rules/` and
`.claude/review-discipline.md`, so it reviews to the same standard.

Never add `--dangerously-bypass-approvals-and-sandbox` or a sandbox override (`-s`, `-c sandbox_mode=`);
the review needs read-only access only. (For that reason the project settings do not pre-approve
`codex` commands: a wildcard rule would approve those flags too.)

1. **Commit everything first.** Codex reviews committed changes against the base (default `main`).
2. **Run it in the background** (a review takes about 4–15 minutes at xhigh effort; wait for the
   completion notification rather than polling):

   ```
   codex review --base <base> > "<scratchpad>/codex-review-<branch-slug>.md" 2> "<scratchpad>/codex-review-<branch-slug>.log"
   ```

   `<branch-slug>` is the branch name with `/` replaced by `-` (a slash would name a directory that does
   not exist, and the redirect fails before Codex starts). Stdout holds only the final review; stderr is the transcript, useful only if the run failed.
   For a merged MR, check out its last commit in a scratch worktree (`git worktree add`) and pass the
   MR's merge base as `--base`.
3. **Verify every finding** against the code before acting; Codex can be wrong. Fix it, or answer it
   with the evidence (a measurement, the line that disproves it). Re-run the affected gates.
4. **Post** to the MR with `glab mr note <MR>`: the codex-cli version and model (the transcript's
   header), each finding with its resolution, and the verdict. For a finding out of scope, file an
   issue and link it.
5. **If Codex fails** (auth, quota, crash): run the `code-reviewer` agent instead, post its review, and
   say in the MR note that a retroactive Codex review is owed.
