/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.metadata.ParamValues;

/**
 * What THIS session can supply for each declared claim, and what counts as that changing (#197).
 *
 * <p>{@link SessionClaims} answers the deployment-wide question — which claims exist and as what
 * type — and is read by the metadata publish gate. This answers the per-session one, read by
 * {@code ScopeResolver} when it injects a `principal` param. The two are deliberately separate: a
 * claim a deployment DECLARES may be missing from a particular token, and those are different
 * failures with different audiences (a refused document versus a refused subscription).
 *
 * <p><strong>Every value here is a scalar of its declared kind.</strong> That invariant is
 * established once, in {@link #from}, and it is the reason the injection site needs no type
 * defending of its own: a claim that arrived as an array, an object, or a scalar of the wrong kind is
 * ABSENT here rather than present-and-wrong. Absent then reaches an existing refusal that names the
 * param and its type. Present-and-wrong would reach {@code coerce}, whose {@code default} branch
 * stringifies anything — which is the #197 defect reintroduced one layer up.
 */
record SessionClaimValues(Map<String, Object> byClaim) {

    /** A session with no claims at all — the DENY path, and the starting point for a diff. */
    static final SessionClaimValues NONE = new SessionClaimValues(Map.of());

    SessionClaimValues {
        byClaim = Map.copyOf(byClaim);
    }

    /**
     * Extract the declared claims from one token's raw values.
     *
     * <p>{@code lookup} returns whatever the token carried for a claim name, as a plain object: a
     * {@code String}, a boxed number, a {@code Boolean}, a {@code List} for a JSON array, a
     * {@code Map} for a JSON object, or null when the token omits it. Only the first three can
     * survive, and only against a matching declared type.
     *
     * <p>{@code refused} is called for a claim the token carried but this cannot use — a diagnostic
     * the OPERATOR needs, because the alternative is a document that publishes clean and a
     * subscription that refuses forever with the reason visible only to the client.
     *
     * @param declaredTypes claim name → declared type, from {@link SessionClaims#declared()}
     * @param lookup        the token's raw value for a claim name, or null
     * @param refused       called with (claim, rawValue) for a present-but-unusable claim
     */
    static SessionClaimValues from(final Map<String, String> declaredTypes,
            final Function<String, @Nullable Object> lookup, final BiConsumer<String, Object> refused) {
        final Map<String, Object> usable = new LinkedHashMap<>();
        for (final Map.Entry<String, String> declared : declaredTypes.entrySet()) {
            final String claim = declared.getKey();
            final Object raw = lookup.apply(claim);
            if (raw == null) {
                continue; // simply not in this token; not a diagnostic, tokens differ by session
            }
            final Object canonical = ParamValues.scalarClaimValue(declared.getValue(), raw);
            if (canonical != null) {
                // CANONICAL, not the token's carrier. Two reasons, and the second is the one that
                // bites: the injection site coerces anyway so this costs nothing there, and the
                // claim-change diff compares these — a token re-presenting the same logical value in
                // a different spelling (42 vs 42.0 for a float64, 1.50 vs 1.5 for a decimal) must not
                // read as a change, or every refresh drops every subscription the claim scoped.
                usable.put(claim, canonical);
            } else {
                refused.accept(claim, raw);
            }
        }
        return new SessionClaimValues(usable);
    }

    /** This session's value for {@code claim}, or null when it cannot supply one. */
    @Nullable Object valueFor(final String claim) {
        return byClaim.get(claim);
    }

    /**
     * Which claims differ between {@code previous} and this — the set a claim-change sweep acts on.
     *
     * <p>Absent and present are different, in both directions: a claim gained means a param that
     * refused can now be injected, and a claim WITHDRAWN means a live subscription is scoped by a
     * value this session can no longer supply. Both are a change.
     *
     * <p>Compared on the CANONICAL values {@link #from} stored, not on the token's carriers. That is
     * the whole reason {@code from} coerces: {@code coerce} canonicalises — a decimal through
     * {@code stripTrailingZeros}, a numeric string to a long — so an issuer that re-spells a claim
     * across refreshes ({@code 1.50} then {@code 1.5}, {@code "4821"} then {@code 4821}) produces one
     * value here and no change. Diffing carriers instead would drop every subscription the claim
     * scoped on every refresh: loud, frequent, and wrong. A comparison wrong in the other direction
     * drops nothing and is invisible in a green suite, which is why the cases below assert both.
     */
    Set<String> changedFrom(final SessionClaimValues previous) {
        final Set<String> moved = new LinkedHashSet<>();
        for (final Map.Entry<String, Object> entry : byClaim.entrySet()) {
            if (!Objects.equals(previous.byClaim.get(entry.getKey()), entry.getValue())) {
                moved.add(entry.getKey());
            }
        }
        for (final String gone : previous.byClaim.keySet()) {
            if (!byClaim.containsKey(gone)) {
                moved.add(gone); // withdrawn: a live sub may be scoped by a value we no longer have
            }
        }
        return moved;
    }
}
