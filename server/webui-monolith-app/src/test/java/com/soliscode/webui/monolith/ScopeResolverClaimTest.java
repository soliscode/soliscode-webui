/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.generated.v1.FieldValue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A `principal` param is injected with the claim its id NAMES (#197).
 *
 * <p>Separate from {@code ScopeResolutionTest} because that file's helper supplies one value for
 * every principal param — which is what the resolver did for all of them before #197, and is exactly
 * why 36 passing tests could not see the defect. The distinguishing case needs two principal params
 * at once.
 */
final class ScopeResolverClaimTest {

    private static ScopeParam principalParam(final String id, final String type) {
        return new ScopeParam(id, id, type, false, ScopeParam.PROVENANCE_PRINCIPAL,
                List.of(), null, null);
    }

    private static SessionClaimValues supplying(final Object... pairs) {
        final Map<String, Object> byClaim = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            byClaim.put((String) pairs[i], pairs[i + 1]);
        }
        return new SessionClaimValues(byClaim);
    }

    private static ScopeResolver.ScopeResult resolve(final List<ScopeParam> declared,
            final SessionClaimValues claims, final List<String> refusals) {
        return ScopeResolver.resolveScope(Map.<String, FieldValue>of(), declared, claims,
                (param, reason) -> refusals.add(param + ": " + reason), 0);
    }

    /**
     * THE case. Two `principal` params on one table receive two DIFFERENT values.
     *
     * <p>The issue's own "shortest demonstration": before #197 both received the session subject, so
     * this one assertion pins that the value is a function of the param's id rather than of the
     * session alone — without needing any particular claim configured, and without asserting a
     * symptom like "the panel is empty".
     */
    @Test
    void twoPrincipalParamsReceiveTheirOwnClaims() {
        final ScopeResolver.ScopeResult result = resolve(
                List.of(principalParam("tenant", "string"), principalParam("desk", "string")),
                supplying("subject", "u-1", "tenant", "acme", "desk", "EQ1"),
                new ArrayList<>());

        assertNull(result.rejection(), "both claims are supplied, so nothing is refused");
        assertEquals("acme", result.scope().get("tenant"));
        assertEquals("EQ1", result.scope().get("desk"),
                "the desk param must get the DESK, not the subject — this is #197");
    }

    /** A param naming the subject claim still gets the subject: the shape that already worked. */
    @Test
    void aSubjectNamedParamStillGetsTheSubject() {
        final ScopeResolver.ScopeResult result = resolve(
                List.of(principalParam(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM, "string")),
                supplying(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM, "u-1"),
                new ArrayList<>());

        assertNull(result.rejection());
        assertEquals("u-1", result.scope().get(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM),
                "#197 must not break the one principal-param shape that worked before it");
    }

    /**
     * A claim this session cannot supply is a REFUSAL, not an omission.
     *
     * <p>Omitting would drop the entitlement dimension out of the scope, after which no membership
     * predicate is built for that column and one principal's rows reach another. The refusal is the
     * fail-open direction's opposite, and it is the behaviour that already existed — what #197 adds
     * is that it now fires for the right reason.
     */
    @Test
    void aClaimTheSessionCannotSupplyIsRefused() {
        final List<String> refusals = new ArrayList<>();
        final ScopeResolver.ScopeResult result = resolve(
                List.of(principalParam("desk", "string")),
                supplying("subject", "u-1"), refusals);

        assertNotNull(result.rejection());
        assertTrue(result.sessionFault(), "the client did not send a bad param; the session lacks one");
        assertNull(result.scope(), "the scope must not exist at all rather than exist unscoped");
        assertTrue(result.rejection().message().contains("desk"), result.rejection().message());
    }

    /**
     * The operator gets a server-side diagnostic, and the two causes are distinguished.
     *
     * <p>Without this the only trace of a `webui.session.claims` that disagrees with the IdP is a
     * rejection message in a browser. The author sees an empty panel; the operator who can fix it
     * sees nothing. "No value for that claim" and "the value is not a T" have different fixes.
     */
    @Test
    void theOperatorIsToldWhichClaimFailedAndWhy() {
        final List<String> absent = new ArrayList<>();
        resolve(List.of(principalParam("desk", "string")), supplying("subject", "u-1"), absent);
        assertEquals(List.of("desk: this session supplies no value for that claim"), absent);

        final List<String> wrongType = new ArrayList<>();
        resolve(List.of(principalParam("book", "int64")),
                supplying("subject", "u-1", "book", "not-a-number"), wrongType);
        assertEquals(List.of("book: the claim's value is not a int64"), wrongType,
                "a claim that IS supplied but will not coerce must read differently from an absent one");
    }

    /** The injected claim is coerced to the param's declared type, as every other value is. */
    @Test
    void anInjectedClaimIsCoercedToTheDeclaredType() {
        final ScopeResolver.ScopeResult result = resolve(
                List.of(principalParam("book", "int64")),
                supplying("book", 4821L), new ArrayList<>());

        assertNull(result.rejection());
        assertEquals(4821L, result.scope().getLong("book"), "typed, not a stringified claim");
    }

    /** A claim outside the declaration's own `values` is refused, and the operator is told. */
    @Test
    void anInjectedClaimOutsideTheDeclaredValuesIsRefused() {
        final ScopeParam desk = new ScopeParam("desk", "desk", "string", false,
                ScopeParam.PROVENANCE_PRINCIPAL, List.of("emea", "apac"), null, null);
        final List<String> refusals = new ArrayList<>();

        final ScopeResolver.ScopeResult result =
                resolve(List.of(desk), supplying("desk", "not-a-desk"), refusals);

        assertNotNull(result.rejection(), "a declaration that constrains must constrain the claim too");
        assertEquals(List.of("desk: the claim's value is not one this table's values/pattern permits"),
                refusals);
    }

    /** A client may not supply a `principal` param, whichever claim it names. */
    @Test
    void aClientSuppliedPrincipalParamIsStillRejected() {
        final ScopeResolver.ScopeResult result = ScopeResolver.resolveScope(
                Map.of("desk", FieldValue.newBuilder().setStringValue("EQ9").build()),
                List.of(principalParam("desk", "string")),
                supplying("desk", "EQ1"), (param, reason) -> { }, 0);

        assertNotNull(result.rejection(), "a caller must not choose its own entitlement");
        assertTrue(result.rejection().message().contains("desk"), result.rejection().message());
    }
}
