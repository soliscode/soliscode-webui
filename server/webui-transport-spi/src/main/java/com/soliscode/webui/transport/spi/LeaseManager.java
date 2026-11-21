/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * Adapter-side election of one active member per singleton source within an adapter group (plugin-host.md
 * §adapterGroup). The plugin host asks for a {@link SourceLease} per leased source and drives it; the
 * transport provides the coordination substrate (a compacted bus lock topic for Kafka; a shared in-memory
 * registry in-process).
 */
public interface LeaseManager {

    /**
     * A lease handle for {@code sourceId} contended for as {@code memberId}. Distinct members (adapter
     * instances) contend for the same {@code sourceId}; the caller drives it via {@link SourceLease}.
     *
     * @param sourceId the singleton source being contended for
     * @param memberId the adapter instance contending for it
     * @return the lease handle for that member; close it to step down
     */
    SourceLease lease(String sourceId, String memberId);
}
