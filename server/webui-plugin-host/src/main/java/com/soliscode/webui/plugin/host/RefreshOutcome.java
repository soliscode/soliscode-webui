/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

/**
 * What became of a manual re-read of one scope (ADR-0035 slice 4d) — the part the HOST can answer.
 *
 * <p>The tier above adds the outcomes only it can know (no such subscription, rate limited, nothing
 * refreshable here) and maps the whole set onto the wire. Kept out of the protocol types on purpose:
 * the plugin host is the adapter tier and does not speak SWP.
 */
public enum RefreshOutcome {

    /** A read completed and its diff was applied. */
    APPLIED,

    /** The source failed the read. The previous rows stay (§4) — a failed refresh is not data loss. */
    SOURCE_FAILED,

    /** The scope was released, the source restarted, or the host is closing. */
    CANCELLED
}
