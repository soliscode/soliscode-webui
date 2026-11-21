/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/** An immutable (key, full-row) tuple — the unit ordered by the view's sort tree. */
record Row(RecordKey key, FieldMap fields) {
}
