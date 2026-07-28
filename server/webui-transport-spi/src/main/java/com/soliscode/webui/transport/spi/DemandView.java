package com.soliscode.webui.transport.spi;

import java.util.Set;

/** Adapter-side view of the demanded-table union across all UI servers. */
public interface DemandView {

    Set<String> demandedTables();

    /**
     * Register a best-effort change hint (#45): {@code listener} is invoked when the demanded union MAY have
     * changed, so an adapter that otherwise polls {@link #demandedTables()} can re-read it promptly (e.g. so a
     * republish's new demand takes effect at once rather than on the next poll). The hint is advisory — the
     * listener must re-read {@link #demandedTables()} and tolerate spurious calls (it may fire when the union
     * is unchanged, and a transport may coalesce or drop hints). The default is a no-op — a transport without
     * a push signal relies on the caller's polling. Close the returned handle to unregister.
     */
    default AutoCloseable onChange(final Runnable listener) {
        return () -> {
            // no push signal — the adapter's periodic poll picks up changes
        };
    }
}
