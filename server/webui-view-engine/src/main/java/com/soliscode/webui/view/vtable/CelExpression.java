/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.projectnessie.cel.Env;
import org.projectnessie.cel.EnvOption;
import org.projectnessie.cel.checker.Decls;
import org.projectnessie.cel.tools.Script;
import org.projectnessie.cel.tools.ScriptCreateException;
import org.projectnessie.cel.tools.ScriptException;
import org.projectnessie.cel.tools.ScriptHost;

import com.google.api.expr.v1alpha1.Decl;
import com.google.api.expr.v1alpha1.Type;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;

/**
 * A compiled CEL expression over a table's columns — the safe expression language behind virtual-table
 * filters and derived columns (doc 06 §Virtual table model; ADR-0009, Apache-2.0). Each input column is
 * declared as a typed CEL variable; on {@link #eval} the row's values are bound and the expression runs.
 *
 * <p>CEL has no decimal type, so {@link FieldType#DECIMAL} columns are declared and evaluated as
 * {@code double} (a documented MVP limitation; the caller converts a decimal-typed result back to
 * {@link BigDecimal}). Only the scalar types used by expressions are usable as variables (int, double,
 * decimal, string, bool); a column of any other type (timestamp, bytes, enum) is NOT declared — it stays in
 * the row and schema but can't be referenced, so an expression that names one fails the type-check as an
 * undeclared reference. Crucially such a column does NOT poison an expression that ignores it: a filter or
 * derive over a realistic source table (which routinely carries a timestamp) compiles without having to
 * project the column away first. An absent column binds to its type's zero so an expression over a missing
 * column evaluates rather than failing.
 *
 * <p><b>CEL typing.</b> CEL has no implicit numeric conversion, so mixed-type arithmetic needs an
 * explicit cast — e.g. {@code double(qty) * last} when {@code qty} is int and {@code last} is double
 * (a bare {@code qty * last} fails to compile). Columns referenced in an expression must be valid CEL
 * identifiers ({@code [A-Za-z_][A-Za-z0-9_]*}); a column whose id isn't (e.g. {@code bid-price}) is
 * rejected at compile so it can't silently parse as subtraction.
 *
 * <p><b>Trust + limits.</b> Expressions originate from validated metadata (operator/application authors),
 * not anonymous input. As a guard the source length is capped; full CEL sandboxing (a function allowlist,
 * disabling comprehension macros, and a non-backtracking regex for {@code matches()} to prevent ReDoS) is
 * tracked under the hardening milestone (#28). Runtime bindings are cast to their declared carrier so a
 * mistyped value fails with a contextual error rather than silently flowing into CEL.
 *
 * <p>Thread-safe to {@link #eval} (immutable + a shared, thread-safe {@link ScriptHost}); the View Engine
 * drives one expression per virtual table on a single thread.
 */
public final class CelExpression {

    /** Caps expression source size (a coarse guard on parse/AST cost; see the hardening note above). */
    static final int MAX_EXPRESSION_LENGTH = 2000;

    private static final Pattern CEL_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    /** CEL reserved words: lexically valid identifiers but unusable as variable names (CEL spec). */
    private static final Set<String> CEL_RESERVED = Set.of(
            "as", "break", "const", "continue", "else", "false", "for", "function", "if", "import",
            "in", "let", "loop", "package", "namespace", "return", "true", "var", "void", "while", "null");
    private static final ScriptHost HOST = ScriptHost.newBuilder().build();

    /**
     * The static (checked) result type of an expression — the classes of value it can yield. Known at
     * compile so a virtual-table filter can be required to be {@link #BOOL} and a derived column's result
     * required to fit its declared carrier, both rejected at construction rather than on the first row.
     * {@link #NULL} is the null literal's type (a derive may yield it — the value is then omitted — but a
     * filter may not). {@link #OTHER} covers everything not carried directly: unsigned ints (which have no
     * signed carrier and would wrap), non-scalar and dynamic types (lists, maps, timestamps, bytes, dyn).
     */
    public enum ResultKind {
        /** CEL {@code bool}, evaluated as a {@code Boolean}. */
        BOOL,
        /** CEL {@code int} (signed 64-bit), evaluated as a {@code Long}. */
        INT,
        /** CEL {@code double}, evaluated as a {@code Double}. */
        DOUBLE,
        /** CEL {@code string}, evaluated as a {@code String}. */
        STRING,
        /** The type of the {@code null} literal. */
        NULL,
        /** Any type with no direct carrier: unsigned ints, lists, maps, timestamps, bytes, {@code dyn}. */
        OTHER
    }

    /** A declared column: its CEL variable type and the row-value → CEL-argument marshaller. */
    private record Binding(String column, Type celType, Function<@Nullable Object, Object> marshaller) {
    }

    private final Script script;
    private final List<Binding> bindings;
    private final ResultKind resultKind;

    private CelExpression(final Script compiledScript, final List<Binding> columnBindings,
            final ResultKind celResultKind) {
        this.script = compiledScript;
        this.bindings = columnBindings;
        this.resultKind = celResultKind;
    }

    /**
     * Compile {@code expression} with {@code schema}'s columns as typed variables.
     *
     * @param expression the CEL source, within the source-length cap
     * @param schema     the table's columns and their types; a column whose type has no CEL carrier
     *                   (timestamp, bytes, enum) is left undeclared
     * @return the compiled, type-checked expression
     * @throws IllegalArgumentException if the source is too long, a column id is not a usable CEL
     *         identifier, or the expression fails to parse, type-check or build
     */
    public static CelExpression compile(final String expression, final Map<String, FieldType> schema) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(schema, "schema");
        if (expression.length() > MAX_EXPRESSION_LENGTH) {
            throw new IllegalArgumentException(
                    "expression exceeds the " + MAX_EXPRESSION_LENGTH + "-char limit: " + expression.length());
        }
        final List<Binding> bindings = new ArrayList<>();
        final List<Decl> declarations = new ArrayList<>();
        schema.forEach((column, type) -> {
            // Validate the identifier for EVERY column (even one we won't declare) so an invalid name still
            // fails early — e.g. a `bid-price` column can't slip through and later parse as `bid - price`.
            if (!CEL_IDENTIFIER.matcher(column).matches() || CEL_RESERVED.contains(column)) {
                throw new IllegalArgumentException(
                        "column '" + column + "' is not a usable CEL identifier (invalid or reserved) "
                                + "and cannot be used in expressions");
            }
            final Binding binding = bindingFor(column, type);
            if (binding == null) {
                return; // a non-expressible type (timestamp/bytes/enum): not a CEL variable — see bindingFor
            }
            bindings.add(binding);
            declarations.add(Decls.newVar(column, binding.celType()));
        });
        // Type-check against a standard-library Env first so the STATIC result type is known at construction
        // (the ScriptHost/Script API hides it). Env.newEnv bundles the CEL stdlib (the operators/macros a
        // real expression uses); the same declarations back both this check and the executable Script below,
        // so a check pass here means the Script build sees identical typing. Parse then check separately —
        // mirroring ScriptHost — so a parse failure is reported rather than tripping check() on a null AST.
        final Env env = Env.newEnv(EnvOption.declarations(declarations));
        final Env.AstIssuesTuple parsed = env.parse(expression);
        if (parsed.hasIssues()) {
            throw new IllegalArgumentException(
                    "invalid CEL expression \"" + expression + "\": " + parsed.getIssues());
        }
        final Env.AstIssuesTuple typeChecked = env.check(parsed.getAst());
        if (typeChecked.hasIssues()) {
            throw new IllegalArgumentException(
                    "invalid CEL expression \"" + expression + "\": " + typeChecked.getIssues());
        }
        final ResultKind resultKind = resultKindOf(typeChecked.getAst().getResultType());
        try {
            final Script script = HOST.buildScript(expression).withDeclarations(declarations).build();
            return new CelExpression(script, List.copyOf(bindings), resultKind);
        } catch (final ScriptCreateException e) {
            throw new IllegalArgumentException("invalid CEL expression \"" + expression + "\": " + e.getMessage(), e);
        }
    }

    /**
     * The static (checked) result kind of this expression — known without evaluating a row.
     *
     * @return the kind of value {@link #eval} yields
     */
    public ResultKind resultKind() {
        return resultKind;
    }

    private static ResultKind resultKindOf(final Type type) {
        if (type.getTypeKindCase() == Type.TypeKindCase.NULL) {
            return ResultKind.NULL;
        }
        if (type.getTypeKindCase() != Type.TypeKindCase.PRIMITIVE) {
            return ResultKind.OTHER;
        }
        // UINT64 is deliberately NOT mapped to INT: there is no unsigned carrier, and CEL-Java hands an
        // unsigned back as a signed Java long, so a large uint would wrap negative — force an explicit
        // int(...) cast by classifying it OTHER (a uint-typed filter/derive result is then rejected).
        return switch (type.getPrimitive()) {
            case BOOL -> ResultKind.BOOL;
            case INT64 -> ResultKind.INT;
            case DOUBLE -> ResultKind.DOUBLE;
            case STRING -> ResultKind.STRING;
            default -> ResultKind.OTHER;
        };
    }

    /**
     * Evaluate against {@code row}, returning the raw CEL result (Long / Double / Boolean / String).
     *
     * @param row the row whose columns bind the variables; an absent column binds to its type's zero
     * @return the expression's value
     * @throws IllegalStateException if a column's value cannot be bound (it is not its declared carrier,
     *         or a decimal is outside the double range), or evaluation fails
     */
    public Object eval(final FieldMap row) {
        final Map<String, Object> arguments = new HashMap<>();
        for (final Binding binding : bindings) {
            try {
                arguments.put(binding.column(), binding.marshaller().apply(row.get(binding.column())));
            } catch (final RuntimeException e) {
                throw new IllegalStateException(
                        "binding column '" + binding.column() + "' failed: " + e.getMessage(), e);
            }
        }
        try {
            return script.execute(Object.class, arguments);
        } catch (final ScriptException e) {
            throw new IllegalStateException("CEL evaluation failed: " + e.getMessage(), e);
        }
    }

    /**
     * Evaluate as a boolean predicate (for filters); fails if the expression is not boolean-typed.
     *
     * @param row the row whose columns bind the variables
     * @return whether the row satisfies the predicate
     * @throws IllegalStateException if the result is not a boolean, or {@link #eval} fails
     */
    public boolean evalBoolean(final FieldMap row) {
        final Object result = eval(row);
        if (result instanceof final Boolean bool) {
            return bool;
        }
        throw new IllegalStateException("CEL expression did not evaluate to a boolean: " + result);
    }

    /** The binding for a column, or {@code null} for a type with no CEL carrier (the caller skips it). */
    private static @Nullable Binding bindingFor(final String column, final FieldType type) {
        // Marshallers cast to the declared carrier so a mistyped value fails loudly (caught in eval with the
        // column name) rather than flowing into CEL as the wrong type. TIMESTAMP/BYTES/ENUM have no scalar CEL
        // carrier, so they return null: compile() leaves them undeclared (they stay in the row/schema but
        // can't be referenced) rather than rejecting every expression that merely shares a schema with one.
        return switch (type) {
            case INT64 -> new Binding(column, Decls.Int, value -> value == null ? Long.valueOf(0L) : (Long) value);
            case FLOAT64 -> new Binding(column, Decls.Double,
                    value -> value == null ? Double.valueOf(0.0) : (Double) value);
            case DECIMAL -> new Binding(column, Decls.Double,
                    value -> value == null ? 0.0 : toFiniteDouble((BigDecimal) value));
            case STRING -> new Binding(column, Decls.String, value -> value == null ? "" : (String) value);
            case BOOL -> new Binding(column, Decls.Bool, value -> value != null && (Boolean) value);
            case TIMESTAMP, ENUM, BYTES -> null;
        };
    }

    private static double toFiniteDouble(final BigDecimal value) {
        final double d = value.doubleValue();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("decimal value is out of double range: " + value);
        }
        return d;
    }
}
