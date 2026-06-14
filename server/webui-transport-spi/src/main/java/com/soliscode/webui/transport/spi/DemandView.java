package com.soliscode.webui.transport.spi;

import java.util.Set;

/** Adapter-side view of the demanded-table union across all UI servers. */
public interface DemandView {

    Set<String> demandedTables();
}
