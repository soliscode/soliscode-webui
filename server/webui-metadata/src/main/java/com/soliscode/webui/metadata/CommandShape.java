/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Set;

/**
 * What a publish check needs to know of one {@code commands[]} entry: its param ids and which of them are
 * required (ADR-0048 D2: a pack view's mapping has no form, so it must bind every required param).
 *
 * @param params   every declared param id
 * @param required the params declared {@code required: true}
 */
record CommandShape(Set<String> params, Set<String> required) {
    CommandShape {
        params = Set.copyOf(params);
        required = Set.copyOf(required);
    }
}
