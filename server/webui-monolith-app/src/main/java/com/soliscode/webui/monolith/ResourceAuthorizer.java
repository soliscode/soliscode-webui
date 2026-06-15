package com.soliscode.webui.monolith;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Resource-level RBAC (doc 09 §Authorization): a subscribe is allowed only if the session's roles
 * intersect the resource's {@code requiredRoles} (empty ⇒ any authenticated user). The role set
 * comes from the access token's {@code realm_access.roles} (re-evaluated on every TOKEN_REFRESH).
 *
 * <p>MVP bridge: until the Metadata Service (doc 07, M3) supplies {@code requiredRoles} per
 * resource, they are read from configuration — {@code webui.rbac.tables.<tableRef>} as a
 * comma-separated role list. Unset ⇒ no required roles. The Metadata Service replaces this without
 * changing the enforcement points.
 */
@Component
public final class ResourceAuthorizer {

    private static volatile ResourceAuthorizer instance;

    private final Environment env;

    public ResourceAuthorizer(final Environment environment) {
        this.env = environment;
        instance = this;
    }

    /** The running authorizer, or null before startup (container-instantiated endpoints use this). */
    public static ResourceAuthorizer instance() {
        return instance;
    }

    /** The roles required to subscribe to {@code tableRef} (empty ⇒ any authenticated user). */
    public Set<String> requiredRoles(final String tableRef) {
        final String configured = env.getProperty("webui.rbac.tables." + tableRef, "");
        return Arrays.stream(configured.split(","))
                .map(String::trim)
                .filter(role -> !role.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** True iff {@code roles} satisfy {@code tableRef}'s requirement (intersection, or no requirement). */
    public boolean canSubscribe(final Set<String> roles, final String tableRef) {
        final Set<String> required = requiredRoles(tableRef);
        if (required.isEmpty()) {
            return true; // any authenticated user
        }
        return roles.stream().anyMatch(required::contains);
    }
}
