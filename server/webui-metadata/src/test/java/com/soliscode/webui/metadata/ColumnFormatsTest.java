/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Publish-time rules for a view column's {@code format} (ADR-0034 §6, metadataVersion 1.13).
 *
 * <p>These go through the whole {@link MetadataValidator} rather than calling {@link ColumnFormats}
 * directly, because the defect this suite exists to catch is not a wrong rule — it is a rule that is
 * never reached. The first wiring of this check read {@code view.columns}, where a view's columns are
 * not: they are a presentation overlay inside {@code view.config}. Every case passed, because a
 * validator looking in the wrong place is indistinguishable from a document with nothing to validate.
 */
final class ColumnFormatsTest {

    /** The error path of an {@code intl} option on the fixture's one formatted column. */
    private static final String INTL = "/panels/0/view/config/columns/0/format/intl/";

    private final MetadataValidator validator = new MetadataValidator();

    /** A one-panel document whose grid column carries {@code format}, at {@code version}. */
    private static String doc(final String version, final String ref, final String format) {
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "t", "type": "source", "source": "s1", "key": ["id"],
                    "columns": [
                      { "id": "id", "type": "string" },
                      { "id": "cpu", "type": "float64" },
                      { "id": "when", "type": "timestamp" }
                    ]
                  } ],
                  "panels": [ {
                    "id": "p", "title": "P",
                    "view": {
                      "id": "v", "type": "table", "table": "t",
                      "config": { "columns": [ { "ref": "%s", "format": %s } ] }
                    }
                  } ]
                }
                """.formatted(version, ref, format);
    }

    private List<MetadataError> errorsFor(final String json) {
        return validator.validate(json);
    }

    private void accepts(final String json) {
        final List<MetadataError> errors = errorsFor(json);
        assertTrue(errors.isEmpty(), "expected a clean publish but got: " + errors);
    }

    private void rejects(final String json, final String fragment) {
        final List<MetadataError> errors = errorsFor(json);
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(fragment)),
                "expected an error containing '" + fragment + "' but got: " + errors);
    }

    @Test
    void acceptsABarePatternOnANumericColumn() {
        accepts(doc("1.13", "cpu", "\"0.0'%'\""));
    }

    @Test
    void acceptsTheObjectFormWithItsKnobs() {
        accepts(doc("1.13", "cpu", "{ \"pattern\": \"#,##0.00\", \"roundingMode\": \"halfEven\" }"));
    }

    @Test
    void rejectsAPatternThatDoesNotParse() {
        rejects(doc("1.13", "cpu", "\"0.0'%\""), "unterminated quote");
    }

    @Test
    void rejectsAFormatBeforeItsVersion() {
        rejects(doc("1.12", "cpu", "\"0.0'%'\""), "requires metadataVersion 1.13");
    }

    /** The narrow half of T9 this ADR adds: a formatted column's ref must resolve. */
    @Test
    void rejectsAFormatOnARefThatDoesNotResolve() {
        rejects(doc("1.13", "nosuch", "\"#,##0.00\""), "must reference a declared column");
    }

    /** A number pattern on a non-numeric column is a category error, not a rendering preference. */
    @Test
    void rejectsANumberPatternOnATimestampColumn() {
        // Judged as a DATE pattern, because that is what a timestamp column resolves — and
        // `#,##0.00` has no date fields. Which is the whole reason the grammar is chosen from the
        // declared type: read the other way round it is all literals, and would render ITSELF in
        // every cell without erroring anywhere.
        rejects(doc("1.13", "when", "\"#,##0.00\""), "invalid date format pattern");
    }

    @Test
    void rejectsANumberPatternOnAStringColumn() {
        rejects(doc("1.13", "id", "\"#,##0.00\""), "needs a numeric or timestamp column");
    }

    /**
     * A currency placeholder with no code renders a different currency per viewer — and, in a currency
     * with no minor unit, a different VALUE. It is required, never defaulted.
     */
    @Test
    void rejectsACurrencyPatternWithNoCode() {
        rejects(doc("1.13", "cpu", "\"¤#,##0.00\""), "requires a 'currency'");
    }

    @Test
    void acceptsACurrencyPatternWithACode() {
        accepts(doc("1.13", "cpu", "{ \"pattern\": \"¤#,##0.00\", \"currency\": \"USD\" }"));
    }

    @Test
    void rejectsACurrencyCodeWithNoPlaceholderToUseIt() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"#,##0.00\", \"currency\": \"USD\" }"),
                "meaningless without");
    }

    @Test
    void rejectsAMalformedCurrencyCode() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"¤#,##0.00\", \"currency\": \"dollars\" }"),
                "not an ISO-4217 currency code");
    }

    /**
     * Three capitals is not a currency code.
     *
     * <p>`ZZZ` is shaped exactly like one and is not one, so a `[A-Z]{3}` regex passes it while the
     * error message promises ISO-4217. It also fails at RENDER time — `Intl.NumberFormat` refuses the
     * same codes — so the only question is whether the author sees it or a viewer does.
     */
    @Test
    void rejectsACodeThatIsMerelyShapedLikeOne() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"¤#,##0.00\", \"currency\": \"ZZZ\" }"),
                "not an ISO-4217 currency code");
        accepts(doc("1.13", "cpu", "{ \"pattern\": \"¤#,##0.00\", \"currency\": \"GBP\" }"));
        accepts(doc("1.13", "cpu", "{ \"pattern\": \"¤#,##0.00\", \"currency\": \"JPY\" }"));
    }

    @Test
    void rejectsAnUnknownRoundingMode() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"#,##0.00\", \"roundingMode\": \"bankers\" }"),
                "unknown rounding mode");
    }

    @Test
    void rejectsAnUnknownKeyRatherThanIgnoringIt() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"#,##0.00\", \"decimals\": 2 }"),
                "unknown format key");
    }

    @Test
    void rejectsTheObjectFormWithNoPattern() {
        rejects(doc("1.13", "cpu", "{ \"roundingMode\": \"halfEven\" }"), "requires a 'pattern'");
    }

    /**
     * Keys that belong to a later slice are refused BY NAME, not as unknown keys.
     *
     * <p>The distinction is the whole point: an author who writes a key ADR-0034 documents should be
     * told "not yet", not sent hunting for a typo. And an allow-list entry with no enforcement behind
     * it is worse than either — `kind: "time"` used to publish clean on any column and render the raw
     * epoch, which is the exact defect this ADR exists to fix, requested explicitly and ignored.
     */
    /**
     * Nothing is refused by name any more — every key ADR-0034 documents is implemented.
     *
     * <p>This test is what is left of `refusesLaterSliceKeysByName`, which held the line while
     * `kind`, `timeZone` and `intl` were still owed. Each was refused BY NAME rather than as an
     * unknown key, so the message said "not yet" rather than sending an author hunting for a typo;
     * each is now a real key with real rules, and the assertion is inverted to prove it. A key the
     * ADR documents and the validator rejects is the shape this guarded against, in either
     * direction.
     */
    @Test
    void everyDocumentedKeyIsNowImplemented() {
        accepts(doc("1.13", "cpu", "{ \"intl\": { \"notation\": \"compact\" } }"));
        accepts(doc("1.13", "when", "{ \"intl\": { \"dateStyle\": \"medium\" } }"));
        accepts(doc("1.13", "when", "{ \"pattern\": \"HH:mm\", \"timeZone\": \"UTC\" }"));
        // ...and an unknown key is still an unknown key, which is the other half of the same rule.
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"0.0\", \"hocus\": \"pocus\" }"), "unknown format key");
    }

    /**
     * A {@code kind} on a column whose type is declared is refused, not tolerated.
     *
     * <p>One that agrees is a second source of truth for the same fact; one that disagrees is a
     * contradiction. The single exception is {@code int64}, where epoch microseconds in an integer
     * column is real and the type genuinely does not say.
     */
    @Test
    void refusesARedundantKindOnASourceColumn() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"0.0\", \"kind\": \"number\" }"), "'kind' is redundant");
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"yyyy\", \"kind\": \"time\" }"), "'kind' is redundant");
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"0.0\", \"kind\": \"elapsed\" }"),
                "a 'kind' is 'number' or 'time'");
    }

    /** A timestamp column takes the DATE grammar, and its pattern is judged in that grammar. */
    @Test
    void aTimestampColumnTakesTheDateGrammar() {
        accepts(doc("1.13", "when", "\"yyyy-MM-dd HH:mm:ss\""));
        accepts(doc("1.13", "when", "{ \"pattern\": \"HH:mm:ss\", \"timeZone\": \"UTC\" }"));
        rejects(doc("1.13", "when", "\"yyyy-DDD\""), "day-of-year");
    }

    /** One mistake, one error — a `currency` with no `¤` used to report two. */
    @Test
    void reportsOneErrorPerMistake() {
        final List<MetadataError> errors =
                errorsFor(doc("1.13", "cpu", "{ \"pattern\": \"#,##0.00\", \"currency\": \"usd\" }"));
        assertEquals(1, errors.size(), "expected exactly one error: " + errors);
        assertTrue(errors.get(0).message().contains("meaningless without"), errors.toString());
    }

    /** The error paths a document reaches by omission rather than by a wrong value. */
    @Test
    void rejectsAFormattedColumnWithNoRefAtAll() {
        final String json = """
                {
                  "metadataVersion": "1.13",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "t", "type": "source", "source": "s1", "key": ["id"],
                    "columns": [ { "id": "id", "type": "string" } ]
                  } ],
                  "panels": [ { "id": "p", "title": "P", "view": {
                    "id": "v", "type": "table", "table": "t",
                    "config": { "columns": [ { "format": "#,##0" } ] }
                  } } ]
                }
                """;
        // The INTERPRETER drops a ref-less column; the VALIDATOR reports it, which is the more useful
        // of the two behaviours and the one to pin — an author who wrote a format meant to see it
        // somewhere, and silently discarding the column answers a different question than they asked.
        rejects(json, "requires a 'ref'");
    }

    @Test
    void rejectsAnEmptyPatternInTheObjectForm() {
        rejects(doc("1.13", "cpu", "{ \"pattern\": \"\" }"), "requires a 'pattern'");
    }

    @Test
    void ignoresAnExplicitlyNullFormat() {
        accepts(doc("1.13", "cpu", "null"));
    }

    /** The `intl` shape is ADR-0034 §2's other half; it is refused by name until its slice lands. */

    @Test
    void rejectsAFormatThatIsNeitherStringNorObject() {
        rejects(doc("1.13", "cpu", "2"), "pattern string or an object");
    }

    /** A column with no format is untouched: this ADR adds a ref check for FORMATTED columns only. */
    @Test
    void leavesAnUnformattedColumnWithAnUnresolvedRefAlone() {
        final String json = """
                {
                  "metadataVersion": "1.13",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "t", "type": "source", "source": "s1", "key": ["id"],
                    "columns": [ { "id": "id", "type": "string" } ]
                  } ],
                  "panels": [ {
                    "id": "p", "title": "P",
                    "view": {
                      "id": "v", "type": "table", "table": "t",
                      "config": { "columns": [ { "ref": "nosuch" } ] }
                    }
                  } ]
                }
                """;
        accepts(json);
    }

    /**
     * A format on a VIRTUAL table's column gets its syntax checked and its type deferred.
     *
     * <p>The pipeline compiler owns the derived schema (#135's split), so the ref cannot be resolved
     * here — but the pattern still has to parse, and asserting both halves is what keeps "deferred"
     * from quietly becoming "unchecked".
     */
    @Test
    void checksSyntaxButNotTypeOnAVirtualTable() {
        final String template = """
                {
                  "metadataVersion": "1.13",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "t", "type": "source", "source": "s1", "key": ["id"],
                      "columns": [ { "id": "id", "type": "string" } ] },
                    { "id": "v1", "type": "virtual", "key": ["id"],
                      "pipeline": [ { "op": "project", "input": "t", "columns": ["id"] } ] }
                  ],
                  "panels": [ {
                    "id": "p", "title": "P",
                    "view": {
                      "id": "v", "type": "table", "table": "v1",
                      "config": { "columns": [ { "ref": "anything", "format": %s } ] }
                    }
                  } ]
                }
                """;
        // A VIRTUAL table's output schema is derived, so `kind` is required — nothing else can say
        // which grammar the pattern is written in, and guessing is the defect this design removes.
        rejects(template.formatted("\"#,##0.00\""), "requires a 'kind'");
        accepts(template.formatted("{ \"pattern\": \"#,##0.00\", \"kind\": \"number\" }"));
        accepts(template.formatted("{ \"pattern\": \"yyyy-MM-dd\", \"kind\": \"time\" }"));
        rejects(template.formatted("{ \"pattern\": \"0.0'%\", \"kind\": \"number\" }"),
                "unterminated quote");
    }

    /**
     * A view nested inside a panel LAYOUT is validated too.
     *
     * <p>`validateView` has two call sites — the panel's own view and each layout child — and this
     * check hangs off `validateViewContent`, which both reach. That is easy to state and easy to
     * break: a rule added to one call site and not the other is invisible, because the document that
     * would catch it is the one nobody writes. demo-system's own record view already exercises the
     * top-level path; this is the other one.
     */
    @Test
    void validatesAViewNestedInAPanelLayout() {
        final String template = """
                {
                  "metadataVersion": "1.13",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "t", "type": "source", "source": "s1", "key": ["id"],
                    "columns": [ { "id": "id", "type": "string" }, { "id": "cpu", "type": "float64" } ]
                  } ],
                  "panels": [ {
                    "id": "p", "title": "P",
                    "layout": {
                      "direction": "row",
                      "children": [ {
                        "view": {
                          "id": "v", "type": "table", "table": "t",
                          "config": { "columns": [ { "ref": "cpu", "format": %s } ] }
                        }
                      } ]
                    }
                  } ]
                }
                """;
        accepts(template.formatted("\"0.0'%'\""));
        rejects(template.formatted("\"0.0'%\""), "unterminated quote");
        rejects(template.formatted("\"#,##0.00\"").replace("\"ref\": \"cpu\"", "\"ref\": \"id\""),
                "needs a numeric or timestamp column");
    }

    /** The error path names the column, so an author can find it in a document of any size. */
    @Test
    void theErrorPathPointsAtTheColumn() {
        final List<MetadataError> errors = errorsFor(doc("1.13", "cpu", "\"0.0'%\""));
        assertEquals(1, errors.size(), "expected exactly one error: " + errors);
        assertEquals("/panels/0/view/config/columns/0/format", errors.get(0).path());
    }

    /** Each error of {@code json} as {@code path: message}, pinning both and their order. */
    private List<String> described(final String json) {
        return errorsFor(json).stream().map(e -> e.path() + ": " + e.message()).toList();
    }

    @Test
    void anEnumeratedIntlOptionOutsideItsSetIsRefusedPerKey() {
        assertEquals(List.of(
                INTL + "signDisplay: must be one of [always, auto, exceptZero, negative, never]: sometimes",
                INTL + "currencySign: must be one of [accounting, standard]: loud",
                INTL + "roundingMode: must be one of [ceil, expand, floor, halfCeil, halfEven, halfExpand, "
                        + "halfFloor, halfTrunc, trunc]: up"),
                described(doc("1.13", "cpu", "{ \"intl\": { \"signDisplay\": \"sometimes\","
                        + " \"currencySign\": \"loud\", \"roundingMode\": \"up\" } }")));
    }

    @Test
    void aNonStringCurrencyUnitOrTimeZoneIsRefused() {
        assertEquals(List.of(INTL + "currency: not an ISO-4217 currency code: 5"),
                described(doc("1.13", "cpu", "{ \"intl\": { \"style\": \"currency\", \"currency\": 5 } }")));
        assertEquals(List.of(INTL + "unit: not a sanctioned ECMA-402 unit: 5"),
                described(doc("1.13", "cpu", "{ \"intl\": { \"style\": \"unit\", \"unit\": 5 } }")));
        assertEquals(List.of(INTL + "timeZone: not a known IANA time zone: 5"),
                described(doc("1.13", "when", "{ \"intl\": { \"timeZone\": 5 } }")));
    }

    @Test
    void aKnownCurrencyUnitAndTimeZoneAreAccepted() {
        accepts(doc("1.13", "cpu", "{ \"intl\": { \"style\": \"currency\", \"currency\": \"EUR\" } }"));
        accepts(doc("1.13", "cpu", "{ \"intl\": { \"style\": \"unit\", \"unit\": \"byte\" } }"));
        accepts(doc("1.13", "when", "{ \"intl\": { \"timeZone\": \"Europe/London\" } }"));
    }

    @Test
    void useGroupingIsABooleanOrOneOfItsStrings() {
        accepts(doc("1.13", "cpu", "{ \"intl\": { \"useGrouping\": false } }"));
        accepts(doc("1.13", "cpu", "{ \"intl\": { \"useGrouping\": \"min2\" } }"));
        assertEquals(List.of(INTL + "useGrouping: 'useGrouping' is a boolean or one of [always, auto, min2]"),
                described(doc("1.13", "cpu", "{ \"intl\": { \"useGrouping\": 2 } }")));
    }

    @Test
    void aNonNumericScaleIsRefused() {
        assertEquals(List.of(INTL + "scale: 'scale' is a number"),
                described(doc("1.13", "cpu", "{ \"intl\": { \"scale\": \"1000\" } }")));
    }

    @Test
    void anIntlFormatWithNoGrammarStopsAtTheRef() {
        // An unresolved ref leaves no grammar to check the options against, so the bogus option is not
        // also reported. Mutation: drop the `grammar == null` return → 'unknown number option: bogus' too.
        assertEquals(List.of("/panels/0/view/config/columns/0/ref: a column declaring a 'format' must reference "
                + "a declared column: nope"),
                described(doc("1.13", "nope", "{ \"intl\": { \"bogus\": 1 } }")));
    }

    @Test
    void anEmptyOrNonObjectIntlIsRefused() {
        for (final String intl : List.of("{}", "5")) {
            assertEquals(List.of("/panels/0/view/config/columns/0/format/intl: 'intl' requires a non-empty "
                    + "object of options"), described(doc("1.13", "cpu", "{ \"intl\": " + intl + " }")));
        }
    }
}
