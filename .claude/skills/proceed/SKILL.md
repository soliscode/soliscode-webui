---
name: proceed
description: Take a GitLab issue from open to merged and closed — branch, reconnaissance, design gate, implement, gates, MR, review, merge, close, report. Use when the user says "proceed with #N" or asks to start or do an issue.
argument-hint: "<issue number>"
---

# Proceed with issue #$ARGUMENTS

The project's standard loop for one issue. `CLAUDE.md` holds the conventions; this is the order.

1. **Read the issue**: `glab issue view <N> --comments`. Note its acceptance criteria and any linked
   issues, ADRs or MRs.
2. **Branch** before the first edit: `git checkout main && git pull --ff-only`, then
   `git checkout -b feat/<milestone>-<N>-<slug>` (current milestone: `m8`, e.g. `feat/m8.292-template-repo-id`).
3. **Establish the facts** (CLAUDE.md, "Before designing a change"). For a bug, reproduce it first and
   keep the reproduction; an issue's premise or suggested fix can be wrong.
4. **Design gate**, if the change is a significant design change (new contract, protocol shape,
   security or data model, cross-cutting pattern): update `docs/design/` (ADR if hard to reverse),
   then run `/codex-design-review`: the stand-in until it is clear, then Codex.
5. **Implement** in reviewable commits titled `M8.<N> (<k>/n): <summary>` with the `Co-Authored-By:`
   trailer. For every claim the change rests on, make the mutation that should break it and confirm
   a test goes red.
6. **Gates**: run `/gates` for what changed. All must be green.
7. **MR**: push, then `glab mr create` titled `M8.<N>: <summary>`, description starting `Closes #<N>.`,
   stating the defect, the fix, what was measured, the verification and the mutations, and ending with
   the Claude Code attribution line.
8. **Review**: `/codex-review <MR>`: the `code-reviewer` stand-in until it approves with every finding
   resolved, then Codex. Verify each finding against the code, fix or answer it, re-run the affected
   gates, commit and push the fixes, and post the findings and resolutions to the MR. Re-run Codex
   only when its fixes were substantive, after the stand-in has checked them.
9. **Merge** the reviewed commit. With `git status` clean and everything pushed, run
   `glab mr merge <MR> --yes --auto-merge=false --sha $(git rev-parse HEAD)` and confirm
   `glab mr view <MR>` shows `state: merged` (otherwise glab only schedules the merge while a
   pipeline runs). Then `git checkout main && git pull --ff-only`, comment the MR and a one-paragraph
   summary on the issue, and close it (`glab issue close <N>`). File follow-up issues for anything
   found but out of scope.
10. **Memory**: record only lessons that are non-obvious and reusable, in the relevant topic file
    (not a per-issue record; GitLab holds that).
11. **Report** to the user, outcome first: what shipped, what running found that review could not,
    the review outcome, the verification, and next options — every issue or MR number with a short
    title beside it — and, in one line, whether to clear the context (CLAUDE.md, "Context").
