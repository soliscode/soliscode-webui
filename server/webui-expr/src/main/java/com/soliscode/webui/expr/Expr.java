/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/**
 * A compiled action expression the server evaluates (ADR-0055 D3): the Java twin of {@code expr/src/
 * evaluate.ts}, ported arm for arm and pinned by {@code metadata/vectors/expr/expressions.json}, which both
 * languages run.
 *
 * <p>The value domain is the TS one: a number is a {@link Double}, then {@link String}, {@link Boolean},
 * {@code null}, a {@link List} and a record ({@link Map} with string keys). A missing own key reads as
 * {@link #UNDEFINED}, which is not {@code == null}, exactly as JS {@code undefined} is not {@code === null}.
 *
 * <p>One contract is narrower than the TS side's: a record indexed by a non-string throws here, because
 * {@code String(n)} would need JS number formatting. A command rule cannot reach it (ADR-0055 D1 admits
 * {@code params} only as {@code params.<id>}), and the vector cases that do are marked client-only.
 */
public final class Expr {

    /** JS {@code undefined}: what a read of a missing own key, or an out-of-range index, produces. */
    public static final Object UNDEFINED = new Object() {
        @Override
        public String toString() {
            return "undefined";
        }
    };

    /** The longest string, and the longest list, a budgeted evaluation may read or build (ADR-0055 D3). */
    public static final int BUDGET_LIMIT = 4096;

    // Never readable even as an OWN key: the TS evaluator blocks these so a guard cannot observe the
    // prototype chain, and the Java side must read them the same way (ADR-0055 D3).
    private static final Set<String> FORBIDDEN_KEYS = Set.of("__proto__", "constructor", "prototype");

    private final String source;
    private final Node root;
    private final boolean budgeted;

    private Expr(final String src, final Node tree, final boolean budget) {
        this.source = src;
        this.root = tree;
        this.budgeted = budget;
    }

    /**
     * Parse {@code source} for evaluation, without a budget: the mode the shared vectors' unbudgeted cases
     * run in.
     *
     * @param source the expression text
     * @return the compiled expression
     * @throws ExprParseException if the source is not a well-formed action expression
     */
    public static Expr compile(final String source) {
        return new Expr(source, ExprParser.parse(source), false);
    }

    /**
     * Parse {@code source} for evaluation as a command-param rule: every string or list read from the
     * context, and every string {@code +} builds, is held to {@link #BUDGET_LIMIT} (ADR-0055 D3).
     *
     * @param source the expression text
     * @return the compiled, budgeted expression
     * @throws ExprParseException if the source is not a well-formed action expression
     */
    public static Expr compileBudgeted(final String source) {
        return new Expr(source, ExprParser.parse(source), true);
    }

    /**
     * The source this expression was compiled from.
     *
     * @return the source text
     */
    public String source() {
        return source;
    }

    /**
     * Evaluate to the raw value.
     *
     * @param ctx the context the free roots are read from
     * @return the value, in the domain the class comment describes
     * @throws ExprRuntimeException on a type error
     * @throws ExprBudgetException when a budgeted evaluation reads or builds an oversized value
     */
    public @Nullable Object eval(final Map<String, ?> ctx) {
        return evalNode(root, ctx);
    }

    /**
     * Evaluate as a guard: a type error, or a falsey result, is {@code false}. An exhausted budget is NOT a
     * type error and propagates (ADR-0055 D3: it rejects, never reads as false).
     *
     * @param ctx the context the free roots are read from
     * @return the truthiness of the value, or {@code false} on a type error
     * @throws ExprBudgetException when a budgeted evaluation reads or builds an oversized value
     */
    public boolean bool(final Map<String, ?> ctx) {
        try {
            return truthy(evalNode(root, ctx));
        } catch (final ExprRuntimeException typeError) {
            return false;
        }
    }

    // ---- the walk -------------------------------------------------------------------------------------

    private @Nullable Object evalNode(final Node node, final Map<String, ?> ctx) {
        return switch (node) {
            case Node.Num n -> n.value();
            case Node.Str s -> s.value();
            case Node.Bool b -> b.value();
            case Node.Null ignored -> null;
            case Node.Ident id -> checked(ownGet(ctx, id.name()), null);
            case Node.ListLit list -> evalList(list, ctx);
            case Node.Member member -> evalMember(member, ctx);
            case Node.Index index -> evalIndex(index, ctx);
            case Node.Call call -> evalCall(call, ctx);
            case Node.Unary unary -> evalUnary(unary, ctx);
            case Node.Binary binary -> evalBinary(binary, ctx);
        };
    }

    private List<@Nullable Object> evalList(final Node.ListLit list, final Map<String, ?> ctx) {
        final List<@Nullable Object> out = new ArrayList<>(list.elements().size());
        for (final Node element : list.elements()) {
            out.add(evalNode(element, ctx));
        }
        return out;
    }

    private @Nullable Object evalMember(final Node.Member member, final Map<String, ?> ctx) {
        final Object base = evalNode(member.object(), ctx);
        if (!(base instanceof final Map<?, ?> record)) {
            throw new ExprRuntimeException("cannot read \"" + member.property() + "\" of " + describe(base));
        }
        final String name = member.object() instanceof final Node.Ident id ? id.name() + "." + member.property()
                : null;
        return checked(ownGet(record, member.property()), name);
    }

    private @Nullable Object evalIndex(final Node.Index index, final Map<String, ?> ctx) {
        final Object base = evalNode(index.object(), ctx);
        final Object idx = evalNode(index.index(), ctx);
        if (base instanceof final List<?> list) {
            // By a non-negative integer only; anything else is out of range, as in TS.
            if (idx instanceof final Double d && isNonNegativeInteger(d) && d < list.size()) {
                return list.get(d.intValue());
            }
            return UNDEFINED;
        }
        if (base instanceof final Map<?, ?> record) {
            if (!(idx instanceof final String key)) {
                // The narrower contract (class comment): String(n) is not reproduced here.
                throw new ExprRuntimeException("a record is indexed by a string only on the server");
            }
            return checked(ownGet(record, key), null);
        }
        throw new ExprRuntimeException("cannot index " + describe(base));
    }

    private @Nullable Object evalCall(final Node.Call call, final Map<String, ?> ctx) {
        if ("has".equals(call.callee())) {
            return hasPresence(call.arg(), ctx);
        }
        final Object value = evalNode(call.arg(), ctx);
        if (value instanceof final String s) {
            return (double) s.length();
        }
        if (value instanceof final List<?> list) {
            return (double) list.size();
        }
        if (value instanceof final Map<?, ?> record) {
            return (double) record.size();
        }
        throw new ExprRuntimeException("size() needs a string, list, or object, got " + describe(value));
    }

    /** Presence of the leaf member/index the node names: the value itself is never read (so never budgeted). */
    private boolean hasPresence(final Node arg, final Map<String, ?> ctx) {
        if (arg instanceof final Node.Member member) {
            final Object base = evalNode(member.object(), ctx);
            return base instanceof final Map<?, ?> record && ownHas(record, member.property());
        }
        final Node.Index index = (Node.Index) arg; // the parser admits only member/index arguments
        final Object base = evalNode(index.object(), ctx);
        final Object idx = evalNode(index.index(), ctx);
        if (base instanceof final List<?> list) {
            return idx instanceof final Double d && isNonNegativeInteger(d) && d < list.size();
        }
        if (base instanceof final Map<?, ?> record) {
            if (!(idx instanceof final String key)) {
                throw new ExprRuntimeException("a record is indexed by a string only on the server");
            }
            return ownHas(record, key);
        }
        return false;
    }

    private @Nullable Object evalUnary(final Node.Unary unary, final Map<String, ?> ctx) {
        final Object operand = evalNode(unary.operand(), ctx);
        return "!".equals(unary.op()) ? !truthy(operand) : -asNumber(operand, "-");
    }

    private @Nullable Object evalBinary(final Node.Binary node, final Map<String, ?> ctx) {
        // Short-circuit logical operators evaluate the right side only when needed.
        if ("&&".equals(node.op())) {
            return truthy(evalNode(node.left(), ctx)) && truthy(evalNode(node.right(), ctx));
        }
        if ("||".equals(node.op())) {
            return truthy(evalNode(node.left(), ctx)) || truthy(evalNode(node.right(), ctx));
        }
        final Object left = evalNode(node.left(), ctx);
        final Object right = evalNode(node.right(), ctx);
        final String op = node.op();
        if ("==".equals(op) || "!=".equals(op)) {
            return jsEquals(left, right) == "==".equals(op);
        }
        if (op.charAt(0) == '<' || op.charAt(0) == '>') {
            return compare(op, left, right);
        }
        if ("in".equals(op)) {
            return isIn(left, right);
        }
        return "+".equals(op) ? plus(left, right) : arithmetic(op, asNumber(left, op), asNumber(right, op));
    }

    private @Nullable Object plus(final @Nullable Object left, final @Nullable Object right) {
        if (left instanceof final String a && right instanceof final String b) {
            if (budgeted && a.length() + b.length() > BUDGET_LIMIT) {
                throw new ExprBudgetException("a concatenation exceeds " + BUDGET_LIMIT + " characters", null);
            }
            return a + b;
        }
        return asNumber(left, "+") + asNumber(right, "+");
    }

    private static double arithmetic(final String op, final double a, final double b) {
        // Java's double `%` is fmod, which is JS's `%`; the rest is IEEE on both sides.
        if ("-".equals(op)) {
            return a - b;
        }
        if ("*".equals(op)) {
            return a * b;
        }
        return "/".equals(op) ? a / b : a % b;
    }

    // ---- value semantics ------------------------------------------------------------------------------

    /**
     * A value read from the context, held to the budget when this evaluation is budgeted.
     *
     * @param name the {@code root.member} the value was read as, or null when it was not read as one
     */
    private @Nullable Object checked(final @Nullable Object value, final @Nullable String name) {
        if (budgeted && oversized(value)) {
            throw new ExprBudgetException("a value exceeds the rule budget of " + BUDGET_LIMIT, name);
        }
        return value;
    }

    private static boolean oversized(final @Nullable Object value) {
        if (value instanceof final String s) {
            return s.length() > BUDGET_LIMIT;
        }
        if (value instanceof final List<?> list) {
            if (list.size() > BUDGET_LIMIT) {
                return true;
            }
            for (final Object element : list) {
                if (oversized(element)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static @Nullable Object ownGet(final Map<?, ?> record, final String key) {
        if (FORBIDDEN_KEYS.contains(key) || !record.containsKey(key)) {
            return UNDEFINED;
        }
        return record.get(key);
    }

    private static boolean ownHas(final Map<?, ?> record, final String key) {
        return !FORBIDDEN_KEYS.contains(key) && record.containsKey(key);
    }

    private static boolean isNonNegativeInteger(final double d) {
        return d >= 0 && d == Math.rint(d) && !Double.isInfinite(d);
    }

    /** The grammar's truthiness: booleans as-is; empty string/list, 0, NaN, null and undefined are false. */
    @SuppressWarnings("ReferenceEquality") // UNDEFINED is a sentinel: identity is the test
    static boolean truthy(final @Nullable Object value) {
        if (value instanceof final Boolean b) {
            return b;
        }
        if (value instanceof final Double d) {
            return d != 0 && !d.isNaN();
        }
        if (value instanceof final String s) {
            return !s.isEmpty();
        }
        if (value instanceof final List<?> list) {
            return !list.isEmpty();
        }
        return value != null && value != UNDEFINED;
    }

    /** JS {@code ===} over the domain, deep on lists: primitive double equality, so 0 == -0 and NaN != NaN. */
    @SuppressWarnings("ReferenceEquality") // JS `===` on null, undefined and records IS identity.
    private static boolean jsEquals(final @Nullable Object a, final @Nullable Object b) {
        if (a instanceof final List<?> la && b instanceof final List<?> lb) {
            if (la.size() != lb.size()) {
                return false;
            }
            for (int i = 0; i < la.size(); i++) {
                if (!jsEquals(la.get(i), lb.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof final Double da && b instanceof final Double db) {
            return da.doubleValue() == db.doubleValue();
        }
        if (a instanceof String || a instanceof Boolean) {
            return a.equals(b);
        }
        return a == b; // null, undefined, and identity for records and lists of different kinds
    }

    private static boolean compare(final String op, final @Nullable Object a, final @Nullable Object b) {
        if (a instanceof final Double da && b instanceof final Double db) {
            // Primitive comparisons: NaN satisfies no relation, and -0 equals 0, as in JS.
            final double x = da;
            final double y = db;
            return relation(op, x < y, x == y, x > y);
        }
        if (a instanceof final String sa && b instanceof final String sb) {
            final int c = sa.compareTo(sb); // UTF-16 code unit order, as JS's relational operators on strings
            return relation(op, c < 0, c == 0, c > 0);
        }
        throw new ExprRuntimeException("operator \"" + op + "\" needs two numbers or two strings");
    }

    private static boolean relation(final String op, final boolean less, final boolean equal,
            final boolean greater) {
        if ("<".equals(op)) {
            return less;
        }
        if ("<=".equals(op)) {
            return less || equal;
        }
        return ">".equals(op) ? greater : greater || equal;
    }

    private static boolean isIn(final @Nullable Object needle, final @Nullable Object haystack) {
        if (haystack instanceof final List<?> list) {
            for (final Object element : list) {
                if (jsEquals(element, needle)) { // never List.contains: it would join NaN and split -0/0
                    return true;
                }
            }
            return false;
        }
        if (haystack instanceof final String s) {
            return needle instanceof final String n && s.contains(n);
        }
        if (haystack instanceof final Map<?, ?> record) {
            if (!(needle instanceof final String key)) {
                throw new ExprRuntimeException("a record is searched by a string only on the server");
            }
            return ownHas(record, key);
        }
        throw new ExprRuntimeException("operator \"in\" needs a list, string, or object on the right");
    }

    private static double asNumber(final @Nullable Object value, final String op) {
        if (value instanceof final Double d) {
            return d;
        }
        throw new ExprRuntimeException("operator \"" + op + "\" requires a number, got " + describe(value));
    }

    private static String describe(final @Nullable Object value) {
        if (value instanceof List) {
            return "list";
        }
        if (value instanceof Map) {
            return "object";
        }
        if (value instanceof Double) {
            return "number";
        }
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        return value == null ? "null" : "undefined";
    }
}
