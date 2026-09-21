package com.soliscode.webui.monolith;

import java.util.Optional;
import java.util.function.Function;

import com.soliscode.webui.metadata.DeclaredFeed;
import com.soliscode.webui.plugin.host.ScopeState;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * What one subscription should say about its rows, given every scope it READS (ADR-0035 slice 5c-ii).
 *
 * <p>A pure function of three inputs, deliberately: it is where the slice's whole decision lives, it
 * is the part most worth testing exhaustively, and a session is an expensive place to test anything.
 * {@link ResumableSession} keeps the delivery — the locks, the suppression, the frame — and calls
 * this for the value.
 *
 * <p><strong>Three values, and the precedence is the design.</strong> A known truncation WINS: a
 * route that could not be resolved, or an input that has not spoken, must not suppress a truncation
 * something actually reported. Only then does unknown win over wholeness. And "unknown" is answered
 * with SILENCE rather than with a value, because {@code SUB_STATE} carries a boolean and there is
 * nowhere to put a third state — so an empty answer means "send nothing, leave the client holding
 * what it holds", which is the correct reading of a signal defined as persistent.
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
    static Optional<Boolean> of(final VirtualScopeContract.Reads reads,
            final Function<String, Optional<DeclaredFeed>> feedOf,
            final Function<TableScope, Optional<ScopeState>> stateOf) {
        if (reads == null) {
            return Optional.empty();
        }
        // An unnameable table matters only if it could have reported anything. A PUSH one never
        // can, so counting it would mean this subscription could never return "whole" again — and
        // therefore could never CLEAR a truncation a client already holds. Permanent, not the
        // transient latch this design accepts.
        boolean unknown = reads.unresolved().stream()
                .anyMatch(table -> feedOf.apply(table).map(DeclaredFeed::isPull).orElse(true));
        for (final TableScope scope : reads.scopes()) {
            final Optional<DeclaredFeed> feed = feedOf.apply(scope.tableId());
            if (feed.isEmpty()) {
                unknown = true;
                continue;
            }
            if (!feed.get().isPull()) {
                continue;   // a push stream materialises nothing, so it has nothing to report
            }
            final Optional<ScopeState> state = stateOf.apply(scope);
            if (state.isEmpty() || !state.get().known()) {
                // Absent (never materialised, or released) and UNREAD are the same answer to this
                // question: nobody has told us anything about these rows.
                unknown = true;
                continue;
            }
            if (state.get().incomplete()) {
                return Optional.of(true);   // a known truncation beats every unknown
            }
        }
        // Vacuously true when nothing pull is read at all, and that is the point: such a
        // subscription sends `false`, which the per-sub suppression turns into silence for a client
        // that was never told anything and into a CLEAR for one still holding a truncation from
        // before an activation left it reading no pull scope. Returning "no opinion" there would
        // strand that client on a badge nothing can take back.
        return unknown ? Optional.empty() : Optional.of(false);
    }
}
