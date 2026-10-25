---
name: codex-design-review
description: Run the Codex design-gate review of a design change (docs/design edits, ADRs) before implementation, and iterate until it is clear. Use after reconnaissance and before coding a significant design change.
argument-hint: "[issue number or extra context]"
---

# Codex design review

The design gate, run through the Codex CLI in a read-only sandbox. Its brief is the body of
`.claude/agents/design-reviewer.md`, so Codex and the fallback agent hold one standard.

Keep `-s read-only`; never add `--dangerously-bypass-approvals-and-sandbox` or another sandbox override.

1. **Write the design first**: the `docs/design/` edits (and an ADR for a hard-to-reverse decision),
   with each structural claim carrying the command that proves it (CLAUDE.md, "Before designing a
   change").
2. **Run it in the background** (minutes; wait for the notification):

   ```
   codex exec -s read-only -o "<scratchpad>/codex-design-<branch-slug>-r<round>.md" \
     "You are the design reviewer described in .claude/agents/design-reviewer.md: its body, below the
      frontmatter, is your brief. Review the design change on this branch: git diff main...HEAD -- docs/
      plus uncommitted changes under docs/. Context: <issue number, what the change is for, and
      anything the previous round raised>." 2> "<scratchpad>/codex-design-<branch-slug>-r<round>.log"
   ```

   `<branch-slug>` is the branch name with `/` replaced by `-`. `-o` writes Codex's final message, the review, to the named file.
3. **Address each finding** in the docs (verify it first), then run the next round until the verdict is
   ALL CLEAR. Round 1 returning Blockers means the design wasn't ready; look for the claim that was
   asserted rather than checked.
4. **Post** each round's verdict, findings and resolutions to the issue (or MR) with `glab`.
5. **If Codex fails**, use the `design-reviewer` agent for the round and note that a Codex review is
   owed.
