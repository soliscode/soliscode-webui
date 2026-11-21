/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.TableScope;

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
record VirtualScopeContract(Map<String, Table> byTable, Set<String> paramsDeclared) {

    /**
     * One served table's whole contract: what it reaches, AND what it declares.
     *
     * <p>The own params belong here even though nothing downstream reads them, because
     * {@code ScopeResolver} does — it validates a client's value against THIS table's
     * `values`/`pattern` before anything is translated. Tightening one changes what a subscription
     * may hold while leaving the output schema and every reached target identical, so a contract
     * that recorded only what it reaches would fence nobody for a change in what it accepts.
     *
     * @param closure the transitive PHYSICAL source set — what a subscription materialises
     * @param inputs  every table this pipeline reads, physical sources AND intermediate virtual
     *                tables. A superset of {@code closure}, and the set the SUBSCRIBE role gate
     *                walks (#203): {@code closure} drops the intermediates by construction, so a
     *                {@code requiredRoles} on one would gate nothing — the inert declaration #203
     *                exists to abolish, one layer up. Nothing else reads this: the read set wants
     *                the physical closure, because an intermediate materialises no rows of its own.
     */
    record Table(List<ScopeParam> own, Set<Reached> reached, Set<String> closure, Set<String> inputs) {

        Table {
            own = List.copyOf(own);
            reached = Set.copyOf(reached);
            closure = Set.copyOf(closure);
            inputs = Set.copyOf(inputs);
        }

        /**
         * Equality over what a scope MEANS, which is not the same as what the records hold.
         *
         * <p>A route's LABEL is not part of the meaning. The path exists so two routes to one
         * physical table stay two scopes — the partition matters — but the ids it is spelled from do
         * not: renaming an intermediate from `l` to `left` leaves `physicalScopes` and `refuse`
         * returning exactly what they did. Comparing the raw records would fence every subscriber of
         * the table above for a rename, and a fence drops them all. So the comparison is over the
         * PARTITION into routes, with the labels projected out.
         *
         * <p><strong>The CLOSURE and the INPUTS are projected out for the same reason</strong>
         * (slice 5c-ii). They are on this record because the read set and the role gate need them
         * and they must come from the same value as the routes rather than a second volatile field —
         * but swapping one unscoped source for another does not change what a SCOPE means, and a
         * pipeline that reads different sources is a pipeline change the schema path already owns.
         *
         * <p>Since #203 that argument has a KNOWN EDGE, recorded here rather than left to be
         * rediscovered: the inputs are now an AUTHORIZATION input, and they are the one field this
         * comparison ignores. A republish that re-points a virtual table at a differently-gated
         * source with a byte-identical output schema therefore fences nobody, and the role sweep
         * goes on authorizing live subscriptions against the closure they committed to. Doc 09 asks
         * for the sweep on a ROLE change and this is a DOCUMENT change, so it is within spec, and
         * production reach is one activation per boot — but it is a gap, not a property. See the
         * follow-up, #233, referenced from {@code ResourceAuthorizer.canRead} too.
         */
        @Override
        public boolean equals(final Object other) {
            return other instanceof final Table that
                    && own.equals(that.own) && routes().equals(that.routes());
        }

        @Override
        public int hashCode() {
            return Objects.hash(own, routes());
        }

        /** The reached set as a set of GROUPS — one per route — each stripped of its label. */
        private Set<Set<Reached>> routes() {
            final Map<String, Set<Reached>> byRoute = new LinkedHashMap<>();
            reached.forEach(one -> byRoute
                    .computeIfAbsent(one.scopeKey(), r -> new LinkedHashSet<>())
                    // A PHYSICAL target's id is meaning — it is what gets demanded. An
                    // INTERMEDIATE's is a label like the path: what it contributes is the
                    // declaration it imposes, not which table imposed it, so two intermediates
                    // declaring the same constraint mean the same thing to a subscriber.
                    .add(new Reached(one.physical() ? one.table() : "", one.param(), one.literal(),
                            one.fromParam(), one.declared(), "", one.physical())));
            return Set.copyOf(byRoute.values());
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
    record Reached(String table, String param, @Nullable Object literal, @Nullable String fromParam,
            ScopeParam declared,
            String path, boolean physical) {

        /** Two entries belong to the same SCOPE when they arrived by the same route. */
        String scopeKey() {
            return table + " via " + path;
        }
    }

    /** Serves nothing and reaches nothing — what a deployment with no virtual tables has. */
    static final VirtualScopeContract EMPTY = new VirtualScopeContract(Map.of(), Set.of());

    VirtualScopeContract {
        byTable = Map.copyOf(byTable);
        // From the SAME (handle-first, boot-frozen) oracle the routes were composed with, because
        // the read set has to agree with DEMAND rather than with the document: a source that gained
        // `params` in a republish is still being materialised UNSCOPED, and disagreeing here would
        // drop it out of the read set with no symptom anywhere (#190).
        paramsDeclared = Set.copyOf(paramsDeclared);
    }

    /** One served table's whole contract — what it reaches AND what it declares. */
    Table of(final String tableId) {
        return byTable.getOrDefault(tableId, new Table(List.of(), Set.of(), Set.of(), Set.of()));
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
    @Nullable String refuse(final String tableId, final FieldMap scope) {
        for (final Reached reached : reached(tableId)) {
            final String fromParam = reached.fromParam();
            // A FieldMap holds no null value, so `get` is null exactly when the param is absent.
            final Object value = fromParam == null ? null : scope.get(fromParam);
            if (value == null) {
                continue;   // a literal was checked at compile time; an absent optional sends nothing
            }
            if (!reached.declared().permitsValue(value)) {
                return "param '" + reached.fromParam() + "' carries a value that '" + reached.table()
                        + "' does not permit for its own param '" + reached.param() + "'";
            }
        }
        return null;
    }

    /**
     * The PHYSICAL scopes a scope on {@code tableId} implies (ADR-0035 §5, slice 5b).
     *
     * <p>The contract already knows this: it records, per physical param reached, either the literal
     * pinned to it or the id of the virtual param that supplies it after full composition. Demand is
     * that same knowledge read with a subscription's values substituted in — which is why there is
     * no separate translator to keep in step with it.
     *
     * <p>A physical table is demanded only when EVERY param it reached has a value. A partial scope
     * is not a narrower demand, it is a different one — and an adapter handed a scope missing a
     * param would read whatever that absence means to it, which is the fail-open direction. 5a
     * makes the case unreachable (a `ref` must name a param a subscription always carries), so this
     * is the belt to those braces and it fails CLOSED.
     */
    Set<TableScope> physicalScopes(final String tableId, final FieldMap scope) {
        return physicalScopesOf(reached(tableId), scope);
    }

    /**
     * The same translation, from a {@link Table#reached()} set the caller already holds.
     *
     * <p>Exists so the SUBSCRIBE-path scope refusal (slice 8) can translate from the contract read
     * WITH ITS GENERATION — {@code ScopedLookup.contract()} — rather than taking a second, fresh read
     * of the whole contract. That distinction is not pedantry here: this ADR's gate found three times
     * that validating under generation A and then reading B stamps a subscription as having agreed to
     * something it never saw. A {@code Table} is all the translation needs, so it is all it asks for.
     *
     * <p>An EMPTY reached set is not a special case to the caller's eye and is one here: it means the
     * table reaches no physical scope at all, which is true of a source table, of a served virtual
     * table whose inputs are unparameterised, and of one this activation no longer serves. All three
     * want the same answer from a caller — "nothing translated" — and each is then free to fall back
     * to the identity that is correct for it.
     */
    static Set<TableScope> physicalScopesOf(final Set<Reached> reached, final FieldMap scope) {
        return scopesOf(physicalOf(reached),
                param -> scope.has(param) ? scope.get(param) : null);
    }

    /**
     * Every physical scope a subscription to {@code tableId} READS, and whether anything went
     * unresolved (ADR-0035 slice 5c-ii).
     *
     * <p><strong>The closure is the AUTHORITY, not one of two contributors.</strong> Building this
     * as "the routes, plus the unparameterised tables" leaves a third possibility nobody writes
     * down: a physical table in the closure that declares params and yet produces no route — which
     * happens when a mapped param's target declaration has gone — falls out of BOTH halves and is
     * silently never read. Walking the closure instead makes every member account for itself.
     *
     * <p>This rests on an invariant that spans three methods and is therefore stated here: every
     * member of a SERVED table's closure has a registered handle, because a table is served only
     * when every input is {@code tappable}, and for a source input that means registered. It is what
     * makes the frozen {@code paramsOf} able to answer for every member, and one edit to the
     * tappability rule would falsify this whole argument in silence.
     *
     * @param tableId the SERVED virtual table being subscribed
     * @param scope   the subscription's own param values
     */
    Reads readsOf(final String tableId, final FieldMap scope) {
        final Table table = of(tableId);
        final Set<Reached> physical = physicalOf(table.reached());
        final Resolution resolved = resolve(physical, param -> scope.has(param) ? scope.get(param) : null);
        final Set<TableScope> scopes = new LinkedHashSet<>(resolved.scopes());
        final Set<String> routed = new LinkedHashSet<>();
        physical.forEach(one -> routed.add(one.table()));
        final Set<String> unknown = new LinkedHashSet<>(resolved.unresolved());
        for (final String member : table.closure()) {
            if (routed.contains(member)) {
                continue;   // accounted for by its route(s), resolved or not
            }
            if (paramsDeclared.contains(member)) {
                // In the closure, declares params, and reached by nothing. Not "no scope" — an
                // UNKNOWN one: it is materialised at some scope this contract cannot name.
                unknown.add(member);
                continue;
            }
            scopes.add(TableScope.unscoped(member));
        }
        return new Reads(scopes, unknown);
    }

    /**
     * What a subscription reads.
     *
     * @param scopes     the physical scopes, which may be empty
     * @param unresolved the TABLES that are read and could not be named — a route whose params are
     *                   not all supplied, or a closure member reached by nothing. Not a boolean,
     *                   because whether an unnameable table MATTERS depends on its feed: a push
     *                   table has nothing to report however it is reached, and counting it as
     *                   unknown would mean a subscription that reaches one could never return
     *                   "whole" again — so it could never CLEAR a truncation a client already
     *                   holds. That is a permanent latch, not the transient one this design accepts
     */
    record Reads(Set<TableScope> scopes, Set<String> unresolved) {

        Reads {
            scopes = Set.copyOf(scopes);
            unresolved = Set.copyOf(unresolved);
        }
    }

    /**
     * The physical scopes that resolve ENTIRELY to literals, across every served table.
     *
     * <p>Metadata can name these, and must: nothing else will. A virtual table whose inputs are all
     * pinned declares no params, so no subscription ever carries a scope for it, and without this
     * its inputs are never fed and its output is permanently empty. The virtual table service is the
     * subscriber here, by metadata lifecycle — which is why this is computed over the tables
     * actually SERVED and retracts when serving does.
     */
    Set<TableScope> fixedScopes() {
        final Set<TableScope> fixed = new LinkedHashSet<>();
        byTable.values().forEach(table ->
                fixed.addAll(scopesOf(physicalOf(table.reached()), param -> null)));
        return fixed;
    }

    /** Only a PHYSICAL target is something demand can be expressed in. */
    private static Set<Reached> physicalOf(final Set<Reached> reached) {
        final Set<Reached> physical = new LinkedHashSet<>();
        reached.stream().filter(Reached::physical).forEach(physical::add);
        return physical;
    }

    /**
     * Group what was reached by physical table, resolving each param through {@code valueOf}.
     *
     * @param valueOf the value a `ref` edge supplies, or null when this caller has none
     */
    private static Set<TableScope> scopesOf(final Set<Reached> reached,
            final Function<String, @Nullable Object> valueOf) {
        return resolve(reached, valueOf).scopes();
    }

    /**
     * A route that could not be resolved, reported rather than dropped.
     *
     * <p>{@link #resolve} discards an incomplete route because a partial scope is not a narrower
     * demand but a different one — which fails CLOSED for demand and OPEN for a data state, where a
     * dropped route is a truncated input that quietly stops participating. A check written per TABLE
     * cannot see it either: the two-routes-to-one-table case leaves the table resolved while one of
     * its branches is unfed. So the count travels with the answer.
     */
    private record Resolution(Set<TableScope> scopes, Set<String> unresolved) { }

    private static Resolution resolve(final Set<Reached> reached,
            final Function<String, @Nullable Object> valueOf) {
        // Grouped by ROUTE, not by table. A diamond reaches one physical table by two paths — say
        // `files.dir` from a left branch scoped by `leftFolder` and from a right branch scoped by
        // `rightFolder` — and those are TWO scopes of `files`, not one. Keying by table id merged
        // them, so one value won and the other demand was silently dropped; and a table-wide
        // "incomplete" mark let one broken path suppress its complete sibling.
        final Map<String, String> tableOf = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> byRoute = new LinkedHashMap<>();
        final Set<String> incomplete = new LinkedHashSet<>();
        for (final Reached one : reached) {
            // A Reached carries a literal or a fromParam (VirtualScopes.Supplied: exactly one is set), but
            // nothing enforces that. One with neither has no value, so its route is incomplete.
            final String fromParam = one.fromParam();
            final Object value = one.literal() != null ? one.literal()
                    : fromParam == null ? null : valueOf.apply(fromParam);
            tableOf.put(one.scopeKey(), one.table());
            if (value == null) {
                incomplete.add(one.scopeKey());
                continue;
            }
            byRoute.computeIfAbsent(one.scopeKey(), r -> new LinkedHashMap<>())
                    .put(one.param(), value);
        }
        final Set<TableScope> scopes = new LinkedHashSet<>();
        byRoute.forEach((route, params) -> {
            if (incomplete.contains(route)) {
                return;   // one param short is not a narrower demand, it is a different one
            }
            final FieldMap.Builder builder = FieldMap.builder();
            params.forEach(builder::put);
            scopes.add(new TableScope(Objects.requireNonNull(tableOf.get(route),
                    "the loop above puts every route's table before it groups the route"), builder.build()));
        });
        final Set<String> unresolvedTables = new LinkedHashSet<>();
        incomplete.forEach(route -> unresolvedTables.add(tableOf.get(route)));
        return new Resolution(scopes, unresolvedTables);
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
        // ONE memo for the whole activation (#234): the sub-walk of a table is the same wherever it is
        // reached from, so a diamond no longer re-walks everything beneath it once per route.
        final Map<String, Set<Reached>> memo = new LinkedHashMap<>();
        served.forEach((id, compiled) -> byTable.put(id, new Table(compiled.params(),
                canonicalReach(id, served, paramsOf, physical, memo, new LinkedHashSet<>()),
                compiled.physicalSourceClosure(),
                inputClosure(id, served, new LinkedHashSet<>()))));
        final Set<String> declaring = new LinkedHashSet<>();
        physical.stream().filter(id -> !paramsOf.apply(id).isEmpty()).forEach(declaring::add);
        return new VirtualScopeContract(byTable, declaring);
    }

    /**
     * Every table {@code table} reads, transitively — physical sources AND intermediate virtual ones.
     *
     * <p>Not {@code physicalSourceClosure}, which expands a virtual input into its sources and drops
     * the input itself. That is right for the read set (an intermediate materialises nothing) and
     * wrong for the role gate: a {@code requiredRoles} on an intermediate would gate nothing, which
     * is the inert declaration #203 exists to abolish. Walks {@code immediateInputs} rather than the
     * {@code paramMap}, so an input nothing maps is still counted — a gate does not depend on a scope
     * travelling.
     *
     * <p><strong>{@code seen} is a SEEN set, not a path set.</strong> {@code reach} removes on the way
     * out because it builds one entry per ROUTE and two routes to one table are two scopes. A gate is
     * a UNION, so walking a member twice can only reproduce what the first walk returned — and with a
     * path set each diamond doubles the walks of everything beneath it, which is exponential in the
     * depth of a diamond lattice. That is not hypothetical next door: {@code reach} has exactly that
     * shape, and a generated 22-diamond document (66 tables) does not get through {@code compose} in
     * ten seconds — measured, and filed as #234. This walk does not add a second one.
     *
     * <p>A cycle the parser already refuses terminates either way, and the member's own id is added
     * before the recursion short-circuits, so the gate still asks about it — the conservative
     * direction.
     *
     * <p>Package-private because {@code VirtualTableService} compares this same set across an
     * activation to decide whether a table may keep its output table (#233). ONE walk for both
     * readers: the set the gate authorizes over and the set that decides whether a reseed may reach
     * existing subscribers have to be the same set, or one of them is answering about something else.
     */
    static Set<String> inputClosure(final String table,
            final Map<String, VirtualTableCatalog.Compiled> served, final Set<String> seen) {
        final VirtualTableCatalog.Compiled compiled = served.get(table);
        if (compiled == null || !seen.add(table)) {
            return Set.of();   // physical, unserved, or already walked (a diamond, or a cycle)
        }
        final Set<String> all = new LinkedHashSet<>();
        for (final String input : compiled.immediateInputs()) {
            all.add(input);
            all.addAll(inputClosure(input, served, seen));
        }
        return all;
    }

    /**
     * The sub-walk of {@code table} under its CANONICAL path (its own id), computed once per activation.
     *
     * <p>#234: {@code reach} distinguishes ROUTES, so it carries its {@code visiting} set as a PATH set
     * and every diamond doubled the walks of everything beneath it — a generated 66-table lattice did
     * not compose in ten seconds, with an EMPTY contract to show for it. The sub-walk is the same
     * wherever it is reached from, though: the path enters a {@code Reached} only as a prefix (see
     * {@link #prefixed}), so one walk per table serves every route into it.
     *
     * <p><strong>{@code inProgress} is where the cycle cut now lives, and it has to be here.</strong>
     * {@code reach} used to thread one path set through its own recursion, so a repeat was cut there.
     * It no longer recurses into itself — both of its branches come back through this method — and a
     * memo entry is only written once a walk RETURNS, so for {@code a → b → a} the second ask for
     * {@code a} would find no entry and descend again, forever. A review round caught exactly that: the
     * first draft of this method kept the old guard inside {@code reach}, where it had become dead code
     * that could no longer fire, while this javadoc claimed it still cut. So the DFS stack is explicit
     * here, and a repeat on it returns empty exactly as the old path set did.
     *
     * <p>Cycles are refused twice upstream in any case — {@code MetadataValidator}'s acyclicity rule and
     * {@code VirtualTableSpecParser}, which cannot resolve one — so a cut cannot happen for a document
     * that reaches `compose`. This guard is for TERMINATION, not for correctness, and the distinction is
     * worth stating exactly: for an invalid cyclic catalog carrying real scope maps, a participant first
     * entered under another member of the cycle is cached WITH that cut, so a later direct read of it
     * can differ from what a fresh per-root walk would have produced. Not "no worse than before" —
     * different. It is unreachable for any document, and it is a stack overflow better.
     *
     * <p>{@code get} then {@code put}, never {@code computeIfAbsent}: this function recurses into the
     * same map, which a mapping function may not do.
     */
    private static Set<Reached> canonicalReach(final String table,
            final Map<String, VirtualTableCatalog.Compiled> served,
            final Function<String, List<ScopeParam>> paramsOf, final Set<String> physical,
            final Map<String, Set<Reached>> memo, final Set<String> inProgress) {
        final Set<Reached> cached = memo.get(table);
        if (cached != null) {
            return cached;
        }
        if (!inProgress.add(table)) {
            return Set.of();   // a cycle the parser already refuses: cut, as the old path set did
        }
        final Set<Reached> walked =
                reach(table, table, served, paramsOf, physical, memo, inProgress);
        inProgress.remove(table);
        memo.put(table, walked);
        return walked;
    }

    /**
     * One element of a canonical sub-walk, as seen from a caller whose own path is {@code path}.
     *
     * <p>The canonical walk of {@code T} produces paths of the form {@code T/chain}; a caller at
     * {@code path} wants {@code path/T/chain}, which is exactly {@code path + "/" + e.path()}. Every
     * other component is a function of the input table and its mapping, never of the path — which is
     * what makes one walk reusable for every route. The path's only semantic role is the route
     * PARTITION, through {@link Reached#scopeKey}, and that survives because each use site contributes a
     * distinct prefix: elements that shared a route still share one, and elements from different routes
     * still differ.
     */
    private static Reached prefixed(final Reached one, final String path) {
        return new Reached(one.table(), one.param(), one.literal(), one.fromParam(), one.declared(),
                path + "/" + one.path(), one.physical());
    }

    /** Everything {@code table} reaches, with each virtual param id carried through the chain. */
    private static Set<Reached> reach(final String table, final String path,
            final Map<String, VirtualTableCatalog.Compiled> served,
            final Function<String, List<ScopeParam>> paramsOf, final Set<String> physical,
            final Map<String, Set<Reached>> memo, final Set<String> inProgress) {
        final VirtualTableCatalog.Compiled compiled = served.get(table);
        if (compiled == null) {
            return Set.of();   // physical or unserved; a cycle is cut by `canonicalReach`'s guard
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
                .forEach(input -> canonicalReach(input, served, paramsOf, physical, memo, inProgress)
                        .forEach(deeper -> reached.add(prefixed(deeper, path))));
        mapping.byInput().forEach((input, supplied) -> {
            supplied.forEach((paramId, value) -> {
                final ScopeParam declared = declaredParam(paramsOf.apply(input), paramId);
                if (declared == null) {
                    return;   // reconcile already refused a map naming a param the input lacks
                }
                if (physical.contains(input)) {
                    reached.add(new Reached(input, paramId, value.literal(), value.ref(), declared,
                            path + "/" + input, true));
                } else {
                    // The INTERMEDIATE's own declaration is a boundary too. §6 says `permits` is
                    // re-applied at EVERY virtual boundary, and only the physical target's was: a
                    // table that declares `values: ["/home"]` says its rows make no sense for
                    // anything else, and a parent mapping an unconstrained param into it would serve
                    // exactly that. Recorded as a non-physical entry: `refuse` checks it, demand
                    // skips it.
                    reached.add(new Reached(input, paramId, value.literal(), value.ref(), declared,
                            path + "/" + input, false));
                }
            });
            if (physical.contains(input)) {
                return;
            }
            // A virtual input COMPOSES: everything it reaches is reached from here too, with the ref
            // edges re-pointed at THIS table's params. A literal ends that chain.
            //
            // ONCE PER INPUT, with the WHOLE map (#192). Descending once per mapped PARAM ran the
            // inner walk N times and rewrote one edge per pass, so with two params the `a` pass left
            // every `b` edge still naming the INTERMEDIATE's param and vice versa. Both sets landed
            // in the same route, the uncomposed edges resolved to nothing against a top-level scope,
            // and the route was discarded as incomplete — correctly, by its own rule, on input that
            // should never have reached it. The result was an EMPTY physical scope set: a two-level
            // chain of two params demanded nothing at all and its table stayed permanently empty. A
            // single param worked by coincidence, there being no second pass to pass anything
            // through.
            // The memoized sub-walk, re-prefixed for THIS route and then composed exactly as before.
            // Only the recursive walk is shared: the boundary entry above — the intermediate's own
            // declaration, which is what makes its `values`/`pattern` enforceable from here — is built
            // per use site, as it must be.
            canonicalReach(input, served, paramsOf, physical, memo, inProgress)
                    .forEach(deeper -> reached.add(compose(prefixed(deeper, path), supplied)));
        });
        return reached;
    }

    /**
     * One level of composition: every inner edge re-pointed at the outer table's params, or pinned.
     *
     * <p>Takes the WHOLE mapping, not one param of it. Each inner edge is re-pointed by looking up
     * ITS OWN {@code fromParam} — so a mapping of any width composes in one pass, and an edge fed by
     * a param the outer table does not map is left naming the intermediate's, which resolves to
     * nothing and drops the route. That last case is unreachable in a document that reconciled: 5a
     * refuses a map that leaves any param of an input unsupplied.
     */
    private static Reached compose(final Reached inner,
            final Map<String, VirtualScopes.Supplied> outer) {
        final VirtualScopes.Supplied value =
                inner.fromParam() == null ? null : outer.get(inner.fromParam());
        if (value == null) {
            return inner;   // a literal ends the chain, or the outer table does not feed this edge
        }
        return value.literal() != null
                ? new Reached(inner.table(), inner.param(), value.literal(), null,
                        inner.declared(), inner.path(), inner.physical())
                : new Reached(inner.table(), inner.param(), null, value.ref(),
                        inner.declared(), inner.path(), inner.physical());
    }

    private static @Nullable ScopeParam declaredParam(final List<ScopeParam> params, final String id) {
        return new ArrayList<>(params).stream().filter(p -> p.id().equals(id)).findFirst().orElse(null);
    }
}
