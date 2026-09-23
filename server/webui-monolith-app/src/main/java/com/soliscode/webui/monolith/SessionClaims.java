package com.soliscode.webui.monolith;

import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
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
     * The only implementation today: the session supplies exactly ONE claim — its subject — as a
     * string, and nothing else at all.
     *
     * <p>That is not a design, it is #197 written down. {@code ScopeResolver} injects the subject for
     * every `principal` param whatever claim its id names, so of ADR-0035 §6's three examples only
     * `tenant_id` can work, and only where the tenant id happens to BE the subject.
     *
     * <p><strong>Answering "string" for every claim name would make this gate vacuous</strong>, which
     * an earlier version did: it green-lit {@code {"id": "desk", "provenance": "principal"}} and the
     * runtime then scoped that param by user id against a column of desk names — precisely the silent
     * wrong-claim case the check exists to fail closed on. So an unrecognised claim is answered with
     * EMPTY, and the declaration is refused. Refusing is the fail-closed direction and the only one
     * that tells the author anything: the alternative is a panel that renders empty forever with
     * nothing logged.
     *
     * <p>Which name the subject travels under is a deployment's own fact, so it is configurable rather
     * than guessed — a deployment whose principal param is genuinely the subject under another name
     * (`owner`, `userId`) says so, instead of having its document refused for a spelling. When #197
     * lands this is the one class that changes, and every other claim starts being answered properly
     * rather than refused.
     */
    @Component
    final class SubjectOnly implements SessionClaims {

        /** The claim the session's subject travels under; every other claim is unsupplied. */
        public static final String DEFAULT_SUBJECT_CLAIM = "subject";

        private final String subjectClaim;

        /**
         * The ONLY constructor, deliberately.
         *
         * <p>A convenience no-arg one was added beside this and had to be removed: a
         * {@code @Component} with two constructors and no {@code @Autowired} does not use the
         * annotated one — Spring falls back to the default, so {@code webui.session.subject-claim}
         * bound to nothing and the escape hatch that exists so a deployment is not refused over a
         * spelling was silently absent. Every unit test passed, because they all constructed the
         * class directly. Callers that want the default pass {@link #DEFAULT_SUBJECT_CLAIM}.
         */
        public SubjectOnly(@Value("${webui.session.subject-claim:" + DEFAULT_SUBJECT_CLAIM + "}")
                final String claim) {
            this.subjectClaim = claim;
        }

        @Override
        public Optional<String> typeFor(final String claim) {
            return subjectClaim.equals(claim) ? Optional.of("string") : Optional.empty();
        }
    }
}
