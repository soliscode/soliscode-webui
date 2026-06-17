package com.soliscode.webui.plugin.host;

import java.util.Set;

/**
 * Something the {@link DemandRouter} can route demanded tables to — implemented by {@link SourceRuntime}
 * (which filters the union to the tables it serves). A seam so the router can be tested against fakes
 * without standing up real sources.
 */
@FunctionalInterface
public interface DemandTarget {

    /** Declare the full set of demanded tables (full-set, idempotent). */
    void demand(Set<String> tableIds);
}
