package com.soliscode.webui.monolith;

import java.util.Optional;
import java.util.function.Function;

import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.plugin.host.ScopeState;
import com.soliscode.webui.protocol.v1.SubState;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * What one subscription should say about its rows, given every scope it READS (ADR-0035 slice 5c-ii).
 *
 * <p>A pure function of three inputs, deliberately: it is where the slice's whole decision lives, it
 * is the part most worth testing exhaustively, and a session is an expensive place to test anything.
 * {@link ResumableSession} keeps the delivery — the locks, the suppression, the frame — and calls
 * this for the value.
 *
 * <p><strong>Two independent facts, not a ranked cascade</strong> (slice 3b-i). `SUB_STATE` carries
 * both since 1.21, so nothing has to be dropped to fit: a truncated prefix beside an input that has
 * not spoken reports truncated AND pending. The delivery tier decides what an older client sees.
 *
 * <p><strong>The asymmetry is deliberate and it can stick.</strong> Wholeness does not beat an
 * unknown, so one read scope that is permanently UNREAD or absent — a source whose plugin failed to
 * start, or one that is simply down — latches a subscription at {@code incomplete} even after the
 * truncated member goes whole. That is accepted: the alternative is clearing a truncation on the
 * authority of a source that has not spoken, and {@code TABLE_STATUS: ERROR} is the signal that
 * explains the wait.
 */
final class SubscriptionDataState {

    private SubscriptionDataState() {
    }

    /**
     * The value to send, or empty to send NOTHING.
     *
     * @param reads  what the subscription reads, or null when it reads nothing NAMEABLE — a virtual
     *               id this activation no longer serves, whose fence has not landed yet. That is not
     *               an EMPTY read set: an empty one is vacuously whole, and telling a subscription
     *               on a table this server has forgotten that its rows are complete is the fail-open
     *               direction this distinction exists to refuse
     * @param feedOf what a physical table declares, or empty when it is not a source table in this
     *               activation's document — which is UNKNOWN, not "push". A boolean classifier
     *               answered false for push, for not-served, for a virtual id and for a source not
     *               yet reconciled, and only the first of those is ignorable
     * @param stateOf the scope's materialised state, or empty when nothing holds it
     */
    /**
     * The frame an attached client of this vintage should be sent, or null to send NOTHING.
     *
     * <p>THE LEGACY PROJECTION lives here, with the meaning, and not at the socket: below 1.21 the
     * frame carries `incomplete` alone, and it is withheld exactly when something is unknown and
     * nothing is cut. That reproduces what such a client sees today — 5c-ii's case 3 was silence for
     * the same reason, because one boolean had nowhere to put a third state. A 1.20 client that
     * received `{incomplete:false}` there would read it as a CLEAR of a truncation it holds.
     *
     * @param modern whether the bound client negotiated a minor that understands `pending`
     */
    static SubState frameFor(final DataState state, final boolean modern) {
        if (!modern && state.pending() && !state.incomplete()) {
            return null;
        }
        final SubState.Builder building = SubState.newBuilder().setIncomplete(state.incomplete());
        if (modern) {
            building.setPending(state.pending());
        }
        return building.build();
    }

    /**
     * The two facts, computed side by side.
     *
     * @param incomplete some read scope reported TRUNCATED — the rows held are a prefix
     * @param pending    some read scope is UNKNOWN, so this subscription lacks the AUTHORITY to
     *                   treat zero rows as final
     */
    record DataState(boolean incomplete, boolean pending) {

        static final DataState WHOLE = new DataState(false, false);
    }

    /**
     * What this subscription should say about its rows.
     *
     * <p><strong>No precedence, because there is nothing left to rank.</strong> The three-valued
     * cascade — truncation wins, then unknown, then whole — existed only because ONE boolean had to
     * carry three states. With two fields they are independent facts, and the cascade was lossy: it
     * reported "not pending" whenever a truncation won, dropping the unknown side of the answer. A
     * truncated prefix beside an input that has not spoken is BOTH, and now says so.
     *
     * @param reads  what the subscription reads, or null when it reads nothing NAMEABLE — a virtual
     *               id this activation no longer serves. That is not an EMPTY read set: an empty one
     *               is vacuously whole, while this one cannot say anything at all, so it is PENDING
     * @param feedOf what a physical table declares, or empty when it is not a source table in this
     *               activation's document — which is UNKNOWN, not "push"
     * @param stateOf the scope's materialised state, or empty when nothing holds it
     */
    static DataState of(final VirtualScopeContract.Reads reads,
            final Function<String, Optional<DeclaredFeed>> feedOf,
            final Function<TableScope, Optional<ScopeState>> stateOf) {
        if (reads == null) {
            return new DataState(false, true);
        }
        boolean incomplete = false;
        boolean pending = !reads.unresolved().isEmpty() && reads.unresolved().stream()
                .anyMatch(table -> feedOf.apply(table).map(DeclaredFeed::isPull).orElse(true));
        for (final TableScope scope : reads.scopes()) {
            final Optional<DeclaredFeed> feed = feedOf.apply(scope.tableId());
            if (feed.isEmpty()) {
                pending = true;   // not a source table in this document: cannot say
                continue;
            }
            if (!feed.get().isPull()) {
                continue;   // a push stream materialises nothing, so it has nothing to report
            }
            final Optional<ScopeState> state = stateOf.apply(scope);
            if (state.isEmpty() || !state.get().known()) {
                // Absent (never materialised, or released) and UNREAD are the same answer here:
                // nobody has told us anything about these rows.
                pending = true;
                continue;
            }
            if (state.get().incomplete()) {
                incomplete = true;   // and KEEP SCANNING: `pending` is a separate question
            }
        }
        // Reading no pull scope at all is vacuously whole — the push-table case, which a client
        // that was never told anything already renders correctly.
        return new DataState(incomplete, pending);
    }
}
