/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import com.soliscode.webui.metadata.AppDefinition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Resource-level RBAC (doc 09): the session's roles must satisfy every gate over a table — the app's,
 * the table's own document declaration, and the deprecated config override (#203).
 */
class ResourceAuthorizerTest {

    /** A document with an app gate and two tables. */
    private static String doc(final String appRoles, final String pricesRoles) {
        return """
                { "metadataVersion": "1.0",
                  "app": { "id": "a", "version": "1"%s },
                  "tables": [ { "id": "prices"%s }, { "id": "open" } ] }
                """.formatted(
                appRoles == null ? "" : ", \"requiredRoles\": [" + appRoles + "]",
                pricesRoles == null ? "" : ", \"requiredRoles\": [" + pricesRoles + "]");
    }

    /**
     * An authorizer that has SEEN a document. The service is null because the test drives
     * {@code onActivated} itself — which is the production entry point, so nothing is bypassed; only
     * the {@code @PostConstruct} registration that would have called it is.
     */
    private static ResourceAuthorizer authorizer(final String configuredPricesRoles,
            final String appRoles, final String pricesRoles) {
        final MockEnvironment env = new MockEnvironment();
        if (configuredPricesRoles != null) {
            env.setProperty("webui.rbac.tables.prices", configuredPricesRoles);
        }
        final ResourceAuthorizer authz = new ResourceAuthorizer(env, null);
        authz.onActivated(new AppDefinition("a", "1", "etag", doc(appRoles, pricesRoles)));
        return authz;
    }

    /**
     * BEFORE any activation, everything is DENIED.
     *
     * <p>The alternative — an empty index, which admits everything — is a total fail-open that looks
     * exactly like a working gate, and the window is real: {@code MetadataService.publishBundled} does
     * not notify listeners, so a registration missed on bean ordering would never be retried and
     * nothing republishes in production. A wiring regression must be a loud deny, not a silent allow.
     */
    @Test
    void nothingIsAllowedBeforeTheFirstActivation() {
        final ResourceAuthorizer authz = new ResourceAuthorizer(new MockEnvironment(), null);
        assertFalse(authz.canSubscribe(Set.of("trader"), "prices"),
                "an un-indexed authorizer must deny, or a wiring bug is invisible");
        assertFalse(authz.canSubscribe(Set.of(), "open"));
    }

    @Test
    void noRequiredRolesAnywhereAllowsAnyAuthenticatedUser() {
        final ResourceAuthorizer authz = authorizer(null, null, null);
        assertTrue(authz.canSubscribe(Set.of(), "prices"));
        assertTrue(authz.canSubscribe(Set.of("anything"), "prices"));
    }

    @Test
    void theDocumentsRequiredRolesGateTheSubscribe() {
        final ResourceAuthorizer authz = authorizer(null, null, "\"trader\",\"admin\"");
        assertTrue(authz.canSubscribe(Set.of("trader"), "prices"), "any-of: one is enough");
        assertTrue(authz.canSubscribe(Set.of("admin", "viewer"), "prices"));
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"));
        assertFalse(authz.canSubscribe(Set.of(), "prices"));
        assertTrue(authz.canSubscribe(Set.of(), "open"), "...and gates nothing else");
    }

    /** The deprecated bridge still gates, so no deployment that set it is loosened on upgrade. */
    @Test
    void theConfigOverrideStillGatesOnItsOwn() {
        final ResourceAuthorizer authz = authorizer("trader", null, null);
        assertTrue(authz.canSubscribe(Set.of("trader"), "prices"));
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"));
    }

    /**
     * The composition is a CONJUNCTION of disjunctions, and this is the test that says so.
     *
     * <p>`requiredRoles` is ANY-OF, so combining two sources by UNION adds alternatives and LOOSENS
     * the gate — the mistake the design review caught here. With the document requiring `admin` and
     * config requiring `viewer`, a union would admit a viewer-only session to an admin-only table.
     * Both must be satisfied, so neither source can cancel the other.
     */
    @Test
    void bothSourcesMustBeSatisfiedAUnionWouldLoosenThis() {
        final ResourceAuthorizer authz = authorizer("viewer", null, "\"admin\"");
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"),
                "config must not cancel the document's requirement");
        assertFalse(authz.canSubscribe(Set.of("admin"), "prices"),
                "...nor the document cancel config's");
        assertTrue(authz.canSubscribe(Set.of("admin", "viewer"), "prices"), "both, and it passes");
    }

    /**
     * The APP's gate applies to every table, and it is a conjunct for the same reason.
     *
     * <p>A session failing the app gate receives a document with no `tables[]` at all, so SUBSCRIBE is
     * the only backstop — and folding the app's roles into each table's set by union would have let an
     * app-role-only session pass every table gate, which is the same inversion one column over.
     */
    @Test
    void theAppsGateAppliesToEveryTable() {
        final ResourceAuthorizer authz = authorizer(null, "\"tenant-a\"", "\"admin\"");
        assertFalse(authz.canSubscribe(Set.of("admin"), "prices"), "the app gate still applies");
        assertFalse(authz.canSubscribe(Set.of("tenant-a"), "prices"), "and so does the table's");
        assertTrue(authz.canSubscribe(Set.of("tenant-a", "admin"), "prices"));
        assertFalse(authz.canSubscribe(Set.of("admin"), "open"),
                "an ungated table is still behind the app's gate");
        assertTrue(authz.canSubscribe(Set.of("tenant-a"), "open"));
    }

    /**
     * A republish that drops a table from the document keeps its requirement.
     *
     * <p>The served SOURCE set is frozen at boot — `ServedSourceTables` says so — so a table removed
     * from the document can still be subscribed. Forgetting its requirement would open it, which is a
     * loosening nobody asked for; a table still PRESENT with an empty `requiredRoles` is a deliberate
     * loosening and does take effect.
     */
    @Test
    void aTableDroppedFromTheDocumentKeepsItsRequirement() {
        final MockEnvironment env = new MockEnvironment();
        final ResourceAuthorizer authz = new ResourceAuthorizer(env, null);
        authz.onActivated(new AppDefinition("a", "1", "e1", doc(null, "\"admin\"")));
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"));

        authz.onActivated(new AppDefinition("a", "2", "e2",
                "{ \"app\": { \"id\": \"a\" }, \"tables\": [ { \"id\": \"open\" } ] }"));
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"),
                "absent from the document is not the same as declared open");

        authz.onActivated(new AppDefinition("a", "3", "e3", doc(null, null)));
        assertTrue(authz.canSubscribe(Set.of("viewer"), "prices"),
                "...but present with an empty requiredRoles is a deliberate loosening");
    }

    /** A malformed activation keeps the PREVIOUS policy: clearing it is the open direction. */
    @Test
    void aMalformedActivationKeepsThePreviousPolicy() {
        final ResourceAuthorizer authz = authorizer(null, null, "\"admin\"");
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"));
        authz.onActivated(new AppDefinition("a", "2", "e2", "{ not json"));
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"),
                "a parse failure must not open the gate");
        assertTrue(authz.canSubscribe(Set.of("admin"), "prices"), "...and must not close it either");
    }

    @Test
    void requiredRolesParseTrimsBlanksAndWhitespace() {
        final ResourceAuthorizer authz = authorizer(" trader , admin ,,", null, null);
        assertEquals(Set.of("trader", "admin"), authz.requiredRoles("prices"));
        assertEquals(Set.of(), authz.requiredRoles("unconfigured-table"));
    }

    /** A contract that reads {@code inputs} and nothing else — what a virtual table's gate sees. */
    private static VirtualScopeContract.Table reading(final String... inputs) {
        return new VirtualScopeContract.Table(List.of(), Set.of(), Set.of(), Set.of(inputs));
    }

    /**
     * A virtual table's INPUTS are gated too (#203) — the laundering case.
     *
     * <p>A virtual table's own `requiredRoles` is its door; its rows come from its inputs. So a
     * virtual table that declares none, over a gated source, would hand out exactly the data the
     * source's gate exists to withhold — and an author creates that by forgetting one line.
     *
     * <p>Over {@code inputs}, not `reached()`: `reached` is derived from params, so a virtual table
     * that declares none has an empty one — which is `memory-by-process` in demo-system, the
     * motivating example, so a check over `reached` would have been vacuous for the very case it
     * closes.
     */
    @Test
    void aVirtualTablesInputsAreGatedEvenWhenItsOwnGateIsEmpty() {
        final ResourceAuthorizer authz = authorizer(null, null, "\"admin\"");
        // `derived` declares nothing of its own; it reads the gated `prices`.
        final VirtualScopeContract.Table derived = reading("prices");

        assertFalse(authz.canRead(Set.of("viewer"), "derived", derived),
                "a virtual table with no gate of its own must not launder a gated input");
        assertTrue(authz.canRead(Set.of("admin"), "derived", derived));
        // A physical table reads nothing, so this costs it nothing.
        assertTrue(authz.canRead(Set.of("viewer"), "open", reading()));
        assertTrue(authz.canRead(Set.of("viewer"), "open", null), "no contract, nothing to check");
    }

    /**
     * Both halves of {@code canRead} are live: the named table's OWN gate still refuses.
     *
     * <p>Without this the inputs conjunct could be the whole method — the composite would read
     * `inputs` and forget the door it was built to extend, and every other test here goes on passing
     * because they ask about tables that read nothing.
     */
    @Test
    void theNamedTablesOwnGateIsHalfOfCanRead() {
        final ResourceAuthorizer authz = authorizer(null, null, "\"admin\"");

        assertFalse(authz.canRead(Set.of("viewer"), "prices", reading()),
                "the table's own requiredRoles still refuses it, contract or no contract");
        assertTrue(authz.canRead(Set.of("admin"), "prices", reading()));
    }

    /**
     * An INTERMEDIATE virtual table's requirement is live too — the defect one layer up.
     *
     * <p>`physicalSourceClosure` expands a virtual input into its sources and drops the input itself
     * (pinned by {@code VirtualTableSpecParserTest}), so a gate over the closure would leave a
     * `requiredRoles` on an intermediate gating NOTHING: `top` over gated `mid` over open `src` would
     * serve `mid`'s rows to a role-less session. That is #203's own defect — a declaration its author
     * believes gates something — surviving a layer up, and the schema permits exactly it.
     */
    @Test
    void anIntermediateVirtualTablesRequirementIsGatedToo() {
        final MockEnvironment env = new MockEnvironment();
        final ResourceAuthorizer authz = new ResourceAuthorizer(env, null);
        authz.onActivated(new AppDefinition("a", "1", "e1", """
                { "app": { "id": "a" },
                  "tables": [ { "id": "src" },
                              { "id": "mid", "type": "virtual", "requiredRoles": ["admin"] },
                              { "id": "top", "type": "virtual" } ] }
                """));
        // What `top` READS: the intermediate AND, through it, the open source. Its physical closure
        // would be {src} alone, which is what made the requirement on `mid` inert.
        final VirtualScopeContract.Table top = reading("mid", "src");

        assertFalse(authz.canRead(Set.of("viewer"), "top", top),
                "an intermediate's gate must not be bypassable by subscribing the table above it");
        assertTrue(authz.canRead(Set.of("admin"), "top", top));
        assertTrue(authz.canRead(Set.of("viewer"), "src", reading()), "the source itself is open");
    }

    /**
     * A SECOND app id denies everything rather than merging two policies.
     *
     * <p>The index is global while {@code MetadataRepository} keeps an active version per app id. A
     * merge cannot be made safe: the first app's tables are still subscribable (the served source set
     * is frozen at boot), so an empty {@code requiredRoles} in the intruder's document would CLEAR a
     * gate still being enforced, and its app-level gate replaces the first one wholesale. Both are
     * loosenings — which is the direction that must never happen by accident.
     *
     * <p>The remembered app is the one this deployment SERVES, not the intruder: a repeat of the
     * intruder stays denied, and an activation of the right app recovers the real policy. Without
     * that, two republishes would get where one could not.
     */
    @Test
    void aSecondAppIdDeniesEverythingRatherThanMergingTwoPolicies() {
        final ResourceAuthorizer authz = new ResourceAuthorizer(new MockEnvironment(), null);
        authz.onActivated(new AppDefinition("a", "1", "e1", doc(null, "\"admin\"")));
        assertTrue(authz.canSubscribe(Set.of("admin"), "prices"), "app `a` is indexed");

        // `b` declares the SAME table id with no roles at all — the loosening a merge would apply.
        authz.onActivated(new AppDefinition("b", "1", "e1", doc(null, null)));
        assertFalse(authz.canSubscribe(Set.of("admin"), "prices"),
                "a foreign document must not clear a gate this deployment is enforcing");
        assertFalse(authz.canSubscribe(Set.of("admin"), "open"),
                "...and the refusal is total, not per-table: nothing is indexed any more");

        authz.onActivated(new AppDefinition("b", "2", "e2", doc(null, null)));
        assertFalse(authz.canSubscribe(Set.of("admin"), "prices"),
                "a REPEAT of the intruder stays denied — the remembered app is the one served");

        authz.onActivated(new AppDefinition("a", "3", "e3", doc(null, "\"admin\"")));
        assertTrue(authz.canSubscribe(Set.of("admin"), "prices"), "and the right app recovers");
        assertFalse(authz.canSubscribe(Set.of("viewer"), "prices"), "...with its gate intact");
    }
}
