/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionTest {

    @Test
    void parsesAndRoundTrips() {
        final Version v = Version.parse("1.2.3");
        assertEquals(new Version(1, 2, 3), v);
        assertEquals("1.2.3", v.toString());
    }

    @Test
    void rejectsMalformedAndNegative() {
        assertThrows(IllegalArgumentException.class, () -> Version.parse("1.2"));
        // Trailing empty parts count: a plain split dropped them and read "1.2.3." as 1.2.3.
        assertThrows(IllegalArgumentException.class, () -> Version.parse("1.2.3."));
        assertThrows(IllegalArgumentException.class, () -> Version.parse("1.2."));
        assertThrows(IllegalArgumentException.class, () -> new Version(-1, 0, 0));
    }

    @Test
    void loadPolicyRequiresSameMajorAndAtLeastMinor() {
        // plugin built against 1.2 loads on host 1.2 and 1.5, not 1.1 or 2.0.
        assertTrue(Version.of(1, 2, 0).isLoadableOn(Version.of(1, 2, 9)));
        assertTrue(Version.of(1, 2, 0).isLoadableOn(Version.of(1, 5, 0)));
        assertFalse(Version.of(1, 2, 0).isLoadableOn(Version.of(1, 1, 0)));
        assertFalse(Version.of(1, 2, 0).isLoadableOn(Version.of(2, 0, 0)));
    }
}
