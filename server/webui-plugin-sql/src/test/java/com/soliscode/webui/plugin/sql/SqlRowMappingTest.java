/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link SqlPlugin#rowToFieldMap}: each JDBC type is read as its carrier, and a SQL NULL of any type is
 * left out of the row (the getter's {@code wasNull} for a primitive, a null reference otherwise). The
 * result set is a proxy over one row, so the mapping is pinned without a database.
 */
class SqlRowMappingTest {

    /** One column of the single row: its label, JDBC type and value (null for SQL NULL). */
    private record Column(String label, int sqlType, Object value) {
    }

    private static final List<Column> TYPED = List.of(
            new Column("big", Types.BIGINT, 7L),
            new Column("dbl", Types.DOUBLE, 1.5),
            new Column("real", Types.REAL, 2.5),
            new Column("dec", Types.NUMERIC, new BigDecimal("3.25")),
            new Column("flag", Types.BOOLEAN, true),
            new Column("bit", Types.BIT, false),
            new Column("ts", Types.TIMESTAMP, Timestamp.from(Instant.ofEpochSecond(10, 123_456_789))),
            new Column("txt", Types.VARCHAR, "hi"));

    @Test
    void eachTypeIsReadAsItsCarrier() throws SQLException {
        final FieldMap row = map(TYPED);
        assertEquals(7L, row.getLong("big"));
        assertEquals(1.5, row.getDouble("dbl"));
        assertEquals(2.5, row.getDouble("real"));
        assertEquals(new BigDecimal("3.25"), row.getDecimal("dec"));
        assertEquals(true, row.getBool("flag"));
        assertEquals(false, row.getBool("bit"));
        assertEquals(10_123_456L, row.getLong("ts"), "a timestamp is epoch micros");
        assertEquals("hi", row.getString("txt"));
        assertEquals(TYPED.stream().map(Column::label).toList(), List.copyOf(row.columns()));
    }

    @Test
    void aSqlNullOfEveryTypeIsLeftOut() throws SQLException {
        final List<Column> nulls = TYPED.stream().map(c -> new Column(c.label(), c.sqlType(), null)).toList();
        assertEquals(FieldMap.empty(), map(nulls));
    }

    @Test
    void theTypeTableMapsEachFamilyAndDefaultsToString() {
        for (final int type : new int[] {Types.BIGINT, Types.INTEGER, Types.SMALLINT, Types.TINYINT}) {
            assertEquals(FieldType.INT64, SqlPlugin.fieldType(type));
        }
        for (final int type : new int[] {Types.DOUBLE, Types.FLOAT, Types.REAL}) {
            assertEquals(FieldType.FLOAT64, SqlPlugin.fieldType(type));
        }
        assertEquals(FieldType.DECIMAL, SqlPlugin.fieldType(Types.DECIMAL));
        assertEquals(FieldType.BOOL, SqlPlugin.fieldType(Types.BOOLEAN));
        assertEquals(FieldType.TIMESTAMP, SqlPlugin.fieldType(Types.TIMESTAMP_WITH_TIMEZONE));
        assertEquals(FieldType.STRING, SqlPlugin.fieldType(Types.BLOB));
    }

    private static FieldMap map(final List<Column> columns) throws SQLException {
        final boolean[] wasNull = new boolean[1];
        final ResultSetMetaData meta = (ResultSetMetaData) Proxy.newProxyInstance(
                SqlRowMappingTest.class.getClassLoader(), new Class<?>[] {ResultSetMetaData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getColumnCount" -> columns.size();
                    case "getColumnLabel" -> columns.get((int) args[0] - 1).label();
                    case "getColumnType" -> columns.get((int) args[0] - 1).sqlType();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        final ResultSet rs = (ResultSet) Proxy.newProxyInstance(
                SqlRowMappingTest.class.getClassLoader(), new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> {
                    if ("wasNull".equals(method.getName())) {
                        return wasNull[0];
                    }
                    final Object value = columns.get((int) args[0] - 1).value();
                    wasNull[0] = value == null;
                    return switch (method.getName()) {
                        case "getLong" -> value == null ? 0L : value;
                        case "getDouble" -> value == null ? 0.0 : value;
                        case "getBoolean" -> value == null ? Boolean.FALSE : value;
                        case "getBigDecimal", "getTimestamp", "getString" -> value;
                        default -> throw new UnsupportedOperationException(method.getName()
                                + Arrays.toString(method.getParameterTypes()));
                    };
                });
        return SqlPlugin.rowToFieldMap(rs, meta);
    }
}
