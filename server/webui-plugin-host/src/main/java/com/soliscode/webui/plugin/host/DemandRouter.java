package com.soliscode.webui.plugin.host;

import java.time.Duration;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.transport.spi.DemandView;

/**
 * Drives source subscriptions from bus demand (plugin-host.md: "demand signaling in"). On a host-level
 * scheduler it polls the {@link DemandView} — the only handle the Transport SPI exposes, a point-in-time
 * snapshot with no change callback — and, when the demanded-table union changes, fans the full union out
 * to every running source. Each {@link DemandTarget} (a {@link SourceRuntime}) intersects the union with
 * the tables it serves, so routing the whole union to all sources is correct and cheap.
 *
 * <p>For the Kafka path the transport materializes the union locally from the compacted demand topic and
 * exposes it through the same {@code DemandView}, so this poll stays the host's single demand entry point
 * regardless of tier; a push/watch API can be added later behind {@code DemandView} without touching the
 * host.
 *
 * <p>Per-source fan-out runs as an isolated task on the scheduler rather than inline on the poll thread,
 * so a source whose reconcile blocks in a slow plugin {@code subscribe} cannot stall demand propagation
 * to the others. The task hands each target a {@link Supplier} of {@link #latest} rather than a captured
 * set: the target reads it under its own lock, so however the scheduler orders or overlaps the tasks,
 * the last lock-acquirer reads the freshest value and every target converges (reconcile is idempotent
 * full-set). {@link #latest} is the single source of truth for both detection and application — it only
 * ever holds a union a poll observed, so a target can never settle on a transient the detector missed
 * (which a live read under the lock would allow). It is seeded at {@link #start()} so a source that
 * starts before the first periodic poll still catches up to demand already on the bus.
 */
final class DemandRouter implements AutoCloseable {

    private final DemandView demandView;
    private final Scheduler scheduler;
    private final Duration pollInterval;
    private final Supplier<Collection<DemandTarget>> targets;
    private final AtomicReference<Set<String>> latest = new AtomicReference<>(Set.of());

    private volatile ScheduledHandle pollHandle;

    DemandRouter(final DemandView view, final Scheduler hostScheduler, final Duration interval,
            final Supplier<Collection<DemandTarget>> sources) {
        this.demandView = Objects.requireNonNull(view, "view");
        this.scheduler = Objects.requireNonNull(hostScheduler, "hostScheduler");
        this.pollInterval = Objects.requireNonNull(interval, "interval");
        this.targets = Objects.requireNonNull(sources, "sources");
    }

    /** Seed {@link #latest} from current bus demand, then begin polling. Called once after construction. */
    void start() {
        latest.set(liveDemand());
        pollHandle = scheduler.scheduleAtFixedRate(this::poll, pollInterval, pollInterval);
    }

    /** Read the demand union; if it changed, ask every current source to reconcile to it. */
    void poll() {
        final Set<String> now = liveDemand();
        if (now.equals(latest.get())) {
            return;
        }
        latest.set(now);
        for (final DemandTarget target : targets.get()) {
            // Isolated per source; the target reads `latest` under its own lock, so reordered/overlapping
            // tasks converge — and `latest` only holds polled values, so no missed-transient can stick.
            scheduler.execute(() -> target.reconcileDemand(this::currentDemand));
        }
    }

    /** The last-observed demand union — the single authority targets reconcile to, read under their lock. */
    Set<String> currentDemand() {
        return latest.get();
    }

    private Set<String> liveDemand() {
        return Set.copyOf(demandView.demandedTables());
    }

    @Override
    public void close() {
        final ScheduledHandle handle = pollHandle;
        if (handle != null) {
            handle.cancel();
            pollHandle = null;
        }
    }
}
