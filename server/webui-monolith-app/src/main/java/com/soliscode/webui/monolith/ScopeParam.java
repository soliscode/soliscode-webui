/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.ScopeValues;
import com.soliscode.webui.metadata.ParamValues;

/**
 * A source table's declared param, as the UI-SERVER tier needs it at subscribe time (ADR-0035 §6, §7).
 *
 * <p>Publish has already checked that this declaration is well-formed. This is the other half, and the
 * ADR was corrected to say so: <strong>publish constrains the DECLARATION; the server validates the
 * VALUE.</strong> The only values a {@code client} param ever has are typed by a user long after
 * publish, so a constraint that is only checked at publish is not checked at all.
 *
 * @param id         the name a value travels under — what the client sends and the source receives
 * @param column     the column a row carries it in, and what a view param binds to; defaults to id
 * @param type       the declared scalar type, which the incoming value is coerced to
 * @param required   whether a subscription without it can exist at all
 * @param provenance where the value may come from: {@code client}, {@code literal} or {@code principal}
 * @param values     the enumeration the value must belong to, or empty for unconstrained
 * @param pattern    the regex the value must match, or null for unconstrained
 * @param literalValue a {@code literal} param's declared value, already coerced to {@link #type};
 *                     null for every other provenance, and for a {@code literal} declared below the
 *                     metadataVersion that defines the member (#187)
 */
public record ScopeParam(String id, String column, String type, boolean required,
        String provenance, List<String> values, @Nullable Pattern pattern, @Nullable Object literalValue) {

    /** A param whose value comes from the session and from nothing else (§6). */
    public static final String PROVENANCE_PRINCIPAL = "principal";

    /** A param whose value comes from the table DECLARATION and from nothing else (§6, #187). */
    public static final String PROVENANCE_LITERAL = "literal";


    /**
     * Copies {@code values} immutably.
     *
     * @throws NullPointerException if {@code id}, {@code column} or {@code values} is null
     */
    public ScopeParam {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(column, "column");
        values = List.copyOf(values);
    }

    /** Parse one declared param. Publish has already validated the shape; this reads it. */
    static ScopeParam of(final JsonNode node) {
        final String id = node.path("id").asText("");
        final List<String> enumeration = node.path("values").isArray()
                ? node.path("values").valueStream().map(JsonNode::asText).toList()
                : List.of();
        final String regex = node.path("pattern").asText("");
        final String type = node.path("type").asText("string");
        final String provenance = node.path("provenance").asText("client");
        // Coerced HERE, once, through the same `ParamValues.fromLiteral` publish validated it with.
        //
        // Not stored as text and re-coerced: that is exactly how `values` came to differ between the
        // two sides (`ScopeResolutionTest.aJsonNumericEntrySurvivesTheTextRoundTripItIsStoredThrough`)
        // — publish read `values: [1.0]` as a JSON number while this parse stored `asText()` and the
        // runtime coerced the STRING back, so publish approved an entry the runtime could never match.
        // One function on one node cannot disagree with itself.
        //
        // Null for a document below the fence, which is a real state and not a defensive one: such a
        // document's `value` is deliberately unread, so the param has nothing to inject and
        // `VirtualScopeChecks.alwaysPresent` must ask about the VALUE rather than the provenance.
        final Object literal = PROVENANCE_LITERAL.equals(provenance)
                ? ParamValues.fromLiteral(type, node.path("value"))
                : null;
        return new ScopeParam(id, node.path("column").asText(id), type,
                node.path("required").asBoolean(false), provenance, enumeration,
                regex.isEmpty() ? null : Pattern.compile(regex), literal);
    }

    /**
     * Value equality, because {@link Pattern} has IDENTITY equality.
     *
     * <p>A record's generated {@code equals} would make two parses of the same document unequal the
     * moment a param declares a {@code pattern} — and {@code VirtualTableCatalog.Compiled} carries
     * these, so {@code VirtualTableService.unchanged()} would answer false on every activation and
     * tear down and rebuild every virtual table (fencing their subscribers on the way) when nothing
     * had changed. Invisible in slice 5a, which serves none of these tables; live the moment 5b does.
     */
    @Override
    public boolean equals(final Object other) {
        if (!(other instanceof final ScopeParam that)) {
            return false;
        }
        return required == that.required && id.equals(that.id) && column.equals(that.column)
                && Objects.equals(type, that.type) && Objects.equals(provenance, that.provenance)
                && values.equals(that.values) && Objects.equals(regex(), that.regex())
                // The literal's VALUE is part of this param's identity (#187, MR design gate): a
                // pinned scope that changes must make `VirtualTableService.unchanged()` answer false,
                // or the table is not rebuilt and its subscribers are not fenced — they keep being
                // served the old scope. Omitting it here is the same defect as #119's, where widening
                // a value's type silently re-pointed every identity comparison on it.
                && Objects.equals(literalValue, that.literalValue);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, column, type, required, provenance, values, regex(), literalValue);
    }

    /** The pattern as its SOURCE, which is the part that carries meaning. */
    private @Nullable String regex() {
        return pattern == null ? null : pattern.pattern();
    }

    /**
     * Whether a client may supply this param's value at all (§6).
     *
     * <p>A {@code principal} param's value comes from the session; a {@code literal}'s comes from the
     * table declaration (#187). Neither is the caller's to choose, and a client-supplied value for
     * one is <b>rejected, not overridden</b> — silently preferring the declared value would hide a
     * client that believes it is choosing.
     *
     * <p><b>Unfenced</b>, unlike the {@code value} member itself. The convention this repo follows for
     * a rule that changes a previously-valid document's behaviour is to fence it (#223, #230), and the
     * convention is set aside here deliberately: the pre-#187 behaviour is a constraint the document
     * states and the server did not enforce, so fencing the refusal would preserve that for every
     * ≤1.20 document indefinitely. What breaks is a document that relied on {@code literal} behaving
     * as {@code client}, which is the bug.
     *
     * @return false for a {@code principal} or {@code literal} param, true for any other provenance
     */
    public boolean clientSuppliable() {
        return !PROVENANCE_PRINCIPAL.equals(provenance) && !PROVENANCE_LITERAL.equals(provenance);
    }

    /**
     * Coerce an incoming value to this param's DECLARED type, or null when it cannot be.
     *
     * <p>Delegates: the rule belongs to the module publish can reach, because publish must apply the
     * same one and cannot call into here (#138's shape). This is the WIRE path, which deliberately
     * takes the coercion without the JSON-kind check — a client sends a pid as the text `4821` for an
     * int64 param, so every value arrives as a string and a kind check here would refuse the ordinary
     * case. A null {@code raw} (a claim the session does not carry) coerces to null.
     *
     * @param raw the incoming value, usually the text the client sent; may be null
     * @return the value as {@link #type}'s carrier, or null if it is null or does not coerce
     */
    public @Nullable Object coerce(final @Nullable Object raw) {
        return ParamValues.coerce(type, raw);
    }

    /**
     * Whether {@code value} satisfies this param's declared constraints.
     *
     * <p><strong>Renamed from {@code permits(String)} on purpose.</strong> Widening the parameter to
     * {@code Object} would not have broken a single caller — {@code String.valueOf(x)} satisfies it
     * silently — so every one of the three would have gone on comparing a rendering while believing it
     * compared a value. The rename is what makes a missed call site a compile error instead of a
     * remembering exercise, which matters most at the virtual boundary, where a caller that forgot
     * would silently disagree with the resolver about what a source may see.
     *
     * <p>Checked against the value that ARRIVED, not against the declaration — which is the whole
     * point. A `values` enumeration or a `pattern` that publish merely confirmed to be well-formed
     * constrains nothing until something compares a real value to it.
     *
     * @param value the value already coerced to {@link #type}
     * @return true if it is one of {@link #values} (when any are declared) and matches {@link #pattern}
     *         (when one is declared)
     */
    public boolean permitsValue(final Object value) {
        if (!values.isEmpty() && values.stream().noneMatch(entry -> admits(entry, value))) {
            return false;
        }
        return pattern == null || pattern.matcher(text(value)).matches();
    }

    /**
     * Whether one declared `values` entry admits this value.
     *
     * <p>Both sides are COERCED and compared as values, for every type. Comparing the entry's text to
     * a rendering of the value was wrong in the same way #186 itself was wrong — two sides comparing
     * different spellings of one thing — and it made entries that publish cleanly unable to ever
     * match: `values: ["1"]` on a float64 param is a perfectly good declaration, but the value it
     * enumerates renders as `1.0`, so a text comparison never fired. The same held for `"1e0"`,
     * `"+1.0"`, a whitespace-padded entry, `[1.0]` on an int64 param, and `"TRUE"` on a bool.
     *
     * <p>Each of those is a silently dead enumeration member — the constraint quietly admits less than
     * the author wrote — and refusing them at publish would have been the wrong repair, because they
     * are all unambiguous about what they mean. Coercing both sides makes them mean it.
     */
    private boolean admits(final String entry, final Object value) {
        final Object coerced = ParamValues.coerce(type, entry);
        return coerced != null && ScopeValues.matches(value, coerced);
    }

    /**
     * The text a `pattern` is matched against.
     *
     * <p>`toPlainString()` for a decimal, NOT `String.valueOf`: the canonical `0.0000001` renders as
     * `1E-7` through `toString()` and `0.0000001` through `toPlainString()`, and leaving each caller to
     * pick would reintroduce the drift this typed signature exists to remove. Every other type is
     * unchanged from `String.valueOf` — said out loud because a rule pinned for one type of four is
     * half-pinned. A pattern on a numeric param therefore constrains the canonical form and not the
     * digits a client typed; an author who needs to constrain the spelling wants a `string` param.
     */
    private static String text(final Object value) {
        // Delegated, not duplicated (#187 MR review): publish checks a `literal`'s declared value
        // against the same pattern, so a second copy of this rule is a second answer to "what does
        // this pattern constrain" — the drift the javadoc above warns about, one module over.
        return ParamValues.constraintText(value);
    }
}
