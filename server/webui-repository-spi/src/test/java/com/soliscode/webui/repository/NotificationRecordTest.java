/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins the principal normalization: a null principal column becomes the empty string (the store keys
 * principals in a primary key, where SQL NULLs are distinct — see {@link NotificationRecord}).
 */
final class NotificationRecordTest {

    @Test
    void nullPrincipalsNormalizeToEmpty() {
        final NotificationRecord record = new NotificationRecord("n-1", null, null, "app", "{}", 1L);
        assertEquals("", record.userId());
        assertEquals("", record.role());
    }

    @Test
    void presentPrincipalsAreKept() {
        final NotificationRecord record = new NotificationRecord("n-1", "u-1", "trader", "app", "{}", 1L);
        assertEquals("u-1", record.userId());
        assertEquals("trader", record.role());
    }
}
