/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.soliscode.webui.metadata.ParamValues;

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

    /**
     * The type this claim arrives as, or empty when the session cannot supply it at all.
     *
     * @param claim the claim name, as a {@code principal} param's id names it
     * @return the claim's declared param type (e.g. {@code string}), or empty if it is not supplied
     */
    Optional<String> typeFor(String claim);

    /**
     * Every claim a session could supply, claim name → declared type.
     *
     * <p>The same answer as {@link #typeFor} enumerated rather than queried, which is what the
     * per-token extraction needs: it must walk the declared claims and pull each from the token,
     * rather than wait to be asked about one. Keeping both on this interface is what stops the
     * extractor from growing its own idea of which claims exist.
     *
     * @return every suppliable claim, subject claim included, mapped to its declared type
     */
    Map<String, String> declared();

    /**
     * Which declared claim is the session's SUBJECT.
     *
     * <p>Needed because the subject is the one claim whose value does not come from a claim of that
     * name: a JWT carries it as {@code sub}, and the configured name is what a `principal` param
     * refers to it BY, not where to read it from. A token for a deployment that calls its subject
     * claim `owner` has no `owner` claim in it at all. Conflating the two silently unsupplies the
     * subject, which would break every subject-named principal param that works today — the one
     * shape #197 was not about.
     *
     * @return the name the subject travels under ({@code webui.session.subject-claim})
     */
    String subjectClaim();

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
     * (`owner`, `userId`) says so, instead of having its document refused for a spelling.
     *
     * <p>#197 landed, and this stopped being the bean: {@link Configured} is, and it answers every
     * configured claim as well as the subject. This class stays because the degenerate case is worth
     * naming and worth testing against — {@code PrincipalParamGateTest} asserts the fail-closed
     * refusal against THIS rather than against a claim-aware stand-in, which is the only way to test
     * that an unrecognised claim is refused rather than guessed.
     */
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
         *
         * @param claim the name the subject travels under, supplied as {@code string}
         */
        public SubjectOnly(@Value("${webui.session.subject-claim:" + DEFAULT_SUBJECT_CLAIM + "}")
                final String claim) {
            this.subjectClaim = claim;
        }

        @Override
        public Optional<String> typeFor(final String claim) {
            return subjectClaim.equals(claim) ? Optional.of("string") : Optional.empty();
        }

        @Override
        public Map<String, String> declared() {
            return Map.of(subjectClaim, "string");
        }

        @Override
        public String subjectClaim() {
            return subjectClaim;
        }
    }

    /**
     * The claim model a deployment states: its subject claim, plus every claim it says its tokens
     * carry and the type each arrives as (#197).
     *
     * <p>This is what makes `desk` and `region` buildable, which ADR-0035 §6 documented as supported
     * before anything implemented it. The subject stays a BUILT-IN answer rather than an entry an
     * operator has to remember: configuring `desk` must not silently stop an existing `owner` param
     * publishing, and a deployment that configures nothing keeps exactly {@link SubjectOnly}'s
     * behaviour.
     *
     * <p>Two refusals happen at CONSTRUCTION, so a contradiction in one properties file is a startup
     * failure rather than a runtime surprise:
     *
     * <ul>
     *   <li><strong>A configured claim that collides with the subject claim.</strong> Preferring one
     *       silently would make the claim mean two things, and which one won would depend on map
     *       iteration — the vacuous-gate failure {@link SubjectOnly}'s javadoc was written about.</li>
     *   <li><strong>An unknown declared type.</strong> This answer is compared against a param's
     *       declared `type` at publish and used to accept the token's value at subscribe; a type
     *       neither side can coerce makes both comparisons meaningless. The vocabulary comes from
     *       {@link ParamValues#isKnownType} — the document validator's own set, asked rather than
     *       copied, because a copy drifts the first time the set gains a type.</li>
     * </ul>
     *
     * <p>Both refusals are safe on a boot path, which is where this runs: their inputs are two keys in
     * the same properties file, they are decided before any document is read, and the message names
     * the offending key. That is unlike the document-vs-config coupling, where a bundled document
     * declaring a claim the config omits also fails boot — a real hazard, documented at
     * {@code MetadataService.validateSourceParams}.
     */
    @Component
    final class Configured implements SessionClaims {

        private final Map<String, String> byClaim;

        private final String subject;

        Configured(final SessionProperties properties) {
            this.subject = properties.subjectClaim();
            final Map<String, String> types = new LinkedHashMap<>();
            types.put(properties.subjectClaim(), "string");
            for (final Map.Entry<String, String> entry : properties.claims().entrySet()) {
                final String claim = entry.getKey();
                final String type = entry.getValue();
                if (claim.equals(properties.subjectClaim())) {
                    throw new IllegalStateException("webui.session.claims." + claim
                            + " collides with webui.session.subject-claim: a claim cannot be both the"
                            + " subject and a configured claim. Rename one.");
                }
                if (!ParamValues.isKnownType(type)) {
                    throw new IllegalStateException("webui.session.claims." + claim
                            + " declares unknown type '" + type + "'. Known types: "
                            + new TreeSet<>(ParamValues.knownTypes()) + ".");
                }
                types.put(claim, type);
            }
            this.byClaim = Map.copyOf(types);
        }

        @Override
        public Optional<String> typeFor(final String claim) {
            return Optional.ofNullable(byClaim.get(claim));
        }

        @Override
        public Map<String, String> declared() {
            return byClaim;
        }

        @Override
        public String subjectClaim() {
            return subject;
        }
    }
}
