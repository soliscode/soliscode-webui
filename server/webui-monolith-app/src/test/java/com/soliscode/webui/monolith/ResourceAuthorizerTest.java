package com.soliscode.webui.monolith;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Resource-level RBAC rule (doc 09): intersection of session roles with the table's requiredRoles. */
class ResourceAuthorizerTest {

    private static ResourceAuthorizer authorizer(final String pricesRoles) {
        final MockEnvironment env = new MockEnvironment();
        if (pricesRoles != null) {
            env.setProperty("webui.rbac.tables.prices", pricesRoles);
        }
        return new ResourceAuthorizer(env);
    }

    @Test
    void noRequiredRolesAllowsAnyAuthenticatedUser() {
        final ResourceAuthorizer authz = authorizer(null);
        assertTrue(authz.canSubscribe(Set.of(), "prices"));
        assertTrue(authz.canSubscribe(Set.of("anything"), "prices"));
    }

    @Test
    void anIntersectingRoleIsAllowed() {
        final ResourceAuthorizer authz = authorizer("trader,admin");
        assertTrue(authz.canSubscribe(Set.of("trader"), "prices"));
        assertTrue(authz.canSubscribe(Set.of("admin", "viewer"), "prices"));
    }

    @Test
    void aDisjointRoleSetIsDenied() {
        final ResourceAuthorizer authz = authorizer("trader");
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"));
        assertFalse(authz.canSubscribe(Set.of(), "prices"));
    }

    @Test
    void requiredRolesParseTrimsBlanksAndWhitespace() {
        final ResourceAuthorizer authz = authorizer(" trader , admin ,,");
        assertEquals(Set.of("trader", "admin"), authz.requiredRoles("prices"));
        assertEquals(Set.of(), authz.requiredRoles("unconfigured-table"));
    }
}
