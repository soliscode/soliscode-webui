---
name: codex-design-review
description: Run the design gate on a design change (docs/design edits, ADRs) before implementation — the design-reviewer stand-in until it is clear, then Codex, re-run only after substantive fixes. Use after reconnaissance and before coding a significant design change.
argument-hint: "[issue number or extra context]"
---

# Design review: the stand-in first, then Codex

The design gate, in two stages. Both reviewers work from one brief, the body of
`.claude/agents/design-reviewer.md`, so they hold one standard. Codex's usage window is the scarce
resource, so it reviews only a design the stand-in has already cleared.

Keep `-s read-only`; never add `--dangerously-bypass-approvals-and-sandbox` or another sandbox override.

1. **Write the design first**: the `docs/design/` edits (and an ADR for a hard-to-reverse decision),
   with each structural claim carrying the command that proves it (CLAUDE.md, "Before designing a
   change").
2. **Stage 1, the stand-in.** Run the `design-reviewer` agent (pass `effort: "high"`) with the tight
   first-round brief `/codex-review` describes (the acceptance criteria, the problem and the design in a
   few lines, the docs and code that matter, the risks, what is left out on purpose, and what is already
   established). Address each finding (verify it first) and run it again until its verdict is ALL CLEAR.
   Later rounds resume the same agent (SendMessage to its id) with `git diff <reviewed>..HEAD -- docs/`
   and what changed for each finding; a wording-only follow-up goes into the next round, or needs none.
3. **Stage 2, Codex**, on the stand-in's clear design, in the background (minutes; wait for the
   notification). Set aside editor-rewritten files first, as `/codex-review` step 1 says:

   ```
   codex exec -s read-only -o "<scratchpad>/codex-design-<branch-slug>-r<round>.md" \
     "You are the design reviewer described in .claude/agents/design-reviewer.md: its body, below the
      frontmatter, is your brief. Review the design change on this branch: git diff main...HEAD -- docs/
      plus uncommitted changes under docs/. Context: <issue number, what the change is for, and
      anything the previous round raised>." 2> "<scratchpad>/codex-design-<branch-slug>-r<round>.log" \
     < /dev/null
   ```

   `<branch-slug>` is the branch name with `/` replaced by `-`. `-o` writes Codex's final message, the
   review, to the named file. `< /dev/null` matters: without it `codex exec` waits on stdin forever.
4. **Address each Codex finding** in the docs (verify it first). Re-run Codex only when the fixes were
   substantive (a changed decision, contract or claim, not wording), and run the stand-in on them
   first, so every Codex round reviews a design the stand-in has cleared. A Codex Blocker on a
   stand-in-clear design means a claim was asserted rather than checked; look for it.
5. **Post** each round's verdict, findings and resolutions, from both reviewers, to the issue (or MR)
   with `glab`.
6. **If Codex fails** (auth, quota, crash), the stand-in's ALL CLEAR is the gate: proceed, say on the
   issue (or MR) that a Codex design review is owed, and record it on the open retro tracking issue
   (currently #308).
7. **A retroactive design check** (owed from step 6) skips Stage 1. Run step 3 from a scratch worktree
   at the MR's last commit (`git worktree add`): the design as merged, the same commit the code retro
   uses. Use `git diff <the MR's merge base>...HEAD -- docs/` in place of the branch diff, with no
   uncommitted changes. Point Codex at the current brief by its absolute path in the main checkout,
   since the worktree holds the brief as it was. A finding is fixed on a new branch, which goes
   through both stages.
