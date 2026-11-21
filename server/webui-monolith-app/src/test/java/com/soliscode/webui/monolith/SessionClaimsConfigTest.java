/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a contradictory claim configuration does: refuse to start, naming the key (#197).
 *
 * <p>Both refusals are on a boot path, which is normally the placement to avoid. They earn it: their
 * inputs are two keys in the same properties file, they are decided before any document is read, and
 * the message names the offending key. The alternative to each is a gate that looks enforced and is
 * not — the failure {@code SessionClaims.SubjectOnly}'s javadoc was written about.
 */
final class SessionClaimsConfigTest {

    private static SessionClaims.Configured claims(final String subject, final Map<String, String> map) {
        return new SessionClaims.Configured(new SessionProperties(subject, map, Map.of()));
    }

    @Test
    void noConfiguredClaimsIsExactlySubjectOnlyBehaviour() {
        final SessionClaims only = claims("subject", Map.of());
        assertEquals("string", only.typeFor("subject").orElse(null));
        assertFalse(only.typeFor("desk").isPresent(),
                "a deployment that configures nothing must behave exactly as it did before #197");
    }

    @Test
    void theSubjectAndConfiguredClaimsAreBothAnswered() {
        final SessionClaims both = claims("subject", Map.of("desk", "string", "region", "string"));
        assertTrue(both.typeFor("subject").isPresent(), "the subject stays built in");
        assertEquals("string", both.typeFor("desk").orElse(null));
        assertEquals("string", both.typeFor("region").orElse(null));
    }

    @Test
    void aClaimCollidingWithTheSubjectClaimRefusesToStart() {
        // Preferring one silently would make `desk` mean two things, and WHICH one won would depend on
        // map iteration order. A contradiction in one file is a startup failure.
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> claims("desk", Map.of("desk", "string")));
        assertTrue(e.getMessage().contains("webui.session.claims.desk"),
                "the message must name the offending key, got: " + e.getMessage());
        assertTrue(e.getMessage().contains("subject-claim"),
                "...and the key it collides with, got: " + e.getMessage());
    }

    @Test
    void anUnknownDeclaredTypeRefusesToStart() {
        // This answer is compared against a param's declared `type` at publish and used to accept the
        // token's value at subscribe. A type neither side can coerce makes both comparisons vacuous.
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> claims("subject", Map.of("desk", "varchar")));
        assertTrue(e.getMessage().contains("webui.session.claims.desk"),
                "the message must name the key, got: " + e.getMessage());
        assertTrue(e.getMessage().contains("varchar"),
                "...and the rejected type, got: " + e.getMessage());
        assertTrue(e.getMessage().contains("int64"),
                "...and what the options were, got: " + e.getMessage());
    }

    @Test
    void everyParamTypeIsAcceptableForAClaim() {
        // The vocabularies are compared against each other at publish, so they must be the SAME set.
        // If a type a param may declare were refused here, that param could never be `principal`.
        for (final String type : com.soliscode.webui.metadata.ParamValues.knownTypes()) {
            final SessionClaims ok = claims("subject", Map.of("c", type));
            assertEquals(type, ok.typeFor("c").orElse(null),
                    "a claim must be declarable as every type a param may declare: " + type);
        }
    }
}
