/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The configured subject claim must actually reach the bean Spring builds.
 *
 * <p>Pinned with a real context rather than by constructing the class, because the failure this guards
 * is invisible to direct construction: a {@code @Component} with TWO constructors and no
 * {@code @Autowired} does not use the annotated one — Spring falls back to the no-arg default and the
 * {@code @Value} never binds. The class works perfectly in every unit test, the property silently does
 * nothing, and the escape hatch that exists so a deployment is not refused over a spelling is not
 * there at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "webui.session.subject-claim=owner",
    // A MAP, which is the half @Value cannot bind at all — so if SessionProperties ever stops being
    // bound, or the record's component is renamed out of step with the key, this is what notices.
    "webui.session.claims.desk=string",
    "webui.session.claims.book-id=int64"
})
final class SessionClaimsBindingTest {

    @Autowired
    private SessionClaims claims;

    @Test
    void theConfiguredSubjectClaimIsTheOneTheBeanAnswersFor() {
        assertTrue(claims.typeFor("owner").isPresent(),
                "the configured claim must be the one the session supplies");
        assertFalse(claims.typeFor("subject").isPresent(),
                "...and the default must no longer be, or the property did not bind");
    }

    @Test
    void configuredClaimsBindWithTheirDeclaredTypes() {
        assertEquals("string", claims.typeFor("desk").orElse(null),
                "a configured claim must be answered, or webui.session.claims bound to nothing");
        assertEquals("int64", claims.typeFor("book-id").orElse(null),
                "...with its OWN declared type, not a default of string — answering `string` for "
                        + "everything is the vacuous gate SubjectOnly's javadoc is about");
    }

    @Test
    void configuringAClaimDoesNotUnseatTheSubject() {
        // #197's regression risk: `desk` arriving must not stop an existing `owner` principal param
        // publishing. The subject is a built-in answer, not an entry an operator has to remember.
        assertTrue(claims.typeFor("owner").isPresent(),
                "the subject claim must survive alongside configured claims");
    }

    @Test
    void anUnconfiguredClaimIsStillRefused() {
        assertFalse(claims.typeFor("region").isPresent(),
                "a claim nobody configured must be EMPTY, so the publish gate refuses the document "
                        + "rather than guessing a type for it");
    }
}
