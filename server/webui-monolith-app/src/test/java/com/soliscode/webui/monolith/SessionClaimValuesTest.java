package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What counts as a session's claims CHANGING (#197).
 *
 * <p>This is the input to the claim-change sweep, so a comparison wrong in the permissive direction
 * drops nothing, leaves a subscription scoped by a value the session no longer has, and is invisible
 * in a green suite. Every case here therefore asserts a direction: what must be reported, and what
 * must not.
 */
final class SessionClaimValuesTest {

    private static SessionClaimValues values(final Object... pairs) {
        final Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return new SessionClaimValues(map);
    }

    @Test
    void anUnchangedSnapshotReportsNothing() {
        final SessionClaimValues before = values("desk", "EQ1", "subject", "u-1");
        final SessionClaimValues after = values("desk", "EQ1", "subject", "u-1");

        assertEquals(Set.of(), after.changedFrom(before),
                "an identical snapshot must drop nothing — otherwise every token refresh tears down "
                        + "every scoped subscription in the session");
    }

    @Test
    void aChangedValueIsReported() {
        assertEquals(Set.of("desk"), values("desk", "EQ2").changedFrom(values("desk", "EQ1")),
                "a desk move is the motivating case: the subscription is scoped by the OLD desk");
    }

    @Test
    void aWithdrawnClaimIsReported() {
        // The direction easiest to miss: iterating only the NEW snapshot would not see this at all,
        // and a live subscription would stay scoped by a value the session can no longer supply.
        assertEquals(Set.of("desk"), values("subject", "u-1")
                        .changedFrom(values("subject", "u-1", "desk", "EQ1")),
                "a claim the session no longer supplies must be reported");
    }

    @Test
    void aGainedClaimIsReported() {
        // Less urgent but still a change: a param that was refused can now be injected, and a client
        // that retries deserves the new answer rather than the cached refusal.
        assertEquals(Set.of("desk"), values("subject", "u-1", "desk", "EQ1")
                        .changedFrom(values("subject", "u-1")),
                "a newly supplied claim must be reported");
    }

    @Test
    void typeIsPartOfTheComparison() {
        // 7 and "7" are different scopes: one matches an int64 column, the other a string one. The
        // kind check means only one of them can be present for a given declaration, but the
        // comparison must not be the one that calls them equal.
        assertEquals(Set.of("book"), values("book", "7").changedFrom(values("book", 7L)),
                "a claim whose carrier changed must count as changed");
    }

    @Test
    void everythingIsReportedWhenComparedAgainstNone() {
        assertEquals(Set.of("subject", "desk"),
                values("subject", "u-1", "desk", "EQ1").changedFrom(SessionClaimValues.NONE),
                "NONE is the starting point for a diff, so every claim is a change from it");
    }

    @Test
    void extractionAdmitsOnlyScalarsOfTheDeclaredKind() {
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("desk", List.of("EQ1", "EQ2"));
        raw.put("book", 7L);
        raw.put("region", "EMEA");
        final Map<String, Object> refused = new LinkedHashMap<>();

        final SessionClaimValues extracted = SessionClaimValues.from(
                Map.of("desk", "string", "book", "int64", "region", "string"),
                raw::get, refused::put);

        assertNull(extracted.valueFor("desk"), "an array must not survive extraction");
        assertEquals(7L, extracted.valueFor("book"));
        assertEquals("EMEA", extracted.valueFor("region"));
        assertEquals(Set.of("desk"), refused.keySet(),
                "a present-but-unusable claim must be reported to the operator, because its only "
                        + "other symptom is a subscription refused for a reason only the client sees");
    }

    @Test
    void anAbsentClaimIsNotAnOperatorDiagnostic() {
        final Map<String, Object> refused = new LinkedHashMap<>();

        final SessionClaimValues extracted = SessionClaimValues.from(
                Map.of("desk", "string"), claim -> null, refused::put);

        assertNull(extracted.valueFor("desk"));
        assertEquals(Map.of(), refused,
                "a claim simply not in this token is normal — tokens differ by session — and warning "
                        + "on it would make the log useless for finding the case that is a defect");
    }
}
