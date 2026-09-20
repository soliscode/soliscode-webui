package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.metadata.ParamMap;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * How a SCOPE travels down a virtual table's pipeline (ADR-0035 §5, slice 5a).
 *
 * <p>A virtual table over a scoped source is useless unless the scope reaches the source, and the
 * mapping cannot be inheritance: the two sides of a join need not name their params the same way. So
 * each stage declares a {@code paramMap} — per INPUT, a map from that input's param id to a value
 * this table supplies, either a reference to one of its own params or a literal.
 *
 * <p>This class is the compiled form of that: the checks that make it safe, and the translation that
 * turns one subscription's scope into the PHYSICAL scopes its inputs must be demanded at. The checks
 * live here rather than at publish because every one of them needs the compiled schema — which
 * columns a stage emits, which key it produces, what an input's params are — and publish sees a
 * document, not a pipeline.
 */
final class VirtualScopes {

    /**
     * A value a `paramMap` supplies, COMPILED: exactly one of these is set, and a literal has
     * already been coerced to the declared type of the param it is being supplied to.
     *
     * <p>Coerced here rather than carried as JSON because the carrier is what a scope compares on:
     * a `decimal` param handed {@code 1.5} needs a BigDecimal, and a Double would compare unequal to
     * every row forever — an empty panel with nothing wrong in it. The target's declared type is
     * only visible once the pipeline is compiled, which is why the syntax and this are two steps.
     */
    record Supplied(String ref, Object literal) {
    }

    /** One stage's mapping AS WRITTEN: input table id → (that input's param id → the value). */
    record StageMap(Map<String, Map<String, ParamMap.Supplied>> byInput) {

        StageMap {
            final Map<String, Map<String, ParamMap.Supplied>> copy = new LinkedHashMap<>();
            byInput.forEach((input, params) -> copy.put(input, Map.copyOf(params)));
            byInput = Map.copyOf(copy);
        }

        Map<String, ParamMap.Supplied> forInput(final String input) {
            return byInput.getOrDefault(input, Map.of());
        }
    }

    private VirtualScopes() {
    }

    /**
     * Read a stage's `paramMap`, in the SAME implementation publish uses.
     *
     * <p>Shared rather than reimplemented because this repo has paid for the alternative: `union`
     * was reconcilable and unpublishable for its entire life (#138), each gate well tested on its
     * own. What a `paramMap` IS belongs to the document and lives in webui-metadata; what it MEANS
     * needs the compiled pipeline and lives here.
     */
    static StageMap parse(final JsonNode stage, final int index, final String where,
            final List<String> errors) {
        return new StageMap(ParamMap.parse(stage, index, where,
                (path, message) -> errors.add(path + ": " + message)));
    }

    /**
     * Compile the stage maps into one per-input mapping, with every literal coerced to the DECLARED
     * type of the param it supplies.
     *
     * <p>Coercion lands here, after the checks, because it needs both halves: the value as written
     * and the target param. {@link VirtualScopeChecks} has already refused any literal this would
     * drop, so a null here is a rule that stopped checking rather than a document that is wrong —
     * and it is skipped rather than defaulted, since a scope missing a value serves nothing while a
     * scope holding a made-up one serves the wrong rows.
     *
     * @param stages   the per-stage maps as written
     * @param paramsOf an input table's declared params
     */
    static Map<String, Map<String, Supplied>> compile(final List<StageMap> stages,
            final java.util.function.Function<String, List<ScopeParam>> paramsOf) {
        final Map<String, Map<String, Supplied>> byInput = new LinkedHashMap<>();
        stages.forEach(stage -> stage.byInput().forEach((input, mapped) -> {
            final List<ScopeParam> declared = paramsOf.apply(input);
            mapped.forEach((paramId, raw) -> {
                if (raw.ref() != null) {
                    byInput.computeIfAbsent(input, k -> new LinkedHashMap<>())
                            .put(paramId, new Supplied(raw.ref(), null));
                    return;
                }
                declared.stream().filter(param -> param.id().equals(paramId)).findFirst()
                        .map(param -> VirtualScopeChecks.coerceLiteral(param, raw.literal()))
                        .ifPresent(literal -> byInput.computeIfAbsent(input, k -> new LinkedHashMap<>())
                                .put(paramId, new Supplied(null, literal)));
            });
        }));
        return byInput;
    }

    /**
     * Translate one scope of {@code table} into the scopes its inputs must be demanded at.
     *
     * <p>Composes through a virtual input: its own map is applied to the values substituted here, a
     * literal ends that chain, and the physical scopes are deduped. Returns only PHYSICAL scopes —
     * those are what demand is expressed in.
     */
    static Set<TableScope> physicalScopes(final String table, final FieldMap scope,
            final Map<String, ScopedVirtualTable> virtualTables, final Set<String> physicalTables) {
        final Set<TableScope> out = new LinkedHashSet<>();
        collect(table, scope, virtualTables, physicalTables, out, new LinkedHashSet<>());
        return out;
    }

    private static void collect(final String table, final FieldMap scope,
            final Map<String, ScopedVirtualTable> virtualTables, final Set<String> physicalTables,
            final Set<TableScope> out, final Set<String> visiting) {
        final ScopedVirtualTable virtual = virtualTables.get(table);
        if (virtual == null) {
            // A physical table: the scope as translated so far is what it is demanded at.
            if (physicalTables.contains(table)) {
                out.add(new TableScope(table, scope));
            }
            return;
        }
        if (!visiting.add(table)) {
            return; // a cycle is refused at compile time; this is belt to those braces
        }
        virtual.inputScopes(scope).forEach(
                (input, inputScope) -> collect(input, inputScope, virtualTables, physicalTables, out, visiting));
        visiting.remove(table);
    }

    /** A virtual table's declared params and the mapping that carries them into its inputs. */
    record ScopedVirtualTable(String id, List<ScopeParam> params, Map<String, Map<String, Supplied>> byInput) {

        ScopedVirtualTable {
            params = List.copyOf(params);
            final Map<String, Map<String, Supplied>> copy = new LinkedHashMap<>();
            byInput.forEach((input, map) -> copy.put(input, Map.copyOf(map)));
            byInput = Map.copyOf(copy);
        }

        /** This table's scope, as each input's own scope. An input with no mapping is unscoped. */
        Map<String, FieldMap> inputScopes(final FieldMap scope) {
            final Map<String, FieldMap> scopes = new LinkedHashMap<>();
            byInput.forEach((input, map) -> {
                final FieldMap.Builder builder = FieldMap.builder();
                map.forEach((param, supplied) -> {
                    if (supplied.literal() != null) {
                        builder.put(param, supplied.literal());
                    } else if (scope.has(supplied.ref())) {
                        builder.put(param, scope.get(supplied.ref()));
                    }
                });
                scopes.put(input, builder.build());
            });
            return scopes;
        }

    }
}
