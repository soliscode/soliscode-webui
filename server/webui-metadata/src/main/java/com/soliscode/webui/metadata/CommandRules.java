/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.DecimalValues;

/**
 * The command declaration rules that both gates a command crosses enforce (#313): publish
 * ({@code MetadataValidator}, reporting every error) and the catalog compile that activation and boot run
 * ({@code CommandCatalog.compile}, throwing on the first). One copy, so the two cannot drift: before
 * this, 13 kinds of declaration published cleanly and then stopped the monolith at boot, or left a
 * hot-swapped document running the previous catalog.
 *
 * <p>Each rule reads the document as the compile does (Jackson {@code asText("")}, a JSON {@code null}
 * as absent), so every document that published and compiled before still does, to the same catalog,
 * but for (1). What changes:
 * <ol>
 *   <li>a non-empty OBJECT {@code params} is refused at both gates. Publish never checked its entries
 *       (it reads {@code params} only as an array), so a bad entry published and then failed the
 *       compile, and a valid one compiled into a validator no client fills (the client reads only an
 *       array). {@code {}} or a scalar stays "no params" at both, as it always compiled;</li>
 *   <li>a floating bound past the double range ({@code 1e400}) is a publish error, where it made the
 *       compile throw;</li>
 *   <li>the compile also refuses a non-integer {@code timeoutMs} ({@code "5000"}), which it used to
 *       coerce and publish already refused.</li>
 * </ol>
 * A bound on an int64 or decimal param may be the exact string form (#320, doc 07 §Commands): the
 * client's own pattern, at most {@link #MAX_BOUND_TEXT} characters, converted by {@link #boundValue}, the
 * one conversion the compile also uses.
 * Ids, sources and param types stay with the validator's own rules: a command with a blank or unknown
 * source gets no adapter-group error, and a param with no id or an unknown type or {@code items} gets no
 * further checks here. The pinning fixture is
 * {@code metadata/vectors/command-compile/cases.json}, run against both gates by
 * {@code CommandCompileVectorTest}.
 *
 * <p>From 1.34 a param may declare {@code visibleWhen}, {@code requiredWhen} and {@code enabledWhen}
 * (ADR-0055 D4); {@link ParamRules} holds those rules, and below 1.34 any of the keys is refused.
 *
 * <p>From 1.29 a command's {@code refreshes} names the snapshot tables a successful result makes stale
 * (#316, doc 07 §A command's {@code refreshes}): each entry a distinct non-blank string naming a SOURCE
 * table whose feed is {@code snapshot} and whose source is in the command source's adapter group. Below
 * 1.29 the key is ignored at both gates, and {@link #refreshResolver} resolves no pairs.
 */
public final class CommandRules {

    /** A command param's type (the validator's PARAM_TYPES check reads this). */
    static final Set<String> PARAM_TYPES =
            Set.of("string", "decimal", "int64", "float64", "bool", "timestamp", "enum", "list");
    /** A command param's element scalar types, also the valid {@code items} of a {@code list} param (#67). */
    static final Set<String> LIST_ITEM_TYPES =
            Set.of("string", "decimal", "int64", "float64", "bool", "timestamp", "enum");
    /** The longest exact-string bound: the size of number token Jackson accepts (doc 07 §Commands, #320). */
    static final int MAX_BOUND_TEXT = 1000;
    private static final Set<String> NUMERIC = Set.of("int64", "float64", "decimal");
    // The client's own INT_RE / DECIMAL_RE (field-contract.ts), matched over the WHOLE string, ASCII only
    // (`[0-9]`, not `\d`): Java's find() would accept a trailing newline, and new BigDecimal alone accepts
    // `+5`, `1e3`, `.5`, `5.` and non-ASCII digits, none of which the client reads.
    private static final Pattern INT_TEXT = Pattern.compile("-?[0-9]+");
    private static final Pattern DECIMAL_TEXT = Pattern.compile("-?[0-9]+(\\.[0-9]+)?");

    /** The first metadataVersion that reads a command's {@code refreshes} (#316). */
    private static final int REFRESHES_MINOR = 29;

    private CommandRules() { }

    /**
     * A table a successful command re-reads, resolved to the source that serves it (#316).
     *
     * @param sourceId the table's declared {@code source}, or empty if the table declares none
     * @param tableId  the table's id, as the command's {@code refreshes} entry names it
     */
    public record Refresh(String sourceId, String tableId) { }

    /**
     * Resolve each command's {@code refreshes} to {@link Refresh} pairs, for the compile. Assumes
     * {@link #check} passed; an entry it would refuse is skipped rather than guessed at. Empty below 1.29,
     * whatever the key holds, so an older document's {@code refreshes} has no effect at runtime.
     *
     * @param root the whole Application Definition document
     * @return a function from one {@code commands[]} entry to its refreshes: each declared table its
     *     {@code refreshes} names, once, in the order listed, skipping an entry that names no declared table;
     *     it returns an empty list for every command when the document is below 1.29
     */
    public static Function<JsonNode, List<Refresh>> refreshResolver(final JsonNode root) {
        if (!refreshesApply(root)) {
            return command -> List.of();
        }
        final Map<String, JsonNode> tables = tablesById(root);
        return command -> {
            final List<Refresh> out = new ArrayList<>();
            final Set<String> seen = new LinkedHashSet<>();
            for (final JsonNode entry : command.path("refreshes")) {
                final JsonNode table = entry.isTextual() ? tables.get(entry.asText()) : null;
                if (table != null && seen.add(entry.asText())) {
                    out.add(new Refresh(table.path("source").asText(""), entry.asText()));
                }
            }
            return List.copyOf(out);
        };
    }

    private static boolean refreshesApply(final JsonNode root) {
        return !MetadataVersions.below(root.path("metadataVersion").asText(""), 1, REFRESHES_MINOR);
    }

    /** Tables by id, last wins (a duplicate id is the validator's own error). */
    private static Map<String, JsonNode> tablesById(final JsonNode root) {
        final Map<String, JsonNode> tables = new HashMap<>();
        for (final JsonNode table : root.path("tables")) {
            final String id = table.path("id").asText("");
            if (!id.isEmpty()) {
                tables.put(id, table);
            }
        }
        return tables;
    }

    /**
     * Report every rule violation in {@code root}'s {@code commands[]} as {@code (JSON pointer, message)}.
     *
     * @param root the whole Application Definition document
     * @param err  receives each violation as (JSON-pointer path, message)
     */
    public static void check(final JsonNode root, final BiConsumer<String, String> err) {
        final Map<String, String> groupBySource = new HashMap<>();
        for (final JsonNode source : root.path("dataSources")) {
            final String id = source.path("id").asText("");
            if (!id.isEmpty()) {
                groupBySource.put(id, source.path("adapterGroup").asText("")); // last wins, as the compile reads it
            }
        }
        final Map<String, JsonNode> tables = refreshesApply(root) ? tablesById(root) : null;
        final JsonNode commands = root.path("commands");
        final boolean rulesApply = ParamRules.apply(root);
        for (int i = 0; commands.isArray() && i < commands.size(); i++) {
            command(commands.get(i), "/commands/" + i, groupBySource, err);
            if (commands.get(i).path("params").isArray()) {
                ParamRules.check(commands.get(i).path("id").asText(""), commands.get(i).path("params"),
                        "/commands/" + i, rulesApply, err);
            }
            if (tables != null) {
                refreshes(commands.get(i), "/commands/" + i, groupBySource, tables, err);
            }
        }
    }

    /** The {@code refreshes} rules (1.29, #316); see the class javadoc. */
    private static void refreshes(final JsonNode command, final String base, final Map<String, String> groupBySource,
            final Map<String, JsonNode> tables, final BiConsumer<String, String> err) {
        final JsonNode refreshes = command.get("refreshes");
        if (refreshes == null || refreshes.isNull()) {
            return;
        }
        final String id = command.path("id").asText("");
        final String rbase = base + "/refreshes";
        if (!refreshes.isArray()) {
            err.accept(rbase, "command '" + id + "' 'refreshes' must be an array of table ids");
            return;
        }
        // The command's own group; blank or unknown is reported above or by the validator, and then
        // there is no group to compare a table's against.
        final String group = groupBySource.getOrDefault(command.path("source").asText(""), "");
        final Set<String> seen = new HashSet<>();
        for (int j = 0; j < refreshes.size(); j++) {
            refresh(id, refreshes.get(j), rbase + "/" + j, group, seen, groupBySource, tables, err);
        }
    }

    /** One {@code refreshes} entry: a distinct declared snapshot SOURCE table in the command's group. */
    private static void refresh(final String id, final JsonNode entry, final String ebase, final String group,
            final Set<String> seen, final Map<String, String> groupBySource, final Map<String, JsonNode> tables,
            final BiConsumer<String, String> err) {
        if (!entry.isTextual() || entry.asText().isBlank()) {
            err.accept(ebase, "command '" + id + "' 'refreshes' entry must be a table id");
            return;
        }
        final String tableId = entry.asText();
        if (!seen.add(tableId)) {
            err.accept(ebase, "command '" + id + "' refreshes table '" + tableId + "' twice");
            return;
        }
        final JsonNode table = tables.get(tableId);
        if (table == null) {
            err.accept(ebase, "command '" + id + "' refreshes unknown table '" + tableId + "'");
            return;
        }
        final String type = table.path("type").asText("");
        if ("virtual".equals(type)) {
            err.accept(ebase, "command '" + id + "' refreshes virtual table '" + tableId
                    + "', which has no materialisation of its own: name its source tables");
            return;
        }
        if (!"source".equals(type)) {
            return; // an unknown table type is the validator's own error
        }
        if (!DeclaredFeed.of(table).isPull()) {
            err.accept(ebase, "command '" + id + "' refreshes table '" + tableId
                    + "', whose mode is not 'snapshot': its source pushes it, so there is nothing to re-read");
            return;
        }
        refreshGroup(id, tableId, table.path("source").asText(""), ebase, group, groupBySource, err);
    }

    /** A refreshed table's source runs in the command's adapter group, where the re-read is executed. */
    private static void refreshGroup(final String id, final String tableId, final String tableSource,
            final String ebase, final String group, final Map<String, String> groupBySource,
            final BiConsumer<String, String> err) {
        if (group.isBlank() || !groupBySource.containsKey(tableSource)) {
            return; // a blank or unknown table source is the validator's own error
        }
        final String tableGroup = groupBySource.get(tableSource);
        if (tableGroup.isBlank()) {
            err.accept(ebase, "command '" + id + "' refreshes table '" + tableId + "', whose source '"
                    + tableSource + "' has no adapter group, so it never starts on the host that executes "
                    + "the command");
        } else if (!group.equals(tableGroup)) {
            err.accept(ebase, "command '" + id + "' refreshes table '" + tableId + "', whose source '"
                    + tableSource + "' is in adapter group '" + tableGroup + "', not the command's '" + group
                    + "': the re-read runs on the host that executes the command");
        }
    }

    private static void command(final JsonNode command, final String base, final Map<String, String> groupBySource,
            final BiConsumer<String, String> err) {
        final String id = command.path("id").asText("");
        final String source = command.path("source").asText("");
        final JsonNode timeout = command.path("timeoutMs");
        if (!timeout.isInt() && !timeout.isLong()) {
            err.accept(base + "/timeoutMs", "command requires an integer 'timeoutMs'");
        } else if (timeout.asLong() <= 0) {
            err.accept(base + "/timeoutMs", "command '" + id + "' requires a positive timeoutMs");
        }
        // A command is routed to its source's adapter group (CommandRouter → CommandClient.send); with none
        // there is nowhere to send it. A blank or unknown source is the validator's own error.
        if (!source.isBlank() && groupBySource.containsKey(source) && groupBySource.get(source).isBlank()) {
            err.accept(base + "/source", "command '" + id + "' source '" + source + "' has no adapterGroup");
        }
        final JsonNode params = command.path("params");
        if (params.isObject() && !params.isEmpty()) {
            err.accept(base + "/params", "command '" + id + "' 'params' must be an array");
            return;
        }
        final Set<String> paramIds = new HashSet<>();
        for (int j = 0; params.isArray() && j < params.size(); j++) {
            final JsonNode param = params.get(j);
            final String pbase = base + "/params/" + j;
            final String pid = param.path("id").asText("");
            if (!pid.isEmpty() && !paramIds.add(pid)) {
                err.accept(pbase + "/id", "command '" + id + "' has duplicate param id: " + pid);
            }
            param(id, pid, param, pbase, err);
        }
    }

    private static void param(final String commandId, final String id, final JsonNode param, final String base,
            final BiConsumer<String, String> err) {
        // A param the validator refuses for its id or type is not checked further (the compile refuses it too).
        final String type = param.path("type").asText("");
        final String scalar = "list".equals(type) ? param.path("items").asText("") : type;
        final boolean known = PARAM_TYPES.contains(type)
                && (!"list".equals(type) || LIST_ITEM_TYPES.contains(scalar));
        if (id.isEmpty() || !known) {
            return;
        }
        for (final String field : new String[] {"required", "sensitive"}) {
            final JsonNode value = param.get(field);
            if (value != null && !value.isNull() && !value.isBoolean()) {
                err.accept(base + "/" + field, "command '" + commandId + "' param '" + id + "' field '" + field
                        + "' must be a boolean");
            }
        }
        // A list param's elements are checked as its `items` type, with the list's own values and bounds
        // (CommandCatalog.compileParam).
        if ("enum".equals(scalar)) {
            enumValues(commandId, id, param, base, err);
        }
        final BigDecimal minimum = bound(commandId, id, param, "minimum", scalar, base, err);
        final BigDecimal maximum = bound(commandId, id, param, "maximum", scalar, base, err);
        if (minimum != null && maximum != null && minimum.compareTo(maximum) > 0) {
            err.accept(base + "/minimum", "command '" + commandId + "' param '" + id + "' has minimum > maximum");
        }
    }

    /** An enum param's (or an enum list's) {@code values}: non-empty, and every one a string. */
    private static void enumValues(final String commandId, final String id, final JsonNode param, final String base,
            final BiConsumer<String, String> err) {
        boolean any = false;
        for (final JsonNode value : param.path("values")) {
            any = true;
            if (!value.isTextual()) {
                err.accept(base + "/values", "command '" + commandId + "' enum param '" + id
                        + "' values must be strings");
                break;
            }
        }
        if (!any) {
            err.accept(base + "/values", "command '" + commandId + "' enum param '" + id
                    + "' requires non-empty 'values'");
        }
    }

    /** @return the bound's value, or null when it is absent or was refused (already reported). */
    private static @Nullable BigDecimal bound(final String commandId, final String id, final JsonNode param,
            final String field, final String scalar, final String base, final BiConsumer<String, String> err) {
        final JsonNode value = param.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        final String where = "command '" + commandId + "' param '" + id + "' field '" + field + "'";
        if (!NUMERIC.contains(scalar)) {
            err.accept(base + "/" + field, where + " applies only to numeric types");
            return null;
        }
        if (value.isTextual() && ("int64".equals(scalar) || "decimal".equals(scalar))) {
            // The exact form (#320): only the client's own pattern, and bounded before it is parsed.
            final Pattern form = "int64".equals(scalar) ? INT_TEXT : DECIMAL_TEXT;
            if (value.asText().length() > MAX_BOUND_TEXT || !form.matcher(value.asText()).matches()) {
                err.accept(base + "/" + field, where + " as a string must be an exact " + scalar + " ("
                        + ("int64".equals(scalar) ? "-?digits" : "-?digits[.digits]") + ", at most "
                        + MAX_BOUND_TEXT + " characters)");
                return null;
            }
            return boundValue(value);
        }
        if (!value.isNumber()) {
            err.accept(base + "/" + field, where + " must be a number");
            return null;
        }
        // A double past its range parses as Infinity, and decimalValue() would throw. Only a FLOATING
        // number: a 400-digit integer is a BigIntegerNode, exact, and compiles.
        if (value.isFloatingPointNumber() && !Double.isFinite(value.doubleValue())) {
            err.accept(base + "/" + field, where + " must be a finite number");
            return null;
        }
        return boundValue(value);
    }

    /**
     * A bound's value, the ONE conversion both gates use (#320): an exact string through
     * {@link DecimalValues#parseBounded}, a number through {@code decimalValue()}. Meant for a bound
     * {@link #check} accepted. The compile also reaches it for the one param the rules skip that it does
     * not refuse first, an empty id: a malformed string there reads as null ({@code parseBounded}) and the
     * compile then fails on the id itself ({@code ParamValidator}: "param id must not be blank"); a
     * non-finite number throws first, also an IllegalArgumentException. Either way it fails closed.
     *
     * @param value a bound's JSON node, a string or a number
     * @return the value, or null for a string that is not an exact number within the length cap
     * @throws IllegalArgumentException for a non-finite number
     */
    public static @Nullable BigDecimal boundValue(final JsonNode value) {
        return value.isTextual() ? DecimalValues.parseBounded(value.asText(), MAX_BOUND_TEXT) : value.decimalValue();
    }
}
