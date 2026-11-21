/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The SQL-aware named-parameter scanner: bind only real {@code :name} placeholders. */
class SqlBindNamesTest {

    @Test
    void rewritesNamedParametersInOrder() {
        final var bound = SqlPlugin.bindNames("SELECT * FROM t WHERE a = :x AND b = :y");
        assertEquals("SELECT * FROM t WHERE a = ? AND b = ?", bound.sql());
        assertEquals(List.of("x", "y"), bound.params());
    }

    @Test
    void leavesColonsInsideStringLiteralsAlone() {
        final var bound = SqlPlugin.bindNames("SELECT ':x' AS lit WHERE a = :y");
        assertEquals("SELECT ':x' AS lit WHERE a = ?", bound.sql());
        assertEquals(List.of("y"), bound.params());
    }

    @Test
    void handlesDoubledQuoteEscapesInStrings() {
        final var bound = SqlPlugin.bindNames("SELECT 'it''s :x' WHERE a = :y");
        assertEquals("SELECT 'it''s :x' WHERE a = ?", bound.sql());
        assertEquals(List.of("y"), bound.params());
    }

    @Test
    void preservesCastsAndQuotedIdentifiers() {
        final var bound = SqlPlugin.bindNames("SELECT a::text, \":w\" FROM t WHERE a = :z");
        assertEquals("SELECT a::text, \":w\" FROM t WHERE a = ?", bound.sql());
        assertEquals(List.of("z"), bound.params());
    }

    @Test
    void skipsLineAndBlockComments() {
        final var bound = SqlPlugin.bindNames("SELECT a -- :c\n/* :d */ FROM t WHERE a = :w");
        assertEquals("SELECT a -- :c\n/* :d */ FROM t WHERE a = ?", bound.sql());
        assertEquals(List.of("w"), bound.params());
    }

    @Test
    void skipsDollarQuotedStrings() {
        final var bound = SqlPlugin.bindNames("SELECT $tag$ :nope $tag$ AS body WHERE a = :real");
        assertEquals("SELECT $tag$ :nope $tag$ AS body WHERE a = ?", bound.sql());
        assertEquals(List.of("real"), bound.params());
    }

    /** A lone {@code -}, {@code /} or {@code :} is ordinary text, at the end of the string too. */
    @Test
    void loneOperatorCharactersAreText() {
        final var bound = SqlPlugin.bindNames("SELECT a - b / c, x :1 FROM t WHERE a = :p -");
        assertEquals("SELECT a - b / c, x :1 FROM t WHERE a = ? -", bound.sql());
        assertEquals(List.of("p"), bound.params());
        assertEquals(new SqlPlugin.BoundSql("a /", List.of()), SqlPlugin.bindNames("a /"));
        assertEquals(new SqlPlugin.BoundSql("a :", List.of()), SqlPlugin.bindNames("a :"));
    }

    /** A comment or quote left open runs to the end of the string, hiding what follows. */
    @Test
    void anUnterminatedCommentOrQuoteRunsToTheEnd() {
        assertEquals(new SqlPlugin.BoundSql("a = ? -- :x", List.of("p")), SqlPlugin.bindNames("a = :p -- :x"));
        assertEquals(new SqlPlugin.BoundSql("a = ? /* :x *", List.of("p")), SqlPlugin.bindNames("a = :p /* :x *"));
        assertEquals(new SqlPlugin.BoundSql("a = ? ':x", List.of("p")), SqlPlugin.bindNames("a = :p ':x"));
    }

    /** A {@code *} inside a block comment does not close it; only {@code *}{@code /} does. */
    @Test
    void aStarInsideABlockCommentDoesNotCloseIt() {
        final var bound = SqlPlugin.bindNames("/* a * :x */ :y");
        assertEquals("/* a * :x */ ?", bound.sql());
        assertEquals(List.of("y"), bound.params());
    }

    /**
     * A {@code $} that does not open a dollar quote is text: no closing {@code $}, a tag that is not an
     * identifier (a {@code $1} positional marker's tail), or a tag never closed. The empty tag is one.
     */
    @Test
    void onlyAWellFormedClosedDollarQuoteHidesItsBody() {
        assertEquals(new SqlPlugin.BoundSql("$ ?", List.of("x")), SqlPlugin.bindNames("$ :x"));
        assertEquals(new SqlPlugin.BoundSql("$1 + ? $", List.of("x")), SqlPlugin.bindNames("$1 + :x $"));
        assertEquals(new SqlPlugin.BoundSql("$t$ ?", List.of("x")), SqlPlugin.bindNames("$t$ :x"));
        assertEquals(new SqlPlugin.BoundSql("$$ :x $$ ?", List.of("y")), SqlPlugin.bindNames("$$ :x $$ :y"));
    }
}
