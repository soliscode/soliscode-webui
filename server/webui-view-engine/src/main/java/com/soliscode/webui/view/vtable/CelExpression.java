package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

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
 * {@link BigDecimal}). Only the scalar types used by expressions are supported (int, double, decimal,
 * string, bool); a column of any other type is rejected at compile. An absent column binds to its type's
 * zero value, so an expression over a missing column evaluates rather than failing.
 */
public final class CelExpression {

    private static final ScriptHost HOST = ScriptHost.newBuilder().build();

    /** A declared column: its CEL variable type and the row-value → CEL-argument marshaller. */
    private record Binding(String column, Type celType, Function<Object, Object> marshaller) {
    }

    private final Script script;
    private final List<Binding> bindings;

    private CelExpression(final Script compiledScript, final List<Binding> columnBindings) {
        this.script = compiledScript;
        this.bindings = columnBindings;
    }

    /** Compile {@code expression} with {@code schema}'s columns as typed variables. */
    public static CelExpression compile(final String expression, final Map<String, FieldType> schema) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(schema, "schema");
        final List<Binding> bindings = new ArrayList<>();
        final List<Decl> declarations = new ArrayList<>();
        schema.forEach((column, type) -> {
            final Binding binding = bindingFor(column, type);
            bindings.add(binding);
            declarations.add(Decls.newVar(column, binding.celType()));
        });
        try {
            final Script script = HOST.buildScript(expression).withDeclarations(declarations).build();
            return new CelExpression(script, List.copyOf(bindings));
        } catch (final ScriptCreateException e) {
            throw new IllegalArgumentException("invalid CEL expression \"" + expression + "\": " + e.getMessage(), e);
        }
    }

    /** Evaluate against {@code row}, returning the raw CEL result (Long / Double / Boolean / String). */
    public Object eval(final FieldMap row) {
        final Map<String, Object> arguments = new HashMap<>();
        for (final Binding binding : bindings) {
            arguments.put(binding.column(), binding.marshaller().apply(row.get(binding.column())));
        }
        try {
            return script.execute(Object.class, arguments);
        } catch (final ScriptException e) {
            throw new IllegalStateException("CEL evaluation failed: " + e.getMessage(), e);
        }
    }

    /** Evaluate as a boolean predicate (for filters); fails if the expression is not boolean-typed. */
    public boolean evalBoolean(final FieldMap row) {
        final Object result = eval(row);
        if (result instanceof final Boolean bool) {
            return bool;
        }
        throw new IllegalStateException("CEL expression did not evaluate to a boolean: " + result);
    }

    private static Binding bindingFor(final String column, final FieldType type) {
        return switch (type) {
            case INT64 -> new Binding(column, Decls.Int, value -> value == null ? 0L : value);
            case FLOAT64 -> new Binding(column, Decls.Double, value -> value == null ? 0.0 : value);
            case DECIMAL -> new Binding(column, Decls.Double,
                    value -> value == null ? 0.0 : ((BigDecimal) value).doubleValue());
            case STRING -> new Binding(column, Decls.String, value -> value == null ? "" : value);
            case BOOL -> new Binding(column, Decls.Bool, value -> value != null && (Boolean) value);
            default -> throw new IllegalArgumentException(
                    "column '" + column + "': type " + type + " is not supported in expressions");
        };
    }
}
