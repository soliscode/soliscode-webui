package com.soliscode.webui.metadata;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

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

    /** The {@code record} view type — the only view that may declare params (ADR-0033 §1). */
    static final String RECORD_VIEW = "record";

    /** The consume reaction that writes params rather than overlaying the view's own data. */
    static final String PARAMETER_REACTION = "parameter";

    /** The hard cap on a control's choice list (ADR-0033 §2), mirrored by the client's clamp. */
    private static final int MAX_CHOICES = 1000;

    /**
     * The reactions that SCOPE a view's subscription (ADR-0033 §5). None of them may coexist with
     * {@code params}: two scoping mechanisms over one subscription have no defined composition, and
     * defining one would make the simple case pay for a combination nobody has asked for.
     */
    private static final Set<String> SCOPING_REACTIONS = Set.of("filter", "resubscribe");

    private ViewParams() {
    }

    /** A record view must bind a table that exists; without one it has nothing to show. */
    static void checkTable(final JsonNode view, final String base, final Set<String> tableIds,
            final BiConsumer<String, String> err) {
        final String table = view.path("table").asText("");
        if (table.isEmpty()) {
            err.accept(base + "/table", "a record view requires a 'table'");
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
            final Map<String, List<String>> tableKeys,
            final BiConsumer<String, String> err) {
        if (RECORD_VIEW.equals(type)) {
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
        // Params are valid on a `record` view and nowhere else (ADR-0033 §1). A param on a table view
        // would have to compose with that view's user filter, its search box and its link overlays;
        // restricting it makes those questions moot rather than answered-in-theory.
        if (!RECORD_VIEW.equals(type)) {
            err.accept(base + "/params", "only a record view may declare params");
            return;
        }
        if (!params.isObject() || params.isEmpty()) {
            err.accept(base + "/params", "params must be a non-empty object");
            return;
        }
        final String table = view.path("table").asText("");
        final Map<String, String> columns = tableColumns.get(table);
        final List<String> keys = tableKeys.get(table);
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
            final String name = entry.getKey();
            final String pbase = base + "/params/" + name;
            if (name.isEmpty()) {
                err.accept(base + "/params", "a param name must be a non-empty string");
                continue;
            }
            final String scopes = entry.getValue().path("scopes").asText("");
            if (scopes.isEmpty()) {
                err.accept(pbase + "/scopes", "a param requires a 'scopes' column");
                continue;
            }
            if (columns != null && !columns.containsKey(scopes)) {
                err.accept(pbase + "/scopes",
                        "column '" + scopes + "' not found on table '" + table + "'");
                continue;
            }
            // Two params on one column compose to `col = a AND col = b` — an unsatisfiable filter, so
            // the view would render its not-found state forever.
            final String already = scopedBy.putIfAbsent(scopes, name);
            if (already != null) {
                err.accept(pbase + "/scopes",
                        "column '" + scopes + "' is already scoped by param '" + already + "'");
            }
            checkControl(entry.getValue().path("control"), pbase + "/control", tableColumns, err);
        }
        for (final String key : keys) {
            if (!scopedBy.containsKey(key)) {
                err.accept(base + "/params",
                        "a record view must scope every key column; '" + key + "' is unscoped");
            }
        }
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
        for (final String field : new String[] {"value", "label"}) {
            final String column = from.path(field).asText("");
            if (column.isEmpty()) {
                err.accept(base + "/from/" + field, "a choice source requires a '" + field + "' column");
            } else if (columns != null && !columns.containsKey(column)) {
                err.accept(base + "/from/" + field,
                        "column '" + column + "' not found on table '" + table + "'");
            }
        }
        final JsonNode orderBy = from.path("orderBy");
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
        if (RECORD_VIEW.equals(type) && !PARAMETER_REACTION.equals(reaction)
                && knownReactions.contains(reaction)) {
            err.accept(rbase + "/reaction",
                    "a record view may only consume with the 'parameter' reaction");
            return;
        }
        if (SCOPING_REACTIONS.contains(reaction) && view.path("params").isObject()) {
            err.accept(rbase + "/reaction", "a view declaring params may not also consume with '"
                    + reaction + "': both scope the subscription");
        }
    }
}
