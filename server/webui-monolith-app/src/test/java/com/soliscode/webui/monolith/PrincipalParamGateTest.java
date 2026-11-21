/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.MetadataValidationException;
import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A `principal` param must name a claim the session can supply, as its declared type (ADR-0035 §7).
 *
 * <p>The failure this prevents is the one that never gets diagnosed: a `decimal` or `int64` principal
 * param publishes clean, reconciles clean, and then rejects every subscribe for every session — the
 * author never told, the user told something they cannot act on. Refusing the declaration is what turns
 * it into a message someone gets.
 *
 * <p>Written against a SUBSTITUTED capability as well as the real one, because that is the whole reason
 * the capability is injected rather than looked up: the rule has to be demonstrably a function of what
 * the session can answer, not a constant wearing an interface. With today's implementation the two are
 * indistinguishable — it answers `string` for everything — so a test that only used it would pass just
 * as well against a hardcoded `"string"`.
 */
final class PrincipalParamGateTest {

    /** The core view types, no pack: what a bundled document may use (ADR-0046 D5). */
    private static final ViewTypeCatalog SHIPPED = ViewTypeCatalog.CORE;

    /** The shipped capability at its default binding. */
    private static final SessionClaims SUBJECT_ONLY =
            new SessionClaims.SubjectOnly(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM);

    /**
     * A session model that knows two claims and their types.
     *
     * <p>Was a lambda stand-in for "what #197 will make real"; #197 made it real, so this is now the
     * shipped {@link SessionClaims.Configured} with two claims configured. Using the real thing is
     * the point — a stand-in could not have caught a gate that passes everything the stand-in
     * happens to answer.
     */
    private static final SessionClaims CLAIM_AWARE = new SessionClaims.Configured(
            new SessionProperties(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM,
                    Map.of("tenant", "int64", "desk", "string"), Map.of()));

    private static String doc(final String param) {
        return """
                {
                  "metadataVersion": "1.14",
                  "app": { "id": "gate-app", "version": "1.0.0" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "files", "type": "source", "source": "fs", "key": ["tenant", "desk"],
                    "columns": [ { "id": "tenant", "type": "int64" },
                                 { "id": "desk", "type": "string" } ],
                    "params": [ %s ]
                  } ]
                }
                """.formatted(param);
    }

    private static MetadataService service(final SessionClaims claims) {
        return new MetadataService("/metadata/dev-harness.json", claims, SHIPPED);
    }

    /**
     * The interim rule, with the capability that ships today: a non-string principal param is refused.
     *
     * <p>Not because int64 principal params are wrong in principle — #197's fix makes them right — but
     * because the session cannot supply one yet, so declaring it means every subscribe is rejected.
     */
    @Test
    void refusesAPrincipalParamTheSessionCannotSupplyAsDeclared() {
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> service(SUBJECT_ONLY).publishAndNotify(
                        doc("{ \"id\": \"tenant\", \"type\": \"int64\", \"provenance\": \"principal\" }")));

        assertTrue(refused.getMessage().contains("tenant"), "the param is named: " + refused.getMessage());
    }

    /** The one claim the shipped capability supplies: the subject, as a string. */
    @Test
    void acceptsThePrincipalParamTheSessionActuallySupplies() {
        assertDoesNotThrow(() -> service(SUBJECT_ONLY).publishAndNotify(
                doc("{ \"id\": \"subject\", \"column\": \"desk\", \"type\": \"string\","
                        + " \"provenance\": \"principal\" }")));
    }

    /**
     * ...and a string claim the session does NOT supply is refused by the SHIPPED capability.
     *
     * <p>This is the assertion that stops the gate being vacuous, and it is the one that was missing:
     * an earlier version answered "string" for every claim name, so it green-lit `desk` and the runtime
     * then scoped that param by user id against a column of desk names. The type matched, so a
     * type-only check saw nothing wrong — which is exactly the silent wrong-claim case (#197) this is
     * supposed to fail closed on. Tested against `SubjectOnly` and not the claim-aware stand-in
     * precisely because it is the shipped one whose permissiveness was the defect.
     */
    @Test
    void refusesAStringClaimTheShippedCapabilityDoesNotSupply() {
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> service(SUBJECT_ONLY).publishAndNotify(
                        doc("{ \"id\": \"desk\", \"column\": \"desk\", \"type\": \"string\","
                                + " \"provenance\": \"principal\" }")),
                "a matching TYPE is not enough — the session must supply that CLAIM");

        assertTrue(refused.getMessage().contains("desk"), refused.getMessage());
    }

    /**
     * The subject's claim NAME is a deployment's fact, not a guess.
     *
     * <p>A deployment whose principal param is genuinely the subject under another name says so,
     * rather than having its document refused for a spelling.
     */
    @Test
    void theSubjectClaimNameIsConfigurable() {
        assertDoesNotThrow(() -> service(new SessionClaims.SubjectOnly("owner")).publishAndNotify(
                doc("{ \"id\": \"owner\", \"column\": \"desk\", \"type\": \"string\","
                        + " \"provenance\": \"principal\" }")));
    }

    /**
     * The rule follows the CAPABILITY, not a constant — the property the injection exists for.
     *
     * <p>Given a session model that supplies `tenant` as an int64, the declaration refused above
     * becomes legal, with nothing else changed. That is what makes this a seam rather than a
     * hardcoded `"string"` with a promise attached, and it is the assertion that will still be
     * meaningful after #197 replaces the implementation.
     */
    @Test
    void theRuleFollowsWhatTheSessionCanAnswer() {
        assertDoesNotThrow(() -> service(CLAIM_AWARE).publishAndNotify(
                doc("{ \"id\": \"tenant\", \"type\": \"int64\", \"provenance\": \"principal\" }")),
                "a claim the session supplies as int64 makes an int64 principal param legal");

        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> service(CLAIM_AWARE).publishAndNotify(
                        doc("{ \"id\": \"tenant\", \"column\": \"desk\", \"type\": \"string\","
                                + " \"provenance\": \"principal\" }")),
                "...and the same claim declared as the wrong type is refused");
        assertTrue(refused.getMessage().contains("int64"), refused.getMessage());
    }

    /** A claim the session does not know at all is refused, not silently scoped by something else. */
    @Test
    void refusesAClaimTheSessionDoesNotKnow() {
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> service(CLAIM_AWARE).publishAndNotify(
                        doc("{ \"id\": \"region\", \"column\": \"desk\", \"type\": \"string\","
                                + " \"provenance\": \"principal\" }")));

        assertTrue(refused.getMessage().contains("region"), refused.getMessage());
    }

    /**
     * The STARTUP consumer, which is the one whose failure is not a publish error.
     *
     * <p>A bundled document is validated from a `@PostConstruct`, so a refusal there fails the Spring
     * context and the monolith does not boot. Pinned separately because the publish-path tests above do
     * NOT cover it: deleting the startup call site leaves every one of them green, which is precisely
     * the shape where a check that cannot fail looks like a check that passes.
     */
    @Test
    void publishBundledFailsFastOnAPrincipalParamTheSessionCannotSupply() {
        final MetadataService service = service(SUBJECT_ONLY);
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> new MetadataService("/metadata/bad-principal.json", SUBJECT_ONLY, SHIPPED)
                        .publishBundled(),
                "a bundled document with an unserveable principal param must not boot");
        // WHICH rule refused, not merely that something did. The fixture's only job is to be invalid in
        // this one way, and an assertion on the exception TYPE alone cannot tell that from a fixture
        // that became invalid for an unrelated reason -- which is exactly the doubt #220 had to settle
        // by hand before reformatting it.
        //
        // The phrase, not just the param name: `tenant` is this fixture's table key, its only column AND
        // its param, so `contains("tenant")` is satisfied by a missing-key-column refusal, by the
        // type-mismatch branch of this very rule, and by several others. This phrase is emitted at one
        // place (MetadataService's `supplied == null` branch) and so names the rule and the param both.
        assertTrue(refused.getMessage().contains("cannot supply a claim named 'tenant'"),
                refused.getMessage());
        assertDoesNotThrow(service::publishBundled, "...and a clean one still boots");
    }
}
