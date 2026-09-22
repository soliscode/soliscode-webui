package com.soliscode.webui.monolith;

import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * What the session can supply for a named claim (ADR-0035 §7).
 *
 * <p>One question — *can the session supply this claim, and as what type* — because that is the single
 * thing a `principal` param's declaration has to be checked against, and the single place that changes
 * when a real claim model arrives. Both halves of the question matter: a capability answering only
 * "what type" would pass a `desk` param declared `string` and leave #197 exactly as it is, since the
 * subject is a perfectly good string. Asking which claim as well is what fails `desk` and `region`
 * closed.
 *
 * <p>Deliberately NOT the auth component. That validates tokens and yields a subject, a username and
 * roles — no claim namespace and no per-claim type, which is the very gap this exists to cover — and
 * injecting it would couple the metadata publish gate to OIDC configuration and put its
 * profile-misconfiguration failure upstream of metadata publishing. This has no dependencies, so it
 * raises no construction cycle and is substitutable in a test, which is what makes the seam verifiable
 * rather than merely present.
 */
public interface SessionClaims {

    /** The type this claim arrives as, or empty when the session cannot supply it at all. */
    Optional<String> typeFor(String claim);

    /**
     * The only implementation today: every claim resolves to the session SUBJECT, as a string.
     *
     * <p>That is not a design, it is #197 written down. {@code ScopeResolver} injects the subject for
     * every `principal` param whatever claim its id names, so of ADR-0035 §6's three examples only
     * `tenant_id` can work — and only where the tenant id happens to BE the subject. Until the session
     * can answer a claim by name, the honest reading of "can the session supply this claim" is "as the
     * subject, which is a string", and the check this backs therefore reduces to refusing a
     * `principal` param that is not a string. That is the interim #197 proposes: it stops the broken
     * case being declared, rather than letting it publish clean and render empty forever.
     *
     * <p>When #197 lands this is the one class that changes, and the rule above starts refusing `desk`
     * and `region` for the right reason instead of accepting them for the wrong one.
     */
    @Component
    final class SubjectOnly implements SessionClaims {

        @Override
        public Optional<String> typeFor(final String claim) {
            return Optional.of("string");
        }
    }
}
