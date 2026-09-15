package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.protocol.v1.FieldValue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where a user's value first reaches this system (ADR-0035 §6, §7).
 *
 * <p>Publish constrained the DECLARATION. Nothing before this looked at a VALUE, and the only values a
 * `client` param ever has are typed by a user long after publish — so a `values` list or a `pattern`
 * that publish merely confirmed to be well-formed constrains nothing until something compares a real
 * value to it. That "something" is this, which is why it is tested one rule at a time rather than
 * through a socket at the happy path.
 */
final class ScopeResolutionTest {

    private static final String PRINCIPAL = "alice";

    private static ScopeParam param(final String id, final String type, final boolean required) {
        return new ScopeParam(id, id, type, required, "client", List.of(), null);
    }

    private static Map<String, FieldValue> wire(final String name, final String value) {
        final Map<String, FieldValue> map = new LinkedHashMap<>();
        map.put(name, FieldValue.newBuilder().setStringValue(value).build());
        return map;
    }

    private static Map<String, FieldValue> wireInt(final String name, final long value) {
        final Map<String, FieldValue> map = new LinkedHashMap<>();
        map.put(name, FieldValue.newBuilder().setInt64Value(value).build());
        return map;
    }

    /** The ordinary case: a declared param arrives, typed, and becomes the scope. */
    @Test
    void aDeclaredParamBecomesTheScope() {
        final ResumableSession.ScopeResult result = ResumableSession.resolveScope(
                wireInt("pid", 4821), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNull(result.rejection(), "expected a scope");
        assertEquals(4821L, result.scope().getLong("pid"));
    }

    /**
     * The DECLARED type wins over the wire carrier.
     *
     * <p>A client may send a pid as the string "4821"; the param says int64, so the scope must hold
     * 4821L or it will never equal the int64 a row carries. Comparing 4821L to "4821" renders an empty
     * panel and explains nothing, which is the failure mode worth spending a coercion on.
     */
    @Test
    void aValueIsCoercedToItsDeclaredTypeNotItsWireCarrier() {
        final ResumableSession.ScopeResult result = ResumableSession.resolveScope(
                wire("pid", "4821"), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNull(result.rejection());
        assertEquals(4821L, result.scope().getLong("pid"), "the declared type is the authority");
    }

    /** ...and a value that is not of its declared type is refused, not silently stringified. */
    @Test
    void aValueOfTheWrongTypeIsRefused() {
        final ResumableSession.ScopeResult result = ResumableSession.resolveScope(
                wire("pid", "not-a-number"), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("not a valid int64"),
                result.rejection().message());
    }

    /** A param the table never declared is refused — a client cannot invent a scope dimension. */
    @Test
    void anUndeclaredParamIsRefused() {
        final ResumableSession.ScopeResult result = ResumableSession.resolveScope(
                wire("tenant", "acme"), List.of(param("pid", "int64", false)), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("unknown param 'tenant'"),
                result.rejection().message());
    }

    /** A table declaring no params refuses any params at all, rather than ignoring them. */
    @Test
    void anUnparameterisedTableRefusesParams() {
        assertNull(ResumableSession.resolveScope(Map.of(), List.of(), PRINCIPAL, 0).rejection(),
                "no params on an unscoped table is the ordinary case");
        assertNotNull(ResumableSession.resolveScope(wire("pid", "1"), List.of(), PRINCIPAL, 0)
                .rejection(), "ignoring them would let a client believe it had scoped something");
    }

    /**
     * A client-supplied value for a `principal` param is REJECTED, never overridden.
     *
     * <p>This is the security rule of the slice. Silently replacing the value would let a client
     * believe it had asked for one tenant's data and be shown another's — which is a worse outcome
     * than an error, because nothing anywhere would say the request had not been honoured.
     */
    @Test
    void aClientSuppliedValueForAPrincipalParamIsRejectedNotOverridden() {
        final ScopeParam tenant = new ScopeParam("tenant", "tenant", "string", true,
                ScopeParam.PROVENANCE_PRINCIPAL, List.of(), null);

        final ResumableSession.ScopeResult result = ResumableSession.resolveScope(
                wire("tenant", "someone-else"), List.of(tenant), PRINCIPAL, 0);

        assertNotNull(result.rejection(), "a caller must not choose its own entitlement");
        assertTrue(result.rejection().message().contains("takes its value from the session"),
                result.rejection().message());
    }

    /** ...and when the client sends nothing, the session's subject is injected. */
    @Test
    void aPrincipalParamIsInjectedFromTheSession() {
        final ScopeParam tenant = new ScopeParam("tenant", "tenant", "string", true,
                ScopeParam.PROVENANCE_PRINCIPAL, List.of(), null);

        final ResumableSession.ScopeResult result =
                ResumableSession.resolveScope(Map.of(), List.of(tenant), PRINCIPAL, 0);

        assertNull(result.rejection());
        assertEquals(PRINCIPAL, result.scope().getString("tenant"),
                "the value comes from the session and from nothing else");
    }

    /** A `values` enumeration constrains the INCOMING value, which is the only kind there is. */
    @Test
    void aValueOutsideTheDeclaredEnumerationIsRefused() {
        final ScopeParam region = new ScopeParam("region", "region", "string", true, "client",
                List.of("emea", "apac"), null);

        assertNull(ResumableSession.resolveScope(wire("region", "emea"), List.of(region), PRINCIPAL, 0)
                .rejection());
        final ResumableSession.ScopeResult refused =
                ResumableSession.resolveScope(wire("region", "elsewhere"), List.of(region), PRINCIPAL, 0);
        assertNotNull(refused.rejection());
        assertTrue(refused.rejection().message().contains("does not permit"),
                refused.rejection().message());
    }

    /** ...and so does a `pattern`. */
    @Test
    void aValueOutsideTheDeclaredPatternIsRefused() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", true, "client", List.of(),
                Pattern.compile("^/home/[a-z]+$"));

        assertNull(ResumableSession.resolveScope(wire("dir", "/home/alice"), List.of(dir), PRINCIPAL, 0)
                .rejection());
        assertNotNull(ResumableSession
                .resolveScope(wire("dir", "/etc/shadow"), List.of(dir), PRINCIPAL, 0).rejection(),
                "a path outside the declared shape is refused before any source sees it");
    }

    /**
     * A REQUIRED param that ARRIVED missing is refused.
     *
     * <p>Not to be confused with UNSET, which is the ordinary "nothing selected yet" and never reaches
     * the wire at all — a client with no value does not subscribe. This is a SUBSCRIBE that arrived
     * without one, from a client too old to send params or a broken one, where the only alternative to
     * rejecting is serving the table unscoped.
     */
    @Test
    void aRequiredParamThatArrivedMissingIsRefused() {
        final ResumableSession.ScopeResult result = ResumableSession.resolveScope(
                Map.of(), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("is required"), result.rejection().message());
    }

    /** An OPTIONAL param may be absent — absence means the default, not a rejection (§1). */
    @Test
    void anOptionalParamMayBeAbsent() {
        assertNull(ResumableSession.resolveScope(Map.of(), List.of(param("dir", "string", false)),
                PRINCIPAL, 0).rejection());
    }

    /**
     * The per-session scope cap bounds source subscriptions, not panels.
     *
     * <p>Asserted ABSOLUTELY rather than against the constant: a suite that computes its bound the
     * same way the code does agrees with itself while the property quietly disappears.
     */
    @Test
    void theScopeCapRefusesTheSixtyFifthDistinctScope() {
        final List<ScopeParam> declared = List.of(param("pid", "int64", true));

        assertNull(ResumableSession.resolveScope(wireInt("pid", 1), declared, PRINCIPAL, 63).rejection(),
                "64 distinct scopes is within the bound");
        final ResumableSession.ScopeResult refused =
                ResumableSession.resolveScope(wireInt("pid", 1), declared, PRINCIPAL, 64);
        assertNotNull(refused.rejection(), "the 65th is not");
        assertTrue(refused.rejection().message().contains("too many open scopes"),
                refused.rejection().message());
    }

    /**
     * The cap counts what OTHERS hold, which is not "the total minus one".
     *
     * <p>Subtracting one assumed the scope being replaced was unique to this subscription. With two
     * panels on one directory it is not: re-scoping the first releases nothing, so `total - 1` claims
     * a slot that was never freed and the cap admits one scope too many. Expressed here as the
     * arithmetic the caller must do — `scopesHeldByOthers`, not `openScopes() - 1`.
     */
    @Test
    void theCapCountsScopesHeldByOthersNotTheTotalMinusOne() {
        final List<ScopeParam> declared = List.of(param("pid", "int64", true));
        // 64 other subscriptions hold distinct scopes: this one's new scope would be the 65th.
        assertNotNull(ResumableSession.resolveScope(wireInt("pid", 999), declared, PRINCIPAL, 64)
                .rejection(), "the cap counts the set this scope is about to join");
        assertNull(ResumableSession.resolveScope(wireInt("pid", 999), declared, PRINCIPAL, 63)
                .rejection());
    }

    /** An UNSCOPED subscription never counts against the cap — there is no scope to bound. */
    @Test
    void theCapDoesNotApplyToAnUnscopedSubscription() {
        assertNull(ResumableSession.resolveScope(Map.of(), List.of(param("dir", "string", false)),
                PRINCIPAL, 10_000).rejection());
    }

    /**
     * An int64 param does not accept a value that is not an integer.
     *
     * <p>`Number.longValue()` TRUNCATES: 1.9 sent for a pid becomes 1, which is a real process and
     * not the one anyone named — a wrong answer that looks like a right one, and the worst shape a
     * scope can take. 1e100 is worse still, becoming an arbitrary long.
     */
    @Test
    void anInt64ParamRefusesANonIntegralValue() {
        final List<ScopeParam> declared = List.of(param("pid", "int64", true));
        final Map<String, FieldValue> wire = new LinkedHashMap<>();
        wire.put("pid", FieldValue.newBuilder().setFloat64Value(1.9).build());
        assertNotNull(ResumableSession.resolveScope(wire, declared, PRINCIPAL, 0).rejection(),
                "1.9 is not a pid; truncating it to 1 would scope onto a different process");

        wire.put("pid", FieldValue.newBuilder().setFloat64Value(1e100).build());
        assertNotNull(ResumableSession.resolveScope(wire, declared, PRINCIPAL, 0).rejection(),
                "a value beyond long range is not a narrower scope");

        // ...while an integral float64 IS the value it names, and is accepted.
        wire.put("pid", FieldValue.newBuilder().setFloat64Value(4821).build());
        assertEquals(4821L,
                ResumableSession.resolveScope(wire, declared, PRINCIPAL, 0).scope().getLong("pid"));
    }

    /**
     * A bool param refuses anything that is not exactly true or false.
     *
     * <p>`Boolean.valueOf` maps EVERY other string to false, so "lol-nope" would resolve to a real
     * scope of `false` — and a `values` or `pattern` constraint would then be checked against that
     * fabricated value rather than against what arrived, which is the constraint checking the wrong
     * thing while appearing to work.
     */
    @Test
    void aBoolParamRefusesAnythingThatIsNotTrueOrFalse() {
        final List<ScopeParam> declared = List.of(param("admin", "bool", true));
        assertNotNull(ResumableSession.resolveScope(wire("admin", "lol-nope"), declared, PRINCIPAL, 0)
                .rejection(), "an unparseable boolean is not `false`");
        assertNull(ResumableSession.resolveScope(wire("admin", "true"), declared, PRINCIPAL, 0)
                .rejection());
        assertNull(ResumableSession.resolveScope(wire("admin", "false"), declared, PRINCIPAL, 0)
                .rejection());
    }

    /**
     * A required `literal` param is reported missing rather than silently filled.
     *
     * <p>A `literal` declares that the value is fixed by the document — and the declaration carries no
     * value to inject, so there is nothing to fill it with. An earlier comment claimed literals were
     * injected alongside principals; they are not, and a claim like that is how a gap becomes
     * invisible.
     */
    @Test
    void aRequiredLiteralParamIsReportedMissingNotInjected() {
        final ScopeParam literal = new ScopeParam("env", "env", "string", true, "literal",
                List.of(), null);
        final ResumableSession.ScopeResult result =
                ResumableSession.resolveScope(Map.of(), List.of(literal), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("is required"), result.rejection().message());
    }
}
