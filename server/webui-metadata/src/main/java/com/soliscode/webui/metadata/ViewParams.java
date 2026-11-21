/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The publish rules for a view's {@code params} — ADR-0033's view parameters, metadataVersion 1.11.
 *
 * <p>Its own class for the reason {@link ChromePins} and {@link ActionControls} are:
 * {@code MetadataValidator} is at its 2000-line Checkstyle cap, and a cohesive group of new rules is
 * exactly what the cap exists to push out.
 *
 * <p>Every rule here exists to make "a record view shows exactly ONE row" true by CONSTRUCTION rather
 * than by hope. A scope on a non-key column can legitimately match many rows, and a record view that
 * silently rendered the first of them would be a wrong answer that looks like a right one.
 */
final class ViewParams {

    /** The {@code record} view type — every key column scoped, exactly one row (ADR-0033 §1). */
    static final String RECORD_VIEW = "record";

    /**
     * The {@code table} view type, which may declare params from metadataVersion 1.15 (ADR-0035).
     *
     * <p>ADR-0033 restricted params to record views because the composition surface was empty by
     * construction — no user filter, no search box, no overlay reactions — and said so rather than
     * answering questions nobody had. §5 of that ADR then wrote the widening rule in advance: a param
     * scope is the view's BASE scope, and a user filter or the search box ANDs onto it and may never
     * widen past it. So this is the amendment §5 anticipated, not a rule being invented here.
     */
    static final String TABLE_VIEW = "table";

    /** The {@code form} view type, which may edit one row from metadataVersion 1.34 (ADR-0055 D7). */
    static final String FORM_VIEW = "form";

    /** The consume reaction that writes params rather than overlaying the view's own data. */
    static final String PARAMETER_REACTION = "parameter";

    /** Params on a view type other than {@code record} require this metadataVersion (ADR-0035). */
    private static final String TABLE_PARAMS_VERSION = "1.15";

    /** The hard cap on a control's choice list (ADR-0033 §2), mirrored by the client's clamp. */
    private static final int MAX_CHOICES = 1000;

    /** The minor from which a table view's param controls are checked at publish (#323). */
    private static final int TABLE_CONTROLS_MINOR = 26;

    /**
     * The reactions that SCOPE a view's subscription (ADR-0033 §5). None of them may coexist with
     * {@code params}: two scoping mechanisms over one subscription have no defined composition, and
     * defining one would make the simple case pay for a combination nobody has asked for.
     */
    private static final Set<String> SCOPING_REACTIONS = Set.of("filter", "resubscribe");

    private ViewParams() {
    }

    /**
     * The two rules a view owes a table that declares SOURCE params (ADR-0035 §7).
     *
     * <p>Both existed in the ADR and in neither the code nor a test: {@code MetadataValidator}
     * collected each table's declared params for exactly this and read them nowhere — slice-1 residue
     * of the kind slice 1 was rewritten to stop claiming. A rule that is described and not implemented
     * reads, from the outside, precisely like one that passes.
     *
     * @param declared the SOURCE params of the table this view binds, never null
     */
    static void checkSourceParams(final JsonNode view, final String base,
            final List<TableParams.Declared> declared, final String version,
            final BiConsumer<String, String> err) {
        if (declared.isEmpty()) {
            return;
        }
        final Set<String> scoped = new HashSet<>();
        for (final Map.Entry<String, JsonNode> entry : view.path("params").properties()) {
            final String scopes = entry.getValue().path("scopes").asText("");
            if (!scopes.isEmpty()) {
                scoped.add(scopes);
            }
        }
        checkNothingScopesAFixedParam(base, declared, scoped, version, err);
        // REQUIRED: a view that cannot supply a required param can never show anything — it would
        // mount UNSET forever, with nothing able to change it. That is the same failure as a record
        // view with no params, caught in the same place rather than discovered in a panel.
        for (final TableParams.Declared param : declared) {
            // Only a param a VIEW can supply. A `principal` param's value comes from the session and
            // a client-supplied one is REJECTED at subscribe (§6), so requiring a view param for it
            // would force authors to declare exactly what the server refuses — publish demanding one
            // thing while runtime forbids it, which is worse than either rule alone.
            if (param.required() && param.viewSuppliable() && !scoped.contains(param.column())) {
                err.accept(base + "/params", "the table's param '" + param.id()
                        + "' is required, so this view must declare a param scoping its column '"
                        + param.column() + "' — without one the subscription is never made");
            }
        }
        // CATEGORY: a link that FILTERS on a param column is asking the wrong channel for it. The
        // param says which data exists and the filter narrows data that already does, so filtering on
        // it narrows a scope the source was never told to load — reliably nothing, and silently.
        final Set<String> paramColumns = new HashSet<>();
        for (final TableParams.Declared param : declared) {
            paramColumns.add(param.column());
        }
        for (final JsonNode consume : view.path("linking").path("consumes")) {
            if (!SCOPING_REACTIONS.contains(consume.path("reaction").asText(""))) {
                continue;
            }
            for (final String field : fieldNames(consume)) {
                if (paramColumns.contains(field)) {
                    err.accept(base + "/linking", "'" + field + "' is a param of this view's table,"
                            + " so a '" + consume.path("reaction").asText("") + "' reaction cannot"
                            + " target it: a param says WHICH DATA EXISTS and a filter narrows data"
                            + " that already does. Use a 'parameter' reaction");
                }
            }
        }
    }

    private static Set<String> fieldNames(final JsonNode consume) {
        final Set<String> names = new HashSet<>();
        for (final Map.Entry<String, JsonNode> field : consume.path("fields").properties()) {
            names.add(field.getKey());
        }
        return names;
    }

    /**
     * A view may not scope a column whose param the client cannot supply (#187 MR review,
     * metadataVersion 1.21).
     *
     * <p>The gap this closes publishes clean and fails every scoped subscribe. A view param declares
     * which COLUMN it scopes and nothing refused it naming a {@code literal} or {@code principal}
     * param's column; the client, which does not see provenance, then sends the value as a source
     * param ({@code splitViewScope}), and the resolver rejects it because that value is not the
     * caller's to choose. Publish demanding one thing while runtime forbids it is worse than either
     * rule alone, and §6 already says which way it should go: such a document "is out of contract",
     * and these are "publish errors rather than runtime ones, because the document says statically
     * that they are wrong".
     *
     * <p>The {@code principal} half of this is a pre-existing hole of the same shape, closed here
     * because it is the same check — refusing one and not the other would leave the identical defect
     * one column over, which is how a rule enforced in two places comes to mean two things.
     *
     * <p><b>Fenced at 1.21</b>, and only because a publish refusal is the one kind of tightening this
     * repo cannot apply retroactively: for a BUNDLED document it is not an error, it is a server that
     * will not boot. Below the fence the subscribe-time refusal stands, which is the status quo plus a
     * message that names the real source.
     */
    private static void checkNothingScopesAFixedParam(final String base,
            final List<TableParams.Declared> declared, final Set<String> scoped,
            final String version, final BiConsumer<String, String> err) {
        if (MetadataVersions.below(version, 1, 21)) {
            return;
        }
        for (final TableParams.Declared param : declared) {
            if (!param.viewSuppliable() && scoped.contains(param.column())) {
                err.accept(base + "/params", "a view param scopes column '" + param.column()
                        + "', whose table param '" + param.id() + "' takes its value from "
                        + ("principal".equals(param.provenance())
                                ? "the session" : "the table declaration")
                        + " — a client may not supply one, so every subscribe this view makes would"
                        + " be rejected");
            }
        }
    }

    /**
     * A table view's params: each must scope a real column of its table, and that is the whole rule.
     *
     * <p>Deliberately NOT "every key column", which is the record view's contract. A listing scoped to
     * one directory scopes `dir` and leaves `path` free, and requiring both would forbid the listing.
     */
    private static void checkTableViewParams(final JsonNode view, final String base,
            final @Nullable Map<String, String> columns, final BiConsumer<String, String> err) {
        if (!view.path("params").isObject() || view.path("params").isEmpty()) {
            err.accept(base + "/params", "params must be a non-empty object");
            return;
        }
        if (columns == null) {
            return; // an unknown/virtual table — its columns are not statically known here
        }
        final Map<String, String> scopedBy = new HashMap<>();
        for (final Map.Entry<String, JsonNode> entry : view.path("params").properties()) {
            final String scopes = entry.getValue().path("scopes").asText("");
            if (scopes.isEmpty()) {
                err.accept(base + "/params/" + entry.getKey(), "a param requires 'scopes'");
                continue;
            }
            if (!columns.containsKey(scopes)) {
                err.accept(base + "/params/" + entry.getKey(),
                        "'scopes' must name a column of the view's table: " + scopes);
                continue;
            }
            // Two params scoping ONE column is unsatisfiable, and the record view already refuses it.
            // On a table view it is worse than unsatisfiable: as a source param the second write
            // simply overwrites the first, so the view silently scopes by whichever param the client
            // happened to send last.
            final String existing = scopedBy.putIfAbsent(scopes, entry.getKey());
            if (existing != null) {
                err.accept(base + "/params/" + entry.getKey(), "'" + scopes
                        + "' is already scoped by param '" + existing
                        + "': two params over one column cannot both be satisfied");
            }
        }
    }

    /**
     * A table view's param controls get the record view's {@link #checkControl} from 1.26 (#323).
     *
     * <p>A separate pass rather than a line in {@link #checkTableViewParams}, because that method
     * returns early for a virtual table (its columns are not statically known), and a control is
     * checked against the WHOLE table set, not the view's own table: skipping it there would leave a
     * virtual-table listing's control unchecked.
     *
     * <p><b>Fenced at 1.26</b> for the reason {@link #checkNothingScopesAFixedParam} is fenced: a new
     * publish refusal stops a bundled document from booting. Below the fence the client still renders
     * the control, and a bad choice table surfaces at runtime as a refused list.
     */
    private static void checkTableViewControls(final JsonNode view, final String base,
            final Map<String, Map<String, String>> tableColumns, final String version,
            final BiConsumer<String, String> err) {
        if (MetadataVersions.below(version, 1, TABLE_CONTROLS_MINOR)) {
            return;
        }
        for (final Map.Entry<String, JsonNode> entry : view.path("params").properties()) {
            checkControl(entry.getValue().path("control"),
                    base + "/params/" + entry.getKey() + "/control", tableColumns, err);
        }
    }

    private static boolean versionBelow(final String version) {
        return MetadataVersions.below(version, 1, 15);
    }

    /** A record view must bind a table that exists; without one it has nothing to show. */
    static void checkTable(final JsonNode view, final String base, final Set<String> tableIds,
            final BiConsumer<String, String> err) {
        final String table = view.path("table").asText("");
        if (table.isEmpty()) {
            err.accept(base + "/table", "a " + view.path("type").asText("record") + " view requires a 'table'");
        } else if (!tableIds.contains(table)) {
            err.accept(base + "/table", "unknown table: " + table);
        }
    }

    /**
     * Validate a view's {@code params} block. See the class comment for why each rule is here.
     *
     * @param view        the view node
     * @param base        its JSON-pointer base, for error paths
     * @param type        the view's declared type
     * @param tableColumns column id → type, per table; a null entry means virtual/unknown (no schema)
     * @param tableKeys   the declared key columns, per table
     * @param err         the error sink (path, message)
     */
    static void check(final JsonNode view, final String base, final String type,
            final Set<String> tableIds, final Map<String, Map<String, String>> tableColumns,
            final Map<String, List<String>> tableKeys, final String version,
            final BiConsumer<String, String> err) {
        final boolean formEditsRow = FORM_VIEW.equals(type) && !MetadataVersions.below(version, 1, 34)
                && view.path("params").isObject();
        if (RECORD_VIEW.equals(type) || formEditsRow) {
            checkTable(view, base, tableIds, err);
        }
        final JsonNode params = view.path("params");
        if (params.isMissingNode() || params.isNull()) {
            // A record view without params passes every rule below VACUOUSLY — the method returns
            // before the key coverage is ever checked — and mounts inert, showing its
            // "nothing selected" state forever with nothing able to change it. Publish accepting
            // metadata that cannot behave as the view type promises is the same shape as the
            // keyless-table case: a rule that cannot fail for the document that needs it most.
            if (RECORD_VIEW.equals(type)) {
                err.accept(base + "/params", "a record view must declare params");
            }
            return;
        }
        if (!mayDeclareParams(type, formEditsRow, version, base, err)) {
            return;
        }
        if (!params.isObject() || params.isEmpty()) {
            err.accept(base + "/params", "params must be a non-empty object");
            return;
        }
        final String table = view.path("table").asText("");
        final Map<String, String> columns = tableColumns.get(table);
        final List<String> keys = tableKeys.get(table);
        // "Every key column is scoped" is a RECORD-view rule — it is what makes "exactly one row" true
        // by construction. A table view scoped by a param is a LISTING: scoping `dir` and leaving
        // `path` free is the entire point, so carrying that rule across the widening would forbid the
        // case the widening exists for.
        if (TABLE_VIEW.equals(type)) {
            checkTableViewParams(view, base, columns, err);
            checkTableViewControls(view, base, tableColumns, version, err);
            return;
        }
        checkRecordParams(params, base, table, columns, keys, tableColumns, err);
    }

    /**
     * Params are valid on a {@code record} view, from 1.15 on a {@code table} view (ADR-0035), and from 1.34 on a
     * form that edits a row (ADR-0055 D7). The composition questions ADR-0033 declined to answer are answered in
     * its own §5: the param scope is the view's BASE scope, and a user filter or the search box ANDs onto it and
     * may never widen past it. Every other view type still has no defined answer, so it still refuses.
     */
    private static boolean mayDeclareParams(final String type, final boolean formEditsRow, final String version,
            final String base, final BiConsumer<String, String> err) {
        if (!RECORD_VIEW.equals(type) && !TABLE_VIEW.equals(type) && !formEditsRow) {
            err.accept(base + "/params", "only a record or table view may declare params (or, from 1.34, a form"
                    + " that edits a row)");
            return false;
        }
        if (TABLE_VIEW.equals(type) && versionBelow(version)) {
            err.accept(base + "/params", "params on a table view require metadataVersion "
                    + TABLE_PARAMS_VERSION + " or later (document declares " + version + ")");
            return false;
        }
        return true;
    }

    /**
     * A record view's params: each scopes a distinct declared column, and together they scope every key
     * column, which is what makes "exactly one row" true by construction.
     */
    private static void checkRecordParams(final JsonNode params, final String base, final String table,
            final @Nullable Map<String, String> columns, final @Nullable List<String> keys,
            final Map<String, Map<String, String>> tableColumns, final BiConsumer<String, String> err) {
        // A keyless table would satisfy "every key column is scoped" VACUOUSLY, which is the one way
        // this rule can pass while proving nothing.
        if (keys == null || keys.isEmpty()) {
            if (columns != null) {
                err.accept(base + "/params",
                        "a record view's table must declare a non-empty key: " + table);
            }
            return;
        }
        final Map<String, String> scopedBy = new HashMap<>(); // column -> the param scoping it
        for (final Map.Entry<String, JsonNode> entry : params.properties()) {
            recordParam(entry.getKey(), entry.getValue(), base, table, columns, scopedBy, tableColumns, err);
        }
        for (final String key : keys) {
            if (!scopedBy.containsKey(key)) {
                err.accept(base + "/params",
                        "a record view must scope every key column; '" + key + "' is unscoped");
            }
        }
    }

    /** One record-view param, recording the column it scopes in {@code scopedBy} (column → param). */
    private static void recordParam(final String name, final JsonNode param, final String base, final String table,
            final @Nullable Map<String, String> columns, final Map<String, String> scopedBy,
            final Map<String, Map<String, String>> tableColumns, final BiConsumer<String, String> err) {
        final String pbase = base + "/params/" + name;
        if (name.isEmpty()) {
            err.accept(base + "/params", "a param name must be a non-empty string");
            return;
        }
        final String scopes = param.path("scopes").asText("");
        if (scopes.isEmpty()) {
            err.accept(pbase + "/scopes", "a param requires a 'scopes' column");
            return;
        }
        if (columns != null && !columns.containsKey(scopes)) {
            err.accept(pbase + "/scopes",
                    "column '" + scopes + "' not found on table '" + table + "'");
            return;
        }
        // Two params on one column compose to `col = a AND col = b` — an unsatisfiable filter, so
        // the view would render its not-found state forever.
        final String already = scopedBy.putIfAbsent(scopes, name);
        if (already != null) {
            err.accept(pbase + "/scopes",
                    "column '" + scopes + "' is already scoped by param '" + already + "'");
        }
        checkControl(param.path("control"), pbase + "/control", tableColumns, err);
    }

    /**
     * A param's {@code control} (ADR-0033 §2, metadataVersion 1.12).
     *
     * <p>{@code orderBy} and {@code limit} are REQUIRED rather than optional-with-defaults, and the
     * limit is bounded: the choice list is a real subscription, the data layer has no column
     * projection so its rows arrive whole, and an unbounded list over a 10 000-row table is a
     * data-plane cost hidden inside a UI control. Requiring both makes that cost authored.
     */
    private static void checkControl(final JsonNode control, final String base,
            final Map<String, Map<String, String>> tableColumns,
            final BiConsumer<String, String> err) {
        if (control.isMissingNode() || control.isNull()) {
            return; // link-driven only, which is a legitimate panel
        }
        if (!control.isObject()) {
            err.accept(base, "a param control must be an object");
            return;
        }
        if (!"dropdown".equals(control.path("kind").asText(""))) {
            err.accept(base + "/kind", "a param control's kind must be 'dropdown'");
        }
        final JsonNode from = control.path("from");
        if (!from.isObject()) {
            err.accept(base + "/from", "a param control requires a 'from' choice source");
            return;
        }
        final String table = from.path("table").asText("");
        // The choice table need NOT be the view's own — a detail panel fed from a list table is the
        // normal case, and it is why this is checked against the whole table set rather than the view.
        final Map<String, String> columns = tableColumns.get(table);
        if (table.isEmpty() || !tableColumns.containsKey(table)) {
            err.accept(base + "/from/table", "unknown table: " + table);
            return;
        }
        checkChoiceColumns(from, base, table, columns, err);
        checkChoiceOrder(from.path("orderBy"), base, table, columns, err);
        final JsonNode limit = from.path("limit");
        // `canConvertToInt` BEFORE the range compare: `isIntegralNumber` is true of a BigInteger, and
        // `asInt()` narrows it — so `1e20` arrives as some small int and can land inside the bound
        // that exists to keep a UI control from opening an unbounded subscription.
        if (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.asInt() < 1 || limit.asInt() > MAX_CHOICES) {
            err.accept(base + "/from/limit",
                    "a choice source requires an integer 'limit' in 1.." + MAX_CHOICES);
        }
    }

    /** A choice source's {@code value} and {@code label}: each names a column of the choice table. */
    private static void checkChoiceColumns(final JsonNode from, final String base, final String table,
            final @Nullable Map<String, String> columns, final BiConsumer<String, String> err) {
        for (final String field : new String[] {"value", "label"}) {
            final String column = from.path(field).asText("");
            if (column.isEmpty()) {
                err.accept(base + "/from/" + field, "a choice source requires a '" + field + "' column");
            } else if (columns != null && !columns.containsKey(column)) {
                err.accept(base + "/from/" + field,
                        "column '" + column + "' not found on table '" + table + "'");
            }
        }
    }

    /** A choice source's {@code orderBy}: a declared column and an explicit direction (see checkControl). */
    private static void checkChoiceOrder(final JsonNode orderBy, final String base, final String table,
            final @Nullable Map<String, String> columns, final BiConsumer<String, String> err) {
        final String orderColumn = orderBy.path("column").asText("");
        if (!orderBy.isObject() || orderColumn.isEmpty()) {
            err.accept(base + "/from/orderBy", "a choice source requires an 'orderBy' {column, direction}");
        } else {
            if (columns != null && !columns.containsKey(orderColumn)) {
                err.accept(base + "/from/orderBy/column",
                        "column '" + orderColumn + "' not found on table '" + table + "'");
            }
            // `asText("asc")` would have supplied the default for a MISSING or null direction, so a
            // document carrying half the pair passed a rule that says it requires both — and passed
            // it by inventing the order, which is what decides WHICH rows a bounded list offers.
            final JsonNode direction = orderBy.path("direction");
            if (!direction.isTextual()
                    || (!"asc".equals(direction.asText()) && !"desc".equals(direction.asText()))) {
                err.accept(base + "/from/orderBy/direction", "direction must be 'asc' or 'desc'");
            }
        }
    }

    /**
     * A `parameter` rule's field map is param ← context-path: the same DIRECTION as any consume, in a
     * different NAMESPACE.
     *
     * <p>Checking its keys against the table's COLUMNS — which is what the shared field loop does for
     * every other reaction — would reject every correct rule whose param is not coincidentally also a
     * column name, and accept a wrong one whose param happens to be.
     */
    static void checkParamRef(final JsonNode view, final String key, final String rbase,
            final BiConsumer<String, String> err) {
        if (!view.path("params").path(key).isObject()) {
            err.accept(rbase + "/fields",
                    "a parameter reaction must name a declared param; '" + key + "' is not one");
        }
    }

    /**
     * A {@code parameter} rule must map EVERY declared param — the other half of ADR-0033's atomicity.
     *
     * <p>The all-or-none rule in the reaction covers the fields one rule names; it says nothing about
     * the params that rule leaves alone. A rule mapping only {@code pid} on a view keyed by
     * {@code (pid, startTime)} would update one half of the key and keep the other from whatever was
     * there before — a subscription scoped to a composite key assembled from two different contexts,
     * which is a record that never existed. Making the partial rule unpublishable is what lets the
     * runtime treat an arriving write as a whole answer rather than a patch.
     */
    static void checkParamCoverage(final JsonNode view, final JsonNode fields, final String rbase,
            final BiConsumer<String, String> err) {
        final JsonNode params = view.path("params");
        if (!params.isObject()) {
            return; // no params: `checkParamRef` already rejected every key in this rule
        }
        for (final Iterator<String> names = params.fieldNames(); names.hasNext();) {
            final String name = names.next();
            if (!fields.has(name)) {
                err.accept(rbase + "/fields",
                        "a parameter reaction must map every declared param; '" + name
                                + "' is missing");
            }
        }
    }

    /**
     * The two reaction rules a VIEW imposes on its consume rules (ADR-0033 §4/§5).
     *
     * <p>Both are about one subscription having one scope. A record view scoped by {@code filter} or
     * {@code resubscribe} as well as by its params has two mechanisms aimed at the same thing with no
     * defined composition; {@code highlight} on a record view presupposes a selection it does not
     * have. And {@code params} beside a scoping reaction is the same collision on any view type,
     * which is why the second check is not conditioned on {@code record} — it has to survive params
     * being widened to other view types.
     */
    static void checkReaction(final JsonNode view, final String reaction, final String rbase,
            final Set<String> knownReactions, final BiConsumer<String, String> err) {
        final String type = view.path("type").asText("");
        // A form that edits a row is a one-row view like a record view (ADR-0055 D7).
        final boolean oneRow = RECORD_VIEW.equals(type) || (FORM_VIEW.equals(type) && view.path("params").isObject());
        if (oneRow && !PARAMETER_REACTION.equals(reaction) && knownReactions.contains(reaction)) {
            err.accept(rbase + "/reaction",
                    "a " + type + " view may only consume with the 'parameter' reaction");
            return;
        }
        if (SCOPING_REACTIONS.contains(reaction) && view.path("params").isObject()) {
            err.accept(rbase + "/reaction", "a view declaring params may not also consume with '"
                    + reaction + "': both scope the subscription");
        }
    }
}
