/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.expr;

import java.util.List;

/**
 * The action-expression tree (ADR-0019 Phase B; ADR-0055 D3): the Java twin of {@code expr/src/ast.ts}, built
 * by {@link ExprParser} and walked by {@link Expr}. A group produces no node of its own (the parser returns
 * the inner node), as on the TS side.
 */
sealed interface Node permits Node.Num, Node.Str, Node.Bool, Node.Null, Node.Ident, Node.Member,
        Node.Index, Node.Call, Node.ListLit, Node.Unary, Node.Binary {

    /** A number literal, as JS {@code Number(text)} reads it. */
    record Num(double value) implements Node { }

    /** A string literal, escapes already resolved. */
    record Str(String value) implements Node { }

    /** {@code true} or {@code false}. */
    record Bool(boolean value) implements Node { }

    /** {@code null}. */
    record Null() implements Node { }

    /** A free root read from the context. */
    record Ident(String name) implements Node { }

    /** {@code object.property}. */
    record Member(Node object, String property) implements Node { }

    /** {@code object[index]}. */
    record Index(Node object, Node index) implements Node { }

    /** {@code size(arg)} or {@code has(arg)}: the parser guarantees exactly one argument. */
    record Call(String callee, Node arg) implements Node { }

    /** A list literal. */
    record ListLit(List<Node> elements) implements Node {
        public ListLit {
            elements = List.copyOf(elements);
        }
    }

    /** {@code !operand} or {@code -operand}. */
    record Unary(String op, Node operand) implements Node { }

    /** A binary operator, {@code in} included. */
    record Binary(String op, Node left, Node right) implements Node { }
}
