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
 * so a source whose {@code demand()} blocks in a slow plugin {@code subscribe} cannot stall demand
 * propagation to the others. Each task re-reads the latest union at execution time, so however the
 * scheduler orders or overlaps them, every target converges on the most recent demand (and
 * {@code demand()} is idempotent full-set, so a re-applied union is harmless).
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

    /** Begin polling demand. Idempotent-safe to call once after construction. */
    void start() {
        pollHandle = scheduler.scheduleAtFixedRate(this::poll, pollInterval, pollInterval);
    }

    /** Read the demand union; if it changed, fan it out to every current source. */
    void poll() {
        final Set<String> now = Set.copyOf(demandView.demandedTables());
        if (now.equals(latest.get())) {
            return;
        }
        latest.set(now);
        for (final DemandTarget target : targets.get()) {
            // Isolated per source; re-read latest at execution so reordered/overlapping tasks converge.
            scheduler.execute(() -> target.demand(latest.get()));
        }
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
