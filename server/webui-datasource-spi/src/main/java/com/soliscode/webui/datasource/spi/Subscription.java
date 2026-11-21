/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

/** Handle for an active SUBSCRIBE stream; {@link #close()} stops delivery and releases resources. */
public interface Subscription extends AutoCloseable {

    /**
     * Re-point this subscription at a new scope without tearing it down (ADR-0035 §2).
     *
     * <p><strong>THE HOST DOES NOT CALL THIS. Implementing it buys nothing</strong> (#222, ADR-0039).
     * This javadoc used to say the host calls it and catches the default's throw; it never did. ADR-0035
     * §2 said it twice more — in its interface comment and in the prose below it — so the claim stood in
     * three places and was wrong in all of them from the day the method landed.
     *
     * <p>It is not an oversight that can be wired, which is why the method is discouraged rather than
     * removed. The host reconciles a <em>set</em> of scopes — {@code SourceRuntime.applyDemanded(Set<
     * TableScope>)} opens the scopes that appeared and closes the ones that went away — so a scope
     * change at this boundary already IS close-then-reopen. ADR-0035's own slice list rejected the
     * alternative on its merits: "two viewers on two directories need both scopes live at once, which
     * one stream cannot represent", and "a router that tried to infer a re-point from a set difference
     * would be guessing which of two scope changes was the same viewer." Aggregated demand has no
     * viewer identity to re-point, and never will.
     *
     * <p><strong>Not to be confused with the client's {@code PanelStore.repoint()}</strong> (ADR-0016),
     * which is live, correct and unrelated: it is how a browser drops the old scope's rows on a
     * re-scope. ADR-0035 §4's "a re-point CLEARS; it does not diff" is about that one. The two share a
     * name across two tiers, and conflating them is easy enough that the review which found this method
     * dead did it in its own issue report.
     *
     * <p>Kept rather than deleted because removing a published SPI method is a breaking change under
     * plugin-spi.md §SPI versioning — a major bump plus a dual-support release cycle — and every plugin
     * declares SPI 0.x, so a major bump would stop them all loading. That is a steep price for deleting
     * surface that costs nothing to leave in place, now that it says what it does.
     *
     * @param params the new scope's params
     * @throws UnsupportedOperationException always, in the default — and nothing calls it
     * @deprecated the host never invokes this; a source needing to avoid an expensive reopen has no way
     *     to ask for that today, and should say so on #222 rather than implement this
     */
    @Deprecated
    default void repoint(final com.soliscode.webui.common.field.FieldMap params) {
        throw new UnsupportedOperationException("this subscription cannot be re-pointed");
    }

    /**
     * Stops delivery and releases resources. Idempotent.
     *
     * <p>Like {@link DataSourcePlugin#stop()}, close() cancels future work and ceases delivery promptly
     * but need not be synchronous with an <em>already in-flight</em> callback — a run that has begun may
     * complete after close() returns ({@link ScheduledHandle#cancel()}). A caller needing a strict cutoff
     * must fence the listener.
     */
    @Override
    void close();
}
