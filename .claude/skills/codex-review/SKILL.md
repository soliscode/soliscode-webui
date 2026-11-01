---
name: codex-review
description: Review the current branch against main (the project's MR review gate) in two stages — the code-reviewer stand-in until it approves, then Codex (re-run only after substantive fixes) — verify the findings, and post them with resolutions to the MR. Use before merging any MR, or for a retroactive Codex review of a merged one.
argument-hint: "<MR number> [base ref]"
---

# MR review: the stand-in first, then Codex

Codex's usage window is the scarce resource, so it is spent only on a branch that is already clean.
The stand-in clears the findings a first pass finds; Codex is the final gate, run once on the
stand-in's clear head, where it finds what the stand-in missed.

**Stage 1, the stand-in.** Run the `code-reviewer` agent (pass `effort: "high"`) on the committed branch.
Tell it: "Do NOT modify any file in the repo; probe only in a fresh scratchpad dir with its own
node_modules." Its first-round brief is tight, so it does not re-derive what the task already settled:

- the MR, the issue and its acceptance criteria;
- the cause and the fix, in a few lines;
- the files that matter and the risks to check hard;
- what the change leaves out on purpose, and why;
- which gates and tests are already green.

Verify each finding, fix or answer it, re-run the affected gates, and run it again until it returns
`APPROVE` with every finding fixed or answered (its verdicts are `APPROVE` and `CHANGES REQUESTED`).
**Later rounds resume the same agent** (SendMessage to its id) rather than launching a new one, which
would re-read the whole branch: point it at `git diff <reviewed>..HEAD` and say what changed for each
finding. A documentation-only follow-up (a wording fix, a comment, a stale paragraph it named) gets no
round of its own: it goes into the next round, or, if nothing else changed, needs none. Post each round
to the MR. For a retroactive review of a merged MR, skip this stage.

**Stage 2, Codex**, on the stand-in's clear head:

Codex runs through its CLI. The `codex mcp-server` MCP route was removed from codex-cli, so don't
configure it. Codex reads `AGENTS.md`, which points it at `CLAUDE.md`, `.claude/rules/` and
`.claude/review-discipline.md`, so it reviews to the same standard.

Never add `--dangerously-bypass-approvals-and-sandbox` or a sandbox override (`-s`, `-c sandbox_mode=`);
the review needs read-only access only. (For that reason the project settings do not pre-approve
`codex` commands: a wildcard rule would approve those flags too.)

1. **Commit everything first.** Codex reviews committed changes against the base (default `main`).
   It also reads the working tree, so set aside any file an editor or language server has rewritten
   (`git status`: `.classpath`, `.settings/`, `.factorypath`, `.idea/`; `server/webui-common/.classpath`
   is tracked): `git diff -- <files> > "<scratchpad>/editor-files.patch"`, `git checkout -- <files>`, and
   `git apply` the patch when the review is done.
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
5. **Re-run** only when the fixes were substantive (behaviour, not a test or a comment), and run the
   stand-in on those fixes first, so the next Codex round again starts clean.
6. **If Codex fails** (auth, quota, crash): the stand-in's clean `APPROVE` is the review. Merge on it,
   say in the MR note that a retroactive Codex review is owed, and record the MR on
   the open retro tracking issue (currently #308).
