/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * Resolving a SUBSCRIBE's wire params into the SCOPE a subscription is for (ADR-0035 §6, §7).
 *
 * <p>Its own class because it is the trust boundary: this is where a value a client supplied first
 * reaches this system, and every rule about what may travel — provenance, type, permitted values,
 * the per-session cap — is decided here and nowhere else. It was inside {@code ResumableSession},
 * which is how a pure function ends up holding a session's worth of context by accident; it is
 * static and takes what it needs, so it can be tested as the decision it is.
 *
 * <p>One member breaks that purity knowingly. {@link #refusedBySource} asks the SOURCE, off-thread
 * and deadline-bounded, and is the only thing here that can block. It lives here anyway because the
 * subject is the same one — what a client-supplied value is allowed to mean — and the source's half
 * of that answer drifting away from the document's half is the shape this repo has paid for before.
 */
final class ScopeResolver {

    /** Distinct scopes one session may hold open (ADR-0035 §3) — unbounded scopes are unbounded reads. */
    static final int MAX_SCOPES_PER_SESSION = 64;

    private ScopeResolver() {
    }

    /**
     * A resolved scope, or the rejection that refused one: exactly one of the two is set.
     *
     * @param scope          the resolved scope, or null when refused
     * @param rejection      why the scope was refused, or null when it resolved
     * @param injectedClaims which claims this scope was INJECTED from (#197), empty on a refusal.
     *                       Carried rather than re-derived by the caller: today it is exactly the
     *                       declared `principal` params, because a client-supplied one is refused
     *                       before injection — but that is an inference about two rules agreeing, and
     *                       a caller that re-derived it would silently stop tracking a claim the day
     *                       either rule changed. The session records these per subscription so a
     *                       later claim change knows which subscriptions were scoped by what.
     */
    record ScopeResult(@Nullable FieldMap scope, ActionParamsRules.@Nullable Rejection rejection,
            boolean sessionFault, Set<String> injectedClaims) {

        ScopeResult {
            if ((scope == null) == (rejection == null)) {
                throw new IllegalArgumentException("a scope result carries exactly one of a scope and a rejection");
            }
            injectedClaims = Set.copyOf(injectedClaims);
        }

        static ScopeResult of(final FieldMap resolved) {
            return new ScopeResult(resolved, null, false, Set.of());
        }

        static ScopeResult of(final FieldMap resolved, final Set<String> injected) {
            return new ScopeResult(resolved, null, false, injected);
        }

        /**
         * Refused because the SESSION cannot supply a value the declaration requires (ADR-0035 §7).
         *
         * <p>Carried apart from {@link #refused} only so the client is not told "invalid params" about
         * a value it is forbidden to supply — which would say a user's own session identity is
         * something they got wrong. The reject CODE is the same; §7's promised "refused value" code
         * was collapsed into `INVALID_PARAMS` when 1.18 landed, and its comment already covers a
         * principal param's cases. What differs is the sentence the user reads.
         */
        static ScopeResult refusedBySession(final String message) {
            return new ScopeResult(null, new ActionParamsRules.Rejection("INVALID_PARAMS", message),
                    true, Set.of());
        }

        static ScopeResult refused(final String message) {
            return new ScopeResult(null, new ActionParamsRules.Rejection("INVALID_PARAMS", message),
                    false, Set.of());
        }
    }

    /**
     * The SCOPE a subscription is for, resolved from its wire params (ADR-0035 §6, §7).
     *
     * <p>Pure and package-private for the reason {@link ActionParamsRules#classify} is: this is where a
     * user-supplied value first reaches this system, and rules that can only be reached over a real
     * socket tend to be tested once, at the happy path, and then trusted. Publish constrained the
     * DECLARATION; nothing before this looked at a VALUE.
     *
     * <p>Five refusals and two injections, in the order that makes each one cheap:
     *
     * <ol>
     *   <li>a param the table never declared — a client scoping by something that does not exist;</li>
     *   <li>a client-supplied value for a {@code principal} param, which is a caller choosing its own
     *       entitlement. <b>Rejected, never overridden</b>: silently replacing it would let a client
     *       believe it had asked for one tenant's data and be shown another's;</li>
     *   <li>a value that is not of its declared type, or is outside the declared
     *       {@code values}/{@code pattern};</li>
     *   <li>more scopes open than the cap allows — unbounded scopes are unbounded source
     *       subscriptions, which is a denial of service with a friendly name;</li>
     *   <li>a REQUIRED param with no value. This is NOT the ordinary "nothing selected yet", which is
     *       UNSET and never reaches the wire because a client with no value does not subscribe. This
     *       is a SUBSCRIBE that ARRIVED without one — an old client, or a broken one — where the only
     *       alternative to rejecting is serving the table unscoped.</li>
     * </ol>
     *
     * <p>Then {@code principal} params are injected from the session, and {@code literal} params from
     * the table declaration (#187) — which is what §6's provenance table says and what its slice plan
     * meant by "a {@code literal} is injected". Until the declaration carried a {@code value} there
     * was nothing to inject, and this comment used to say the wiring was view-side work; it is not,
     * and conflating a {@code literal} PROVENANCE with the "literal default" §6 names as a publish
     * error is how it came to say so.
     *
     * @param wire       the params the client sent
     * @param declared   the table's declared params; empty for an unparameterised table
     * @param claims     what this session can supply per CLAIM — the source of a {@code principal}
     *                   param's value, addressed by the param's id (#197). Before that it was one
     *                   string, the subject, injected for every principal param whatever claim its id
     *                   named, so of ADR-0035 §6's examples only the subject-named one could work.
     * @param onRefusal  called with (param id, reason) when a principal param cannot be injected — a
     *                   diagnostic for the OPERATOR, because the client-facing rejection below is the
     *                   only other trace and an author watching an empty panel cannot see it. One id
     *                   and not a separate claim name, because they are the same string: the claim a
     *                   principal param names is its own id
     * @param otherScopes how many distinct scopes this session already holds, excluding this one
     */
    static ScopeResult resolveScope(final Map<String, FieldValue> wire,
            final List<ScopeParam> declared, final SessionClaimValues claims,
            final BiConsumer<String, String> onRefusal, final int otherScopes) {
        if (declared.isEmpty()) {
            return wire.isEmpty()
                    ? ScopeResult.of(FieldMap.empty())
                    : ScopeResult.refused("this table declares no params");
        }
        final Map<String, ScopeParam> byId = new LinkedHashMap<>();
        for (final ScopeParam param : declared) {
            byId.put(param.id(), param);
        }
        final FieldMap.Builder scope = FieldMap.builder();
        final Set<String> supplied = new LinkedHashSet<>();
        final ScopeResult badValue = putSupplied(wire, byId, scope, supplied);
        if (badValue != null) {
            return badValue;
        }
        final Set<String> injected = new LinkedHashSet<>();
        final ScopeResult uninjectable = injectPrincipals(declared, claims, onRefusal, scope, supplied, injected);
        if (uninjectable != null) {
            return uninjectable;
        }
        injectLiterals(declared, scope, supplied);
        for (final ScopeParam param : declared) {
            if (param.required() && !supplied.contains(param.id())) {
                return ScopeResult.refused("param '" + param.id() + "' is required");
            }
        }
        final FieldMap resolved = scope.build();
        if (resolved.size() > 0 && otherScopes >= MAX_SCOPES_PER_SESSION) {
            return ScopeResult.refused("too many open scopes (max " + MAX_SCOPES_PER_SESSION + ")");
        }
        return ScopeResult.of(resolved, injected);
    }

    /** The client's values, each declared, client-suppliable, typed and permitted; the first refusal, or null. */
    private static @Nullable ScopeResult putSupplied(final Map<String, FieldValue> wire,
            final Map<String, ScopeParam> byId, final FieldMap.Builder scope, final Set<String> supplied) {
        for (final Map.Entry<String, FieldValue> entry : wire.entrySet()) {
            final ScopeParam param = byId.get(entry.getKey());
            if (param == null) {
                return ScopeResult.refused("unknown param '" + entry.getKey() + "'");
            }
            if (!param.clientSuppliable()) {
                // The message names the ACTUAL source, which is the difference between a client that
                // can fix its document and one that cannot: a `principal`'s value is the session's, a
                // `literal`'s is the declaration's (#187). Saying "the session" for a literal sent an
                // author looking at their claims.
                return ScopeResult.refused("param '" + param.id() + "' takes its value from "
                        + (ScopeParam.PROVENANCE_LITERAL.equals(param.provenance())
                                ? "this table's declaration" : "the session")
                        + "; a client may not supply one");
            }
            final Object typed = param.coerce(FieldValues.fromFieldValue(entry.getValue()));
            if (typed == null) {
                return ScopeResult.refused("param '" + param.id() + "' is not a valid " + param.type());
            }
            if (!param.permitsValue(typed)) {
                return ScopeResult.refused("param '" + param.id() + "' does not permit the value given");
            }
            scope.put(param.id(), typed);
            supplied.add(param.id());
        }
        return null;
    }

    /** The session's values for the {@code principal} params the client did not (and may not) send. */
    private static @Nullable ScopeResult injectPrincipals(final List<ScopeParam> declared,
            final SessionClaimValues claims, final BiConsumer<String, String> onRefusal,
            final FieldMap.Builder scope, final Set<String> supplied, final Set<String> injected) {
        // Injection: the client neither sends this nor can influence it. It goes through the same
        // coercion and the same constraint check as a client value (ADR-0035 §7) — before #186 it went
        // through neither, so a non-string principal param put a String into a typed column (never
        // equal to any row, and an IllegalArgumentException the moment a plugin read it as a long),
        // and a source's own `values`/`pattern` on a principal param was enforced one hop up at the
        // virtual boundary and never at the source itself.
        for (final ScopeParam param : declared) {
            if (!supplied.contains(param.id())
                    && ScopeParam.PROVENANCE_PRINCIPAL.equals(param.provenance())) {
                // Addressed BY CLAIM since #197. The claim a principal param names is its own id —
                // the same string the publish gate checked against the declared claim model — so a
                // `desk` param asks the session for `desk` and gets the desk, not the subject.
                final Object typed = param.coerce(claims.valueFor(param.id()));
                // REJECT, never omit. `VirtualScopeChecks.alwaysPresent` lets an OPTIONAL principal
                // param supply a `ref` precisely because "injected whether or not it is required"
                // means it is always there; skipping here would drop the principal dimension out of
                // the scope, after which no membership predicate is built for that column and one
                // principal's rows reach another.
                if (typed == null) {
                    // Two different operator problems with one client-facing message, so the
                    // server-side one distinguishes them: a claim the token never carried (the IdP
                    // and webui.session.claims disagree) versus one it carried unusably (an array,
                    // or a scalar of the wrong kind — already warned about at extraction).
                    onRefusal.accept(param.id(),
                            claims.valueFor(param.id()) == null
                                    ? "this session supplies no value for that claim"
                                    : "the claim's value is not a " + param.type());
                    return ScopeResult.refusedBySession("this session cannot supply param '"
                            + param.id() + "' as " + param.type());
                }
                if (!param.permitsValue(typed)) {
                    onRefusal.accept(param.id(),
                            "the claim's value is not one this table's values/pattern permits");
                    return ScopeResult.refusedBySession("this session's value for param '"
                            + param.id() + "' is not one this table permits");
                }
                scope.put(param.id(), typed);
                supplied.add(param.id());
                injected.add(param.id());
            }
        }
        return null;
    }

    /** The declaration's values for its {@code literal} params. */
    private static void injectLiterals(final List<ScopeParam> declared, final FieldMap.Builder scope,
            final Set<String> supplied) {
        // Injection, the other half (§6, #187): a `literal`'s value is fixed by the table declaration,
        // so it is installed whether or not the param is required and whatever the client sent — a
        // client value never reaches here, having been refused above.
        //
        // The value was coerced at PARSE time, by the same function publish validated it with, so
        // there is no coercion to fail here and no vacuous branch pretending there might be. What can
        // be absent is a literal declared BELOW the fence, whose `value` is deliberately unread: that
        // one falls through to the required-check below, exactly as it does today.
        for (final ScopeParam param : declared) {
            if (!supplied.contains(param.id())
                    && ScopeParam.PROVENANCE_LITERAL.equals(param.provenance())
                    && param.literalValue() != null) {
                scope.put(param.id(), param.literalValue());
                supplied.add(param.id());
            }
        }
    }

    /**
     * Why the SOURCE will not serve {@code scope}, or null (ADR-0035 §6, slice 8).
     *
     * <p>The second half of this class's subject. Everything above decides what the DOCUMENT permits
     * to travel; this asks the only party that knows what the value MEANS — the framework does not
     * know that {@code dir} is a path, that paths have a root, or that this one is outside it.
     *
     * <p><strong>Called from SUBSCRIBE and nowhere else</strong>, after the widening check and before
     * {@code SUBSCRIBED}. That is the last point with a sub id to reject on and a client that still
     * treats a rejection as terminal: after the echo a reject is deliberately non-terminal, so the
     * same call a few lines later would ship the gap it closes. {@code SUBSCRIBE_UPDATE} re-applies a
     * scope already asked about, so it does not ask again.
     *
     * <p><strong>Which scopes.</strong> A subscription to a source table asks about itself. One to a
     * VIRTUAL table asks about the physical scopes its scope BECOMES, since it is translated before it
     * reaches any adapter and the virtual id names nobody. {@code reached} is that table's contract
     * <em>read with the generation this subscribe is validated under</em> — not a fresh whole-contract
     * read, which is the validated-against-A-agreed-to-B defect this ADR's gate found three times.
     * An empty {@code reached} means the table reaches no physical scope, which is equally true of a
     * source table, of a served virtual table over unparameterised inputs, and of one no longer
     * served; the first wants identity and the other two want something that routes to no source —
     * and identity IS that, because no source serves a virtual table id. One branch, three right
     * answers.
     *
     * <p><strong>This is a message, not the containment.</strong> A source refuses an out-of-bounds
     * scope on every read whatever this returns, so every way of getting no answer — no source, no
     * instance, a throw, a deadline, a full permit pool — serves the subscription.
     *
     * <p><strong>{@code mayRead} is all but subsumed since #203 — and the exception is a RACE, not a
     * path.</strong> Say which it is, because a guard that cannot fire looks exactly like one that
     * does. Against a policy that does not change mid-subscribe it cannot fire: the subscribe gate has
     * already refused unless the session may read every table the subscription's contract names,
     * {@code asked} is drawn from that same contract ({@code reached}'s physical tables, or
     * {@code tableRef} itself), and a refusal's table id always comes from {@code asked} —
     * {@code DefaultPluginHost.refuseScopes} builds it from the scope it asked about.
     *
     * <p>But the predicate is evaluated HERE, and it reads the policy again. An activation landing
     * between the gate and this call can add a requirement to an input, and then it answers false
     * after all — the one window in which this collapse still does the work #201 gave it. Narrow
     * (a republish inside one subscribe, and nothing in production republishes) and real, which is
     * why the branch stays rather than being deleted as dead. No test reaches it: reproducing it means
     * landing an activation inside a single subscribe. What the suite pins end to end is the earlier
     * refusal, which does not name the input either
     * ({@code SwpScopeRefusalIntegrationTest.aRefusalNeverNamesAnInputThisSessionMayNotRead}).
     *
     * @param mayRead whether this session could subscribe to a given table in its own right
     */
    static @Nullable String refusedBySource(final MarketDataBackend backend, final String tableRef,
            final FieldMap scope, final Set<VirtualScopeContract.Reached> reached,
            final Predicate<String> mayRead) {
        if (scope.size() == 0) {
            // An unparameterised table has no question to put, and a plugin handed an empty FieldMap
            // has no way to read it as "no question" — one that turns any refusal of its param into a
            // reason, which is what this seam asks for, would reject every such subscribe. The guard
            // lives HERE rather than at the call site because it is half of the rule this method's
            // javadoc states, and a rule split between prose and an `if` one frame up is exactly how
            // it went missing between two drafts of the design.
            return null;
        }
        final Set<TableScope> translated = VirtualScopeContract.physicalScopesOf(reached, scope);
        final Collection<TableScope> asked =
                translated.isEmpty() ? List.of(new TableScope(tableRef, scope)) : translated;
        final DefaultPluginHost.ScopeRefusal refusal = backend.refuseScopes(asked).orElse(null);
        if (refusal == null) {
            return null;
        }
        if (refusal.tableId().equals(tableRef)) {
            return refusal.reason();
        }
        // Naming the input is what makes a composed refusal actionable — and the id of a table this
        // session may not read is not ours to disclose. Metadata does not strip table DEFINITIONS
        // today, so this leaks nothing yet; it is written this way so it still leaks nothing when that
        // deferred hardening lands, because nothing will point back here when it does.
        if (!mayRead.test(refusal.tableId())) {
            // Neither the id NOR the reason: "'dir' is not a directory this source can read" still
            // says the hidden input is filesystem-shaped and takes a `dir`. A reason this session
            // could not act on anyway is not worth half-disclosing a table it may not read.
            return "an input table will not serve this scope";
        }
        return "input table '" + refusal.tableId() + "' will not serve this scope: " + refusal.reason();
    }

}
