/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.protocol.generated.v1.FieldValue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        return new ScopeParam(id, id, type, required, "client", List.of(), null, null);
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

    /**
     * The injection cases below are about COERCION, constraints and refusal — not about which claim a
     * value comes from — so this supplies {@code principalValue} for every declared `principal`
     * param, which is what the resolver did for all of them before #197. Claim ADDRESSING has its own
     * tests in {@link ScopeResolverClaimTest}, where two principal params must receive two different
     * values; a helper that shares one value could not express that, which is exactly why the defect
     * survived this file.
     */
    private static ScopeResolver.ScopeResult resolve(final Map<String, FieldValue> wire,
            final List<ScopeParam> declared, final String principalValue, final int otherScopes) {
        final Map<String, Object> byClaim = new LinkedHashMap<>();
        byClaim.put(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM, principalValue);
        for (final ScopeParam param : declared) {
            if (ScopeParam.PROVENANCE_PRINCIPAL.equals(param.provenance())) {
                byClaim.put(param.id(), principalValue);
            }
        }
        return ScopeResolver.resolveScope(wire, declared, new SessionClaimValues(byClaim),
                (param, reason) -> { }, otherScopes);
    }

    @Test
    void aDeclaredParamBecomesTheScope() {
        final ScopeResolver.ScopeResult result = resolve(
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
        final ScopeResolver.ScopeResult result = resolve(
                wire("pid", "4821"), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNull(result.rejection());
        assertEquals(4821L, result.scope().getLong("pid"), "the declared type is the authority");
    }

    /** ...and a value that is not of its declared type is refused, not silently stringified. */
    @Test
    void aValueOfTheWrongTypeIsRefused() {
        final ScopeResolver.ScopeResult result = resolve(
                wire("pid", "not-a-number"), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("not a valid int64"),
                result.rejection().message());
    }

    /** A param the table never declared is refused — a client cannot invent a scope dimension. */
    @Test
    void anUndeclaredParamIsRefused() {
        final ScopeResolver.ScopeResult result = resolve(
                wire("tenant", "acme"), List.of(param("pid", "int64", false)), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("unknown param 'tenant'"),
                result.rejection().message());
    }

    /** A table declaring no params refuses any params at all, rather than ignoring them. */
    @Test
    void anUnparameterisedTableRefusesParams() {
        assertNull(resolve(Map.of(), List.of(), PRINCIPAL, 0).rejection(),
                "no params on an unscoped table is the ordinary case");
        assertNotNull(resolve(wire("pid", "1"), List.of(), PRINCIPAL, 0)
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
                ScopeParam.PROVENANCE_PRINCIPAL, List.of(), null, null);

        final ScopeResolver.ScopeResult result = resolve(
                wire("tenant", "someone-else"), List.of(tenant), PRINCIPAL, 0);

        assertNotNull(result.rejection(), "a caller must not choose its own entitlement");
        assertTrue(result.rejection().message().contains("takes its value from the session"),
                result.rejection().message());
    }

    /** ...and when the client sends nothing, the session's subject is injected. */
    @Test
    void aPrincipalParamIsInjectedFromTheSession() {
        final ScopeParam tenant = new ScopeParam("tenant", "tenant", "string", true,
                ScopeParam.PROVENANCE_PRINCIPAL, List.of(), null, null);

        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(tenant), PRINCIPAL, 0);

        assertNull(result.rejection());
        assertEquals(PRINCIPAL, result.scope().getString("tenant"),
                "the value comes from the session and from nothing else");
    }

    /** A `values` enumeration constrains the INCOMING value, which is the only kind there is. */
    @Test
    void aValueOutsideTheDeclaredEnumerationIsRefused() {
        final ScopeParam region = new ScopeParam("region", "region", "string", true, "client",
                List.of("emea", "apac"), null, null);

        assertNull(resolve(wire("region", "emea"), List.of(region), PRINCIPAL, 0)
                .rejection());
        final ScopeResolver.ScopeResult refused =
                resolve(wire("region", "elsewhere"), List.of(region), PRINCIPAL, 0);
        assertNotNull(refused.rejection());
        assertTrue(refused.rejection().message().contains("does not permit"),
                refused.rejection().message());
    }

    /** ...and so does a `pattern`. */
    @Test
    void aValueOutsideTheDeclaredPatternIsRefused() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", true, "client", List.of(),
                Pattern.compile("^/home/[a-z]+$"), null);

        assertNull(resolve(wire("dir", "/home/alice"), List.of(dir), PRINCIPAL, 0)
                .rejection());
        assertNotNull(resolve(wire("dir", "/etc/shadow"), List.of(dir), PRINCIPAL, 0).rejection(),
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
        final ScopeResolver.ScopeResult result = resolve(
                Map.of(), List.of(param("pid", "int64", true)), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("is required"), result.rejection().message());
    }

    /** An OPTIONAL param may be absent — absence means the default, not a rejection (§1). */
    @Test
    void anOptionalParamMayBeAbsent() {
        assertNull(resolve(Map.of(), List.of(param("dir", "string", false)),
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

        assertNull(resolve(wireInt("pid", 1), declared, PRINCIPAL, 63).rejection(),
                "64 distinct scopes is within the bound");
        final ScopeResolver.ScopeResult refused =
                resolve(wireInt("pid", 1), declared, PRINCIPAL, 64);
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
        assertNotNull(resolve(wireInt("pid", 999), declared, PRINCIPAL, 64)
                .rejection(), "the cap counts the set this scope is about to join");
        assertNull(resolve(wireInt("pid", 999), declared, PRINCIPAL, 63)
                .rejection());
    }

    /** An UNSCOPED subscription never counts against the cap — there is no scope to bound. */
    @Test
    void theCapDoesNotApplyToAnUnscopedSubscription() {
        assertNull(resolve(Map.of(), List.of(param("dir", "string", false)),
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
        assertNotNull(resolve(wire, declared, PRINCIPAL, 0).rejection(),
                "1.9 is not a pid; truncating it to 1 would scope onto a different process");

        wire.put("pid", FieldValue.newBuilder().setFloat64Value(1e100).build());
        assertNotNull(resolve(wire, declared, PRINCIPAL, 0).rejection(),
                "a value beyond long range is not a narrower scope");

        // ...while an integral float64 IS the value it names, and is accepted.
        wire.put("pid", FieldValue.newBuilder().setFloat64Value(4821).build());
        assertEquals(4821L,
                resolve(wire, declared, PRINCIPAL, 0).scope().getLong("pid"));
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
        assertNotNull(resolve(wire("admin", "lol-nope"), declared, PRINCIPAL, 0)
                .rejection(), "an unparseable boolean is not `false`");
        assertNull(resolve(wire("admin", "true"), declared, PRINCIPAL, 0)
                .rejection());
        assertNull(resolve(wire("admin", "false"), declared, PRINCIPAL, 0)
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
                List.of(), null, null);
        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(literal), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("is required"), result.rejection().message());
    }

    private static ScopeParam principalParam(final String id, final String type) {
        return new ScopeParam(id, id, type, false, ScopeParam.PROVENANCE_PRINCIPAL, List.of(), null, null);
    }

    /**
     * A decimal scope value is CANONICAL, so one logical scope is one map key (#186).
     *
     * <p>`TableScope` is a record over `FieldMap` and `SourceRuntime` keys its open/materialised/state
     * maps by it, so `1.50` and `1.5` arriving as two keys opened the source twice for one scope and
     * split slice 4d's per-scope refresh state between them.
     */
    @Test
    void aDecimalScopeValueIsCanonical() {
        final ScopeParam rate = param("rate", "decimal", true);

        assertEquals(resolve(wire("rate", "1.5"), List.of(rate), PRINCIPAL, 0).scope(),
                resolve(wire("rate", "1.50"), List.of(rate), PRINCIPAL, 0).scope(),
                "two spellings of one scope must be one key");
        assertEquals(resolve(wire("rate", "100"), List.of(rate), PRINCIPAL, 0).scope(),
                resolve(wire("rate", "100.00"), List.of(rate), PRINCIPAL, 0).scope());
    }

    /**
     * A decimal too large to render is refused, because canonicalising RENDERS it.
     *
     * <p>§6 says a param is untrusted input; `1E+2000000000` is thirteen bytes on the wire whose plain
     * string is two billion characters, and the canonical form goes through exactly that. Bounded after
     * canonicalisation, so a spelling the canonical form would have erased is not refused for its
     * spelling.
     */
    @Test
    void anUnrenderableDecimalIsRefusedRatherThanCanonicalised() {
        final List<ScopeParam> rate = List.of(param("rate", "decimal", true));

        assertNotNull(resolve(wire("rate", "1E+2000000000"), rate, PRINCIPAL, 0)
                .rejection(), "an amplifying value must not reach toPlainString()");
        assertNull(resolve(wire("rate", "1." + "0".repeat(130)), rate, PRINCIPAL, 0)
                .rejection(), "...but a spelling canonicalisation erases is fine: this is just 1");
    }

    /**
     * A `values` entry admits a decimal NUMERICALLY.
     *
     * <p>If two spellings are one scope, an enumeration admitting one must admit the other — otherwise
     * #186 is displaced into the constraint layer, where it is checked against a rendering of a value
     * rather than the value.
     */
    @Test
    void aValuesEntryAdmitsADecimalNumerically() {
        final ScopeParam rate = new ScopeParam("rate", "rate", "decimal", true, "client",
                List.of("1.50"), null, null);

        assertNull(resolve(wire("rate", "1.5"), List.of(rate), PRINCIPAL, 0).rejection(),
                "an entry written 1.50 must admit the same scope written 1.5");
        assertNotNull(resolve(wire("rate", "1.6"), List.of(rate), PRINCIPAL, 0).rejection(),
                "...and must still refuse a different value");
    }

    /**
     * The injected principal value is COERCED, like every other value (ADR-0035 §7).
     *
     * <p>Before this it was written in raw, so a non-string principal param held a String against a
     * typed column: never equal to any row at any comparison site, and an IllegalArgumentException the
     * moment a plugin read it as a long. Rejected rather than omitted — omitting drops the principal
     * dimension out of the scope, after which no membership predicate is built for that column and one
     * principal's rows reach another.
     */
    @Test
    void aSessionValueThatWillNotCoerceIsRejectedNotOmitted() {
        final ScopeResolver.ScopeResult result = resolve(
                Map.of(), List.of(principalParam("tenant", "int64")), PRINCIPAL, 0);

        assertNotNull(result.rejection(), "a subject that is not an int64 cannot scope an int64 param");
        assertTrue(result.sessionFault(), "and the client is not told it sent a bad param");
        assertNull(result.scope(), "the scope must not exist at all rather than exist unscoped");
    }

    /** A principal param whose session value coerces is injected as the DECLARED type. */
    @Test
    void aCoercibleSessionValueIsInjectedTyped() {
        final ScopeResolver.ScopeResult result = resolve(
                Map.of(), List.of(principalParam("tenant", "int64")), "4821", 0);

        assertNull(result.rejection());
        assertEquals(4821L, result.scope().getLong("tenant"), "typed, not the raw subject string");
    }

    /**
     * The injected value is `permits`-checked too.
     *
     * <p>A source's own `values`/`pattern` on a principal param used to be enforced one hop up at the
     * virtual boundary and never at the source itself.
     */
    @Test
    void aSessionValueOutsideTheDeclaredValuesIsRefused() {
        final ScopeParam desk = new ScopeParam("desk", "desk", "string", false,
                ScopeParam.PROVENANCE_PRINCIPAL, List.of("emea", "apac"), null, null);

        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(desk), "not-a-desk", 0);

        assertNotNull(result.rejection(), "a declaration that constrains must constrain the session too");
        assertTrue(result.sessionFault());
    }

    private static ScopeParam enumerated(final String id, final String type, final List<String> values) {
        return new ScopeParam(id, id, type, true, "client", values, null, null);
    }

    private static boolean admitted(final ScopeParam param, final String sent) {
        return resolve(wire(param.id(), sent), List.of(param), PRINCIPAL, 0)
                .rejection() == null;
    }

    /**
     * A `values` entry is compared as a VALUE, not as text — for every type, not only decimal.
     *
     * <p>Each of these publishes cleanly and is unambiguous about what it enumerates, and every one of
     * them was a silently DEAD member while the comparison was `entry.equals(rendering)`: the value a
     * float64 `"1"` enumerates renders as `1.0`, a bool `"TRUE"` renders as `true`, and an int64
     * param's `1.0` entry renders as `1`. A constraint that quietly admits less than the author wrote
     * is the same defect as #186 itself — two sides comparing different spellings of one thing.
     */
    @Test
    void aValuesEntryIsComparedAsAValueForEveryType() {
        assertTrue(admitted(enumerated("ratio", "float64", List.of("1")), "1.0"),
                "a float64 entry written 1 must admit the value 1.0");
        assertTrue(admitted(enumerated("ratio", "float64", List.of("1e0")), "1.0"),
                "...and so must an exponent spelling");
        assertTrue(admitted(enumerated("on", "bool", List.of("TRUE")), "true"),
                "a bool entry written TRUE must admit true");
        assertTrue(admitted(enumerated("pid", "int64", List.of(" 4821 ")), "4821"),
                "a padded int64 entry names the same value");
        assertTrue(admitted(enumerated("pid", "int64", List.of("1.0")), "1"),
                "an int64 entry written 1.0 — how a JSON number arrives after asText — names 1");
        assertFalse(admitted(enumerated("pid", "int64", List.of("1.5")), "1"),
                "...but a non-integral entry still names no int64");

        assertFalse(admitted(enumerated("ratio", "float64", List.of("1")), "2.0"),
                "...and a value outside the enumeration is still refused");
    }

    /**
     * A non-finite float64 is refused on the WIRE path too, not only in a declaration.
     *
     * <p>A deliberate tightening: before, a client sending `Infinity` for a float64 param got an
     * Infinity scope, which no source can produce a row for — so the panel rendered empty with nothing
     * said. The literal path already refused it (#188); this makes the two agree, and turns a silent
     * no-match into a stated refusal.
     */
    @Test
    void aNonFiniteFloat64IsRefusedOnTheWire() {
        final List<ScopeParam> ratio = List.of(param("ratio", "float64", true));

        assertNotNull(resolve(wire("ratio", "Infinity"), ratio, PRINCIPAL, 0).rejection());
        assertNotNull(resolve(wire("ratio", "NaN"), ratio, PRINCIPAL, 0).rejection());
        assertNotNull(resolve(wire("ratio", "1e400"), ratio, PRINCIPAL, 0).rejection());
        assertNull(resolve(wire("ratio", "1.5"), ratio, PRINCIPAL, 0).rejection(),
                "a finite one is still fine");
    }

    /**
     * The entry as it ACTUALLY arrives: parsed from JSON, stored as text, coerced back.
     *
     * <p>The assertions above build a `ScopeParam` directly, which skips the step where the split
     * lived: publish validates `values: [1.0]` from its JSON node (a `Double`, which coerces to 1),
     * while `ScopeParam.of` stores `asText()` and the runtime coerces the STRING `"1.0"` back. Those
     * two answers differed, so publish approved an entry the runtime could never match — and a test
     * that constructs the param cannot see it. This one goes through the real parse.
     */
    @Test
    void aJsonNumericEntrySurvivesTheTextRoundTripItIsStoredThrough() throws Exception {
        final com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree("{\"id\":\"pid\",\"type\":\"int64\",\"values\":[1.0, 4821]}");
        final ScopeParam param = ScopeParam.of(node);

        assertTrue(param.permitsValue(1L), "the entry published as the JSON number 1.0 must admit 1");
        assertTrue(param.permitsValue(4821L));
        assertFalse(param.permitsValue(7L));
    }

    /**
     * The integral grammar a value may arrive in — widened deliberately, and pinned so it stays so.
     *
     * <p>Making publish and runtime agree about `1.0` meant reading integrals through `BigDecimal` on
     * every path, which accepts more spellings than `Long.valueOf` did: exponent forms and bare
     * decimal points come along with the one case that had to work. That is a grammar change on the
     * WIRE, so it is asserted rather than left as a side effect — every spelling here denotes exactly
     * one long, and a value that does not is still refused.
     */
    @Test
    void anIntegralValueIsReadAsOneGrammarOnEveryPath() {
        final List<ScopeParam> pid = List.of(param("pid", "int64", true));

        for (final String spelling : new String[] {"4821", " 4821 ", "+4821", "4821.0", "4.821e3"}) {
            assertEquals(4821L,
                    resolve(wire("pid", spelling), pid, PRINCIPAL, 0).scope().getLong("pid"),
                    spelling + " denotes 4821");
        }
        for (final String refused : new String[] {"4821.5", "0x1F", "48_21", "", " ", "1e400"}) {
            assertNotNull(resolve(wire("pid", refused), pid, PRINCIPAL, 0).rejection(),
                    refused + " denotes no long");
        }
    }

    /**
     * ...and an absurdly long one is refused WITHOUT being parsed.
     *
     * <p>The wire text is client-controlled, and reading integrals through `BigDecimal` replaced a
     * parse that fails fast on overflow with one that builds the whole number first — measured at 2ms
     * versus 14.4 SECONDS for a million digits. The frame cap bounds the input but not the
     * amplification, so the length is checked before the parse. Asserted by TIME, because a test that
     * only checked the rejection would pass just as well with the amplifier still there.
     */
    private static Map<String, FieldValue> wireDecimal(final String name, final String value) {
        final Map<String, FieldValue> map = new LinkedHashMap<>();
        map.put(name, FieldValue.newBuilder().setDecimalValue(value).build());
        return map;
    }

    /**
     * An absurdly long value is refused without being parsed — whichever CARRIER it arrives in.
     *
     * <p>The carrier is the point, and it is what a first attempt at this bound missed. A param's
     * declared type is not known at the wire-decode boundary, so a client can send an `int64` param
     * as a DECIMAL carrier: the decode builds the BigDecimal eagerly and a length bound applied later,
     * inside the type's own coercion, never runs. A bound is only a bound if it cannot be walked
     * around by choosing a different spelling of the same value.
     *
     * <p>Asserted by TIME because the cost IS the defect: a test that only checked the rejection would
     * pass just as well with the amplifier in place. Measured at 24 seconds for a million digits, so
     * the threshold has an order of magnitude of headroom over a legitimate refusal (microseconds).
     */
    @Test
    void anAbsurdlyLongValueIsRefusedWithoutParsingIt() {
        final String million = "9".repeat(1_000_000);

        for (final String type : new String[] {"int64", "decimal", "float64"}) {
            final List<ScopeParam> declared = List.of(param("v", type, true));

            for (final Map<String, FieldValue> carrier
                    : List.of(wire("v", million), wireDecimal("v", million))) {
                final long start = System.nanoTime();
                assertNotNull(resolve(carrier, declared, PRINCIPAL, 0).rejection(),
                        type + " must refuse it");
                final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

                assertTrue(elapsedMillis < 5_000L, "refusing a " + type
                        + " must not cost the parse it exists to avoid, but took " + elapsedMillis + "ms");
            }
        }
    }

    /**
     * A tiny double written WITHOUT an exponent is still accepted.
     *
     * <p>The bound that protects the arbitrary-precision parses refused this when it was first applied
     * to float64: `1e-300` spelled plainly is 1051 characters and `Double.MIN_VALUE` is 1076, and both
     * round-trip exactly. A bound that refuses what it exists to admit is worse than no bound, because
     * the refusal reads as a malformed value rather than as a limit — so float64 carries its own,
     * which it can afford (`Double.valueOf` is 22ms on a megabyte, not 24 seconds).
     */
    @Test
    void aTinyDoubleSpelledWithoutAnExponentIsAccepted() {
        final List<ScopeParam> ratio = List.of(param("ratio", "float64", true));
        final String plain = new java.math.BigDecimal(1e-300).toPlainString();

        assertTrue(plain.length() > 1000, "premise: a plain tiny double is long (" + plain.length() + ")");
        assertNull(resolve(wire("ratio", plain), ratio, PRINCIPAL, 0).rejection(),
                "a legitimate value must not be refused for the length of its spelling");
    }

    /** ...and a long spelling that canonicalises small is still accepted, which is why the bound is slack. */
    @Test
    void aLongSpellingThatCanonicalisesSmallIsStillAccepted() {
        final List<ScopeParam> rate = List.of(param("rate", "decimal", true));

        assertNull(resolve(wire("rate", "1." + "0".repeat(900)), rate, PRINCIPAL, 0)
                .rejection(), "900 trailing zeros is the value 1, not an oversized value");
    }

    /**
     * A client-supplied value for a `literal` param is REJECTED, never overridden (#187).
     *
     * <p>The same rule as the principal one above and for the same reason, one column over in §6's
     * provenance table: a `literal` is the param an author reaches for to say "this value is not the
     * caller's to choose". Before #187 the server accepted it exactly like a `client` param, which is
     * a constraint the document states and the server did not enforce.
     *
     * <p>The client CAN send one — it does not know provenance. `TableParamModel` carries
     * `{id, column, required}` and `splitViewScope` sends a value for any table param whose column a
     * view param scopes, so this is a reachable frame and not a hypothetical.
     */
    @Test
    void aClientSuppliedValueForALiteralParamIsRejectedNotOverridden() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", true,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, "/home");

        final ScopeResolver.ScopeResult result = resolve(
                wire("dir", "/etc"), List.of(dir), PRINCIPAL, 0);

        assertNotNull(result.rejection(), "a caller must not choose a value the document fixed");
        // The message names the DECLARATION, not the session: an author told "the session" goes
        // looking at their claims for a value that was never there.
        assertTrue(result.rejection().message().contains("this table's declaration"),
                result.rejection().message());
    }

    /** ...and the declared value is injected when the client sends nothing. */
    @Test
    void aLiteralParamIsInjectedFromItsDeclaration() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", true,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, "/home");

        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(dir), PRINCIPAL, 0);

        assertNull(result.rejection());
        assertEquals("/home", result.scope().getString("dir"),
                "the value comes from the declaration and from nothing else");
    }

    /**
     * Injected whether or not it is REQUIRED — the same property `VirtualScopeChecks.alwaysPresent`
     * relies on for a principal param, and now for a literal. Skipping an optional one would drop the
     * dimension out of the scope, after which the table is read unscoped: the very outcome #187 is
     * about.
     */
    @Test
    void anOptionalLiteralParamIsInjectedToo() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", false,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, "/home");

        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(dir), PRINCIPAL, 0);

        assertNull(result.rejection());
        assertEquals("/home", result.scope().getString("dir"), "optional is not absent");
    }

    /**
     * A literal with NO value — a document below the 1.21 fence — is reported MISSING, not filled
     * with nothing. Publish refuses the member below that version, so this is exactly an older
     * document, and its behaviour is what it was: unusable, which is the issue, but not pretending.
     */
    @Test
    void aValuelessLiteralParamIsStillReportedMissing() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", true,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, null);

        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(dir), PRINCIPAL, 0);

        assertNotNull(result.rejection());
        assertTrue(result.rejection().message().contains("is required"),
                result.rejection().message());
    }

    /**
     * The value as it ACTUALLY arrives: parsed from JSON by `ScopeParam.of`, carried, injected.
     *
     * <p>This is the shape that already went wrong once in this file for `values` — publish read
     * `[1.0]` as a JSON number while `ScopeParam.of` stored `asText()` and the runtime coerced the
     * STRING back, so publish approved an entry the runtime could never match
     * ({@link #aJsonNumericEntrySurvivesTheTextRoundTripItIsStoredThrough}). A test that constructs
     * the `ScopeParam` directly cannot see it, so this one goes through the real parse — and the
     * value is typed, not text: an int64 literal must arrive as a Long that a typed column can match.
     */
    @Test
    void aLiteralValueSurvivesTheParseItIsCarriedThrough() throws Exception {
        final com.fasterxml.jackson.databind.JsonNode node =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                        "{\"id\":\"pid\",\"type\":\"int64\",\"provenance\":\"literal\",\"value\":4821}");
        final ScopeParam param = ScopeParam.of(node);

        assertEquals(4821L, param.literalValue(), "coerced once, to the DECLARED type");
        final ScopeResolver.ScopeResult result =
                resolve(Map.of(), List.of(param), PRINCIPAL, 0);
        assertNull(result.rejection());
        assertEquals(4821L, result.scope().getLong("pid"),
                "a String here would never equal any row and would throw the moment a plugin read it");
    }

    /**
     * A literal's VALUE is part of this param's identity (#187, design-gate finding).
     *
     * <p>`ScopeParam.equals` is hand-written — `Pattern` has identity equality, so the generated one
     * would make two parses of the same document unequal — and `VirtualTableService.unchanged()`
     * compares these to decide whether a republish rebuilds a virtual table and fences its
     * subscribers. A `value` left out of the comparison means **changing a pinned scope does not
     * rebuild**: the table keeps serving the old one, and nothing says so. That is #119's species,
     * where widening a value's type silently re-pointed every identity comparison on it.
     */
    @Test
    void twoLiteralParamsDifferingOnlyInTheirValueAreNotEqual() {
        final ScopeParam home = new ScopeParam("dir", "dir", "string", true,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, "/home");
        final ScopeParam etc = new ScopeParam("dir", "dir", "string", true,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, "/etc");

        assertNotEquals(home, etc, "a republish that re-pins the scope must not look unchanged");
        assertNotEquals(home.hashCode(), etc.hashCode(),
                "and hashCode must follow, or a Set/Map comparison collapses them");
        assertEquals(home, new ScopeParam("dir", "dir", "string", true,
                ScopeParam.PROVENANCE_LITERAL, List.of(), null, "/home"),
                "...while two parses of the SAME declaration stay equal, which is what the custom"
                        + " equals exists for");
    }

    /**
     * Every component is part of a param's identity, each on its own: a republish that changes any one
     * of them must not look unchanged to {@code VirtualTableService.unchanged()}. The pattern compares by
     * its SOURCE, so two compilations of one regex stay equal.
     */
    @Test
    void eachComponentOfAParamIsPartOfItsIdentity() {
        final ScopeParam base = new ScopeParam("dir", "dir", "string", true, "client", List.of("/a"),
                Pattern.compile("/.*"), null);
        assertEquals(base, new ScopeParam("dir", "dir", "string", true, "client", List.of("/a"),
                Pattern.compile("/.*"), null), "the same declaration, its pattern compiled twice");
        final List<ScopeParam> variants = List.of(
                new ScopeParam("folder", "dir", "string", true, "client", List.of("/a"), Pattern.compile("/.*"), null),
                new ScopeParam("dir", "path", "string", true, "client", List.of("/a"), Pattern.compile("/.*"), null),
                new ScopeParam("dir", "dir", "int64", true, "client", List.of("/a"), Pattern.compile("/.*"), null),
                new ScopeParam("dir", "dir", "string", false, "client", List.of("/a"), Pattern.compile("/.*"), null),
                new ScopeParam("dir", "dir", "string", true, "principal", List.of("/a"), Pattern.compile("/.*"), null),
                new ScopeParam("dir", "dir", "string", true, "client", List.of("/b"), Pattern.compile("/.*"), null),
                new ScopeParam("dir", "dir", "string", true, "client", List.of("/a"), Pattern.compile("/x"), null),
                new ScopeParam("dir", "dir", "string", true, "client", List.of("/a"), null, null),
                new ScopeParam("dir", "dir", "string", true, "client", List.of("/a"), Pattern.compile("/.*"), "/a"));
        for (final ScopeParam variant : variants) {
            assertNotEquals(base, variant, variant.toString());
        }
        assertNotEquals(base, (Object) "dir", "not a param at all");
    }

    @Test
    void aScopeResultCarriesAScopeOrARejectionAndNeverBothOrNeither() {
        // The subscribe path reads a result with no rejection as one that carries its scope (M8.330).
        final ActionParamsRules.Rejection refused = new ActionParamsRules.Rejection("INVALID_PARAMS", "no");
        assertThrows(IllegalArgumentException.class,
                () -> new ScopeResolver.ScopeResult(null, null, false, Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new ScopeResolver.ScopeResult(FieldMap.empty(), refused, false, Set.of()));
        assertNull(ScopeResolver.ScopeResult.of(FieldMap.empty()).rejection());
        assertNull(ScopeResolver.ScopeResult.refused("no").scope());
    }
}
