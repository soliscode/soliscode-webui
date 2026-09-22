package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.protocol.v1.FieldValue;

/**
 * Resolving a SUBSCRIBE's wire params into the SCOPE a subscription is for (ADR-0035 §6, §7).
 *
 * <p>Its own class because it is the trust boundary: this is where a value a client supplied first
 * reaches this system, and every rule about what may travel — provenance, type, permitted values,
 * the per-session cap — is decided here and nowhere else. It was inside {@code ResumableSession},
 * which is how a pure function ends up holding a session's worth of context by accident; it is
 * static and takes what it needs, so it can be tested as the decision it is.
 */
final class ScopeResolver {

    /** Distinct scopes one session may hold open (ADR-0035 §3) — unbounded scopes are unbounded reads. */
    static final int MAX_SCOPES_PER_SESSION = 64;

    private ScopeResolver() {
    }

    record ScopeResult(FieldMap scope, ActionParamsRules.Rejection rejection, boolean sessionFault) {

        static ScopeResult of(final FieldMap resolved) {
            return new ScopeResult(resolved, null, false);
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
            return new ScopeResult(null, new ActionParamsRules.Rejection("INVALID_PARAMS", message), true);
        }

        static ScopeResult refused(final String message) {
            return new ScopeResult(null, new ActionParamsRules.Rejection("INVALID_PARAMS", message), false);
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
     * <p>Then {@code principal} params are injected from the session. {@code literal} params are NOT
     * injected here and the comment used to say they were: a `literal` declares that the value is
     * fixed by the document, and the declaration carries no value to inject — so a required literal
     * param is reported as missing rather than silently filled with nothing. Wiring a literal's value
     * through is view-side work and belongs with the link/default rules §7 assigns to a later slice.
     *
     * @param wire       the params the client sent
     * @param declared   the table's declared params; empty for an unparameterised table
     * @param principal  the session's subject — the only source of a {@code principal} param's value
     * @param otherScopes how many distinct scopes this session already holds, excluding this one
     */
    static ScopeResult resolveScope(final Map<String, FieldValue> wire,
            final List<ScopeParam> declared, final String principal, final int otherScopes) {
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
        for (final Map.Entry<String, FieldValue> entry : wire.entrySet()) {
            final ScopeParam param = byId.get(entry.getKey());
            if (param == null) {
                return ScopeResult.refused("unknown param '" + entry.getKey() + "'");
            }
            if (!param.clientSuppliable()) {
                return ScopeResult.refused("param '" + param.id() + "' takes its value from the"
                        + " session; a client may not supply one");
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
        // Injection: the client neither sends this nor can influence it. It goes through the same
        // coercion and the same constraint check as a client value (ADR-0035 §7) — before #186 it went
        // through neither, so a non-string principal param put a String into a typed column (never
        // equal to any row, and an IllegalArgumentException the moment a plugin read it as a long),
        // and a source's own `values`/`pattern` on a principal param was enforced one hop up at the
        // virtual boundary and never at the source itself.
        for (final ScopeParam param : declared) {
            if (!supplied.contains(param.id())
                    && ScopeParam.PROVENANCE_PRINCIPAL.equals(param.provenance())) {
                final Object typed = param.coerce(principal);
                // REJECT, never omit. `VirtualScopeChecks.alwaysPresent` lets an OPTIONAL principal
                // param supply a `ref` precisely because "injected whether or not it is required"
                // means it is always there; skipping here would drop the principal dimension out of
                // the scope, after which no membership predicate is built for that column and one
                // principal's rows reach another.
                if (typed == null) {
                    return ScopeResult.refusedBySession("this session cannot supply param '"
                            + param.id() + "' as " + param.type());
                }
                if (!param.permitsValue(typed)) {
                    return ScopeResult.refusedBySession("this session's value for param '"
                            + param.id() + "' is not one this table permits");
                }
                scope.put(param.id(), typed);
                supplied.add(param.id());
            }
        }
        for (final ScopeParam param : declared) {
            if (param.required() && !supplied.contains(param.id())) {
                return ScopeResult.refused("param '" + param.id() + "' is required");
            }
        }
        final FieldMap resolved = scope.build();
        if (resolved.size() > 0 && otherScopes >= MAX_SCOPES_PER_SESSION) {
            return ScopeResult.refused("too many open scopes (max " + MAX_SCOPES_PER_SESSION + ")");
        }
        return ScopeResult.of(resolved);
    }

}
