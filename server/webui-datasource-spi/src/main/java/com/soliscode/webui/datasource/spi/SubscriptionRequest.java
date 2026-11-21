/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Objects;
import java.util.Optional;

import com.soliscode.webui.common.field.FieldMap;

/**
 * What a subscription asks of a source (ADR-0035 §1): the {@code params} that say <em>which data
 * exists</em>, plus a {@code filter} and {@code maxRows} that narrow data which already does.
 *
 * <p><strong>The two are different in kind, and a plugin must treat them differently.</strong>
 *
 * <table>
 *   <caption>params versus filter</caption>
 *   <tr><th></th><th>{@code params}</th><th>{@code filter}</th></tr>
 *   <tr><td>answers</td><td>which data exists</td><td>which of it to show</td></tr>
 *   <tr><td>must honour</td><td><b>yes, always</b></td><td>no — the view engine re-applies it</td></tr>
 *   <tr><td>ignoring it</td><td>has no correct fallback</td><td>is correct, only slower</td></tr>
 * </table>
 *
 * <p>The test, for a plugin author deciding which a value is: <em>would the source have to invent a
 * value to proceed?</em> A filesystem source handed no directory has nothing to enumerate from — there
 * is no "all files" anyone wanted — so the directory is a param. A predicate over a column of a table
 * that already exists is a filter.
 *
 * <p><strong>Params are UNTRUSTED INPUT.</strong> A {@code client}-provenance param carries a value a
 * browser supplied, routed here as metadata. A source that resolves one against a filesystem, a URL, a
 * table name or a query fragment is responsible for confining it — typically beneath a root taken from
 * its own configuration, after normalisation — and for rejecting anything that escapes. The framework
 * cannot do this for you: it does not know that your param is a path. See ADR-0035 §6, and
 * {@link PluginDescriptor#entitlementParams()} for the params whose value must come from the session
 * rather than from a client.
 *
 * @param params  the declared params for this subscription's scope; never null, possibly empty
 * @param filter  a predicate to apply, or empty for no narrowing
 * @param maxRows an upper bound on rows (must be positive)
 */
public record SubscriptionRequest(FieldMap params, Optional<FilterExpr> filter, int maxRows) {

    /** The bound a request carries when a caller states none — high enough to mean "no opinion". */
    public static final int UNBOUNDED = Integer.MAX_VALUE;

    /**
     * Validates the request; a null {@code filter} is taken as empty.
     *
     * @throws NullPointerException     if {@code params} is null
     * @throws IllegalArgumentException if {@code maxRows} is not positive
     */
    public SubscriptionRequest {
        Objects.requireNonNull(params, "params");
        if (filter == null) {
            filter = Optional.empty();
        }
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be positive: " + maxRows);
        }
    }

    /**
     * A scoped request with no filter and no row bound — the ordinary shape for a scoped table.
     *
     * @param params the declared params for the subscription's scope
     * @return a request bounded by {@link #UNBOUNDED}
     * @throws NullPointerException if {@code params} is null
     */
    public static SubscriptionRequest of(final FieldMap params) {
        return new SubscriptionRequest(params, Optional.empty(), UNBOUNDED);
    }

    /**
     * The request a table with no declared params produces — what every source saw before ADR-0035.
     *
     * @return a request with empty params, no filter, bounded by {@link #UNBOUNDED}
     */
    public static SubscriptionRequest unscoped() {
        return new SubscriptionRequest(FieldMap.empty(), Optional.empty(), UNBOUNDED);
    }
}
