/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

/**
 * A subscription the SERVER dropped: its id, and the table it was reading (#100).
 *
 * <p>Top-level rather than nested, because four classes' worth of callers name it and a nested type
 * would need a same-package import that {@code RedundantImport} may or may not accept depending on how
 * it reads a nested path — not a thing to make a build depend on.
 *
 * @param tableRef the table it was reading, or EMPTY when the dropping thread could not say — which is
 *                 a real state for a pooled re-authorization landing while a binding is being moved
 *                 (#233), and the reason {@link SubscriptionRejects#stale} does not name a table it
 *                 does not know
 */
record DroppedSub(int subId, String tableRef) {
}
