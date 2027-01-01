/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.expr.Expr;
import com.soliscode.webui.expr.ExprBudgetException;
import com.soliscode.webui.expr.ExprParser;
import com.soliscode.webui.metadata.ParamRules;

/**
 * A command's compiled {@code visibleWhen} and {@code requiredWhen} rules (ADR-0055 D2), applied to a received
 * frame's params after the shape gate and before the per-param validators. {@code enabledWhen} is presentation
 * and is not compiled.
 *
 * <p>Visibility is decided in the order publish proved acyclic ({@link ParamRules#visibilityOrder}); a hidden
 * param reads as absent to every later rule and is removed from the params the servicer receives. A rule's
 * type error is false; an exhausted budget is a field error, never false.
 */
public final class ParamRuleSet {

    /** No rules: every param visible, none required by a rule, nothing stripped. */
    public static final ParamRuleSet NONE = new ParamRuleSet(List.of());

    private final List<Rule> order;

    /**
     * One param's place in the evaluation order.
     *
     * @param paramId the param id
     * @param visibleWhen its compiled {@code visibleWhen}, or null when it is always visible
     * @param requiredWhen its compiled {@code requiredWhen}, or null when no rule requires it
     */
    record Rule(String paramId, @Nullable CompiledRule visibleWhen, @Nullable CompiledRule requiredWhen) {
        Rule {
            Objects.requireNonNull(paramId, "paramId");
        }
    }

    /**
     * A rule expression and the param ids it reads, for attributing an exhausted budget.
     *
     * @param expr the budgeted expression
     * @param reads the ids it reads as {@code params.<id>}
     */
    record CompiledRule(Expr expr, Set<String> reads) {
        CompiledRule {
            Objects.requireNonNull(expr, "expr");
            reads = Set.copyOf(reads);
        }
    }

    /**
     * What applying the rules to one frame decided.
     *
     * @param params the received params with every hidden param removed (what is validated, audited, sent)
     * @param required the visible params a {@code requiredWhen} made required
     * @param hidden the params a {@code visibleWhen} hid
     * @param errors one field error per param an exhausted budget is attributed to; non-empty means reject
     */
    public record Outcome(FieldMap params, Set<String> required, Set<String> hidden,
            List<CommandEvent.FieldError> errors) {
        /**
         * Copies the collections.
         *
         * @param params the stripped params
         * @param required the params a rule made required
         * @param hidden the hidden params
         * @param errors the budget errors
         */
        public Outcome {
            Objects.requireNonNull(params, "params");
            required = Set.copyOf(required);
            hidden = Set.copyOf(hidden);
            errors = List.copyOf(errors);
        }
    }

    private ParamRuleSet(final List<Rule> rules) {
        this.order = List.copyOf(rules);
    }

    /**
     * Compile a command's rules. Assumes {@link ParamRules} passed (the compile runs it first). Below 1.34 the
     * keys are refused at publish, so a document there has none.
     *
     * @param params the command's {@code params} array
     * @return the rules, or {@link #NONE} when no param declares one
     */
    public static ParamRuleSet compile(final JsonNode params) {
        final Map<String, JsonNode> byId = new HashMap<>();
        params.forEach(p -> byId.putIfAbsent(p.path("id").asText(""), p));
        final List<Rule> rules = new ArrayList<>();
        boolean any = false;
        for (final String id : ParamRules.visibilityOrder(params)) {
            final JsonNode param = byId.get(id);
            final CompiledRule visible = rule(param, "visibleWhen");
            final CompiledRule required = rule(param, "requiredWhen");
            any |= visible != null || required != null;
            rules.add(new Rule(id, visible, required));
        }
        return any ? new ParamRuleSet(rules) : NONE;
    }

    private static @Nullable CompiledRule rule(final @Nullable JsonNode param, final String key) {
        final String src = param == null ? null : ParamRules.source(param, key);
        if (src == null) {
            return null;
        }
        return new CompiledRule(Expr.compileBudgeted(src), ExprParser.membersOf(src, ParamRules.ROOT).orElse(Set.of()));
    }

    /**
     * Apply the rules to a frame's params, which the shape gate has already checked.
     *
     * @param received the params as received
     * @return the stripped params, the rule-required and hidden params, and any budget errors
     */
    public Outcome apply(final FieldMap received) {
        if (order.isEmpty()) {
            return new Outcome(received, Set.of(), Set.of(), List.of());
        }
        final Map<String, Object> values = new LinkedHashMap<>();
        for (final Rule rule : order) {
            final Object value = received.get(rule.paramId());
            if (value != null) {
                values.put(rule.paramId(), ruleValue(value));
            }
        }
        final Map<String, Object> ctx = Map.of(ParamRules.ROOT, values);
        final Set<String> hidden = new LinkedHashSet<>();
        final Map<String, CommandEvent.FieldError> errors = new LinkedHashMap<>();
        for (final Rule rule : order) {
            final CompiledRule visibleWhen = rule.visibleWhen();
            if (visibleWhen != null && !holds(visibleWhen, ctx, values, errors)) {
                hidden.add(rule.paramId());
                values.remove(rule.paramId()); // a hidden param reads as absent to every later rule
            }
        }
        final Set<String> required = new LinkedHashSet<>();
        for (final Rule rule : order) {
            final CompiledRule requiredWhen = rule.requiredWhen();
            if (!hidden.contains(rule.paramId()) && requiredWhen != null
                    && holds(requiredWhen, ctx, values, errors)) {
                required.add(rule.paramId());
            }
        }
        return new Outcome(strip(received, hidden), required, hidden, List.copyOf(errors.values()));
    }

    /** A rule's truth; an exhausted budget records its field errors and reads as true (it rejects anyway). */
    private static boolean holds(final CompiledRule rule, final Map<String, Object> ctx,
            final Map<String, Object> values, final Map<String, CommandEvent.FieldError> errors) {
        try {
            return rule.expr().bool(ctx);
        } catch (final ExprBudgetException exhausted) {
            final String readAs = exhausted.readAs();
            final List<String> blamed = readAs != null && readAs.startsWith(ParamRules.ROOT + ".")
                    ? List.of(readAs.substring(ParamRules.ROOT.length() + 1))
                    : rule.reads().stream().filter(values::containsKey).sorted().toList();
            for (final String id : blamed) {
                errors.putIfAbsent(id, new CommandEvent.FieldError(id, "is too large to evaluate a rule"));
            }
            return true;
        }
    }

    private static FieldMap strip(final FieldMap received, final Set<String> hidden) {
        if (hidden.isEmpty()) {
            return received;
        }
        final FieldMap.Builder out = FieldMap.builder();
        for (final String column : received.columns()) {
            final Object value = received.get(column);
            if (!hidden.contains(column) && value != null) {
                out.put(column, value);
            }
        }
        return out.build();
    }

    /**
     * A carrier as a rule reads it (ADR-0055 D2): every number a double, with every zero +0 (a {@code "-0"}
     * decimal is +0 from {@code doubleValue} but -0 in JS, so both sides normalise), a list element by element.
     */
    static Object ruleValue(final Object carrier) {
        if (carrier instanceof final List<?> list) {
            final List<Object> out = new ArrayList<>(list.size());
            list.forEach(e -> out.add(ruleValue(Objects.requireNonNull(e, "a list element"))));
            return out;
        }
        if (carrier instanceof final Number n) { // Long, Double, BigDecimal: the shape gate admits no other
            return plusZero(n.doubleValue());
        }
        return carrier;
    }

    private static double plusZero(final double d) {
        return d == 0 ? 0.0 : d;
    }
}
