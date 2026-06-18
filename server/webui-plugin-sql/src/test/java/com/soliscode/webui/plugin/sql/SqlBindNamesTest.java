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
}
