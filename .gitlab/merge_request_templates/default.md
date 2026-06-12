## What

<!-- Summary of the change -->

Closes #<!-- issue number -->

## Checklist

- [ ] Acceptance criteria on the linked issue are satisfied
- [ ] Tests/measurements land with the change (doc 14 working rule)
- [ ] `mvn verify` and `pnpm build && pnpm test && pnpm lint && pnpm typecheck` green
- [ ] **Codex review** run over this MR's code changes (repo `soliscode/soliscode-webui`
      + linked issue name in the prompt); Codex's findings are **posted as comments on
      this MR**; valid findings addressed, invalid ones triaged below
- [ ] Significant design changes (if any) were **Codex-reviewed before implementation
      began** (review gates implementation, not the other way around)
- [ ] ADR added/updated if this deviates from docs/design (doc 14 working rule)

## Codex review notes

<!-- Findings triage: applied / rejected-with-reason -->
