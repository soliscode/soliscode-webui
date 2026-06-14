package com.soliscode.webui.view;

import java.math.BigDecimal;
import java.util.Arrays;

/**
 * Total ordering over {@link com.soliscode.webui.common.field.FieldMap} carrier values for view
 * sorting. Nulls sort first; numbers compare numerically across {@code Long}/{@code Double}/
 * {@code BigDecimal}; same-typed {@link Comparable}s (strings, booleans) use natural order; byte
 * arrays compare lexicographically. The ordering is deterministic for any pair (doc 06 determinism).
 */
final class FieldValues {

    private FieldValues() {
    }

    static int compare(final Object a, final Object b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return -1;
        }
        if (b == null) {
            return 1;
        }
        if (a instanceof final byte[] ba && b instanceof final byte[] bb) {
            return Arrays.compare(ba, bb);
        }
        if (a instanceof final Number na && b instanceof final Number nb) {
            return toBigDecimal(na).compareTo(toBigDecimal(nb));
        }
        if (a.getClass() == b.getClass() && a instanceof final Comparable<?> ca) {
            @SuppressWarnings("unchecked")
            final Comparable<Object> comparable = (Comparable<Object>) ca;
            return comparable.compareTo(b);
        }
        return a.toString().compareTo(b.toString());
    }

    private static BigDecimal toBigDecimal(final Number n) {
        if (n instanceof final BigDecimal bd) {
            return bd;
        }
        if (n instanceof Double || n instanceof Float) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        return BigDecimal.valueOf(n.longValue());
    }
}
