package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.soliscode.webui.common.field.FieldMap;

/**
 * What a scope on a served virtual table MEANS, as one value per activation (ADR-0035 §5, slice 5b).
 *
 * <p>Two jobs, and they are the same knowledge seen twice:
 *
 * <ul>
 *   <li><b>validate</b> a subscription's scope — every value it sends an input must satisfy that
 *       input's own {@code values}/{@code pattern}, at every boundary of the chain. Translated
 *       demand does not pass back through the source-side resolver, so a virtual param with no
 *       constraint feeding a constrained one would WIDEN it: the client supplies a value the virtual
 *       table permits and the source's own declaration forbids;</li>
 *   <li><b>be comparable</b>, so an activation can tell whether what a live subscription agreed to
 *       still holds.</li>
 * </ul>
 *
 * <p>The comparable form is the CANONICAL COMPOSED PHYSICAL MAPPING, and getting that wrong is the
 * defect the design gate found three times. It is not the output schema, and not the compiled spec
 * either: changing {@code {dir: ref "folder"}} to {@code {dir: ref "tenant"}} leaves the own params,
 * the target declarations, the literals and the fully-literal scopes all equal while changing the
 * demand of every scoped subscription. So the contract records, for each physical table a virtual
 * table reaches, each of its params supplied by either a typed literal or <em>the id of the virtual
 * param that supplies it after full composition</em> — the {@code ref} EDGE, not merely its
 * existence — together with every target declaration met on the way, because a source constraint can
 * tighten while all else compares equal.
 */
record VirtualScopeContract(Map<String, Table> byTable) {

    /**
     * One served table's whole contract: what it reaches, AND what it declares.
     *
     * <p>The own params belong here even though nothing downstream reads them, because
     * {@code ScopeResolver} does — it validates a client's value against THIS table's
     * `values`/`pattern` before anything is translated. Tightening one changes what a subscription
     * may hold while leaving the output schema and every reached target identical, so a contract
     * that recorded only what it reaches would fence nobody for a change in what it accepts.
     */
    record Table(List<ScopeParam> own, Set<Reached> reached) {

        Table {
            own = List.copyOf(own);
            reached = Set.copyOf(reached);
        }
    }

    /**
     * One physical param a virtual table reaches, and how.
     *
     * @param table    the physical table
     * @param param    its param
     * @param literal  the value pinned to it, or null when a {@code ref} supplies it
     * @param fromParam the virtual param supplying it after full composition, or null for a literal
     * @param declared the target's own declaration — a constraint here can tighten on its own
     */
    record Reached(String table, String param, Object literal, String fromParam, ScopeParam declared) {
    }

    VirtualScopeContract {
        byTable = Map.copyOf(byTable);
    }

    /** One served table's whole contract — what it reaches AND what it declares. */
    Table of(final String tableId) {
        return byTable.getOrDefault(tableId, new Table(List.of(), Set.of()));
    }

    /** What one served table reaches, or empty when it reaches no scope at all. */
    Set<Reached> reached(final String tableId) {
        return of(tableId).reached();
    }

    /**
     * Why {@code scope} cannot be carried from {@code tableId} to its inputs, or null when it can.
     *
     * <p>Checked against the TARGET's declaration at every boundary, which is the whole point: the
     * virtual table's own resolver has already applied ITS constraints, and those may be looser.
     */
    String refuse(final String tableId, final FieldMap scope) {
        for (final Reached reached : reached(tableId)) {
            if (reached.fromParam() == null || !scope.has(reached.fromParam())) {
                continue;   // a literal was checked at compile time; an absent optional sends nothing
            }
            final Object value = scope.get(reached.fromParam());
            if (!reached.declared().permits(String.valueOf(value))) {
                return "param '" + reached.fromParam() + "' carries a value that '" + reached.table()
                        + "' does not permit for its own param '" + reached.param() + "'";
            }
        }
        return null;
    }

    /**
     * Compose the contract of every SERVED virtual table.
     *
     * @param served    the served virtual tables' compiled mappings, by id
     * @param paramsOf  any table's declared params
     * @param physical  the physical table ids
     */
    static VirtualScopeContract compose(final Map<String, VirtualTableCatalog.Compiled> served,
            final Function<String, List<ScopeParam>> paramsOf, final Set<String> physical) {
        final Map<String, Table> byTable = new LinkedHashMap<>();
        served.forEach((id, compiled) -> byTable.put(id, new Table(compiled.params(),
                reach(id, served, paramsOf, physical, new LinkedHashSet<>()))));
        return new VirtualScopeContract(byTable);
    }

    /** Everything {@code table} reaches, with each virtual param id carried through the chain. */
    private static Set<Reached> reach(final String table,
            final Map<String, VirtualTableCatalog.Compiled> served,
            final Function<String, List<ScopeParam>> paramsOf, final Set<String> physical,
            final Set<String> visiting) {
        final VirtualTableCatalog.Compiled compiled = served.get(table);
        if (compiled == null || !visiting.add(table)) {
            return Set.of();   // physical, unserved, or a cycle the parser already refuses
        }
        final VirtualScopes.ScopedVirtualTable mapping = compiled.scopes();
        final Set<Reached> reached = new LinkedHashSet<>();
        // A virtual input with NO map is still descended into. It declares no params of its own —
        // slice 5a refuses a map that leaves an input param unsupplied — so everything it reaches is
        // pinned to a literal, and it reaches that whether or not anything above names it.
        // Descending only through the map drops a literal-pinned intermediate out of the contract
        // entirely, and a change to its pin then fences nobody.
        compiled.immediateInputs().stream()
                .filter(input -> !mapping.byInput().containsKey(input))
                .forEach(input -> reached.addAll(reach(input, served, paramsOf, physical, visiting)));
        mapping.byInput().forEach((input, supplied) -> supplied.forEach((paramId, value) -> {
            final ScopeParam declared = declaredParam(paramsOf.apply(input), paramId);
            if (declared == null) {
                return;   // reconcile already refused a map naming a param the input does not have
            }
            if (physical.contains(input)) {
                reached.add(new Reached(input, paramId, value.literal(), value.ref(), declared));
            } else {
                // A virtual input COMPOSES: everything it reaches is reached from here too, with the
                // ref edges re-pointed at THIS table's params. A literal ends that chain.
                reach(input, served, paramsOf, physical, visiting).forEach(deeper ->
                        reached.add(compose(deeper, paramId, value)));
            }
        }));
        visiting.remove(table);
        return reached;
    }

    /** One level of composition: an inner edge re-pointed at the outer table's param, or pinned. */
    private static Reached compose(final Reached inner, final String outerParam,
            final VirtualScopes.Supplied outerValue) {
        if (!outerParam.equals(inner.fromParam())) {
            return inner;   // the inner edge is fed by a different param of the intermediate table
        }
        return outerValue.literal() != null
                ? new Reached(inner.table(), inner.param(), outerValue.literal(), null, inner.declared())
                : new Reached(inner.table(), inner.param(), null, outerValue.ref(), inner.declared());
    }

    private static ScopeParam declaredParam(final List<ScopeParam> params, final String id) {
        return new ArrayList<>(params).stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
    }
}
