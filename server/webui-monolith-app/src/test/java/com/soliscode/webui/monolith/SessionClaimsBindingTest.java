package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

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
@TestPropertySource(properties = "webui.session.subject-claim=owner")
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
}
