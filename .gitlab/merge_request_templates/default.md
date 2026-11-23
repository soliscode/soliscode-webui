## What

<!-- Summary of the change -->

Closes #<!-- issue number -->

## Checklist

- [ ] Acceptance criteria on the linked issue are satisfied
- [ ] Outside contributors: your signature row for the
      [CLA](https://gitlab.com/soliscode/soliscode-webui/-/blob/main/CLA.md) is in
      `CLA-SIGNATURES.md`
      ([CONTRIBUTING.md](https://gitlab.com/soliscode/soliscode-webui/-/blob/main/CONTRIBUTING.md#legal))
- [ ] Tests/measurements land with the change (doc 14 working rule)
- [ ] `mvn verify` and `pnpm build && pnpm test && pnpm lint && pnpm typecheck` green
- [ ] **Review** (`/codex-review`): the `code-reviewer` stand-in until it approves, then
      **Codex** on that head; both reviewers' findings are **posted as comments on this MR**;
      valid findings addressed, invalid ones triaged below. If Codex was unavailable, the
      retroactive review owed is recorded on the open retro tracking issue
- [ ] Significant design changes (if any) passed the **design gate before implementation
      began** (`/codex-design-review`: the stand-in, then Codex)
- [ ] ADR added/updated if this deviates from docs/design (doc 14 working rule)

## Review notes

<!-- Findings triage: applied / rejected-with-reason -->
