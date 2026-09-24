package com.example.webuiplugin;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * A PUSH source — the shape for streaming data off a socket, e.g. a FIX session.
 *
 * <p>It implements the scoped {@code subscribe} and returns a {@link Subscription} the host closes when
 * demand for that scope goes away. Records flow through the {@link SubscriptionListener}.
 *
 * <p><strong>Threading is the decision to make before you write this class.</strong> {@code plugin-spi.md}
 * says plugins create no raw threads, executors or timers — all work runs via {@code ctx.scheduler()},
 * which the host owns, names, and closes with the source. A FIX engine with its own reader thread is
 * exactly what that forbids, so:
 *
 * <ol>
 *   <li><strong>Preferred — drive the library's duty cycle from the host scheduler.</strong> A polled
 *       API ({@code library.poll(n)}, {@code consumer.poll(d)}, a {@code select} loop) fits with no
 *       exception at all. This is what {@code webui-plugin-kafka} does, and it is the shape to look for
 *       in your FIX library before engineering around it.</li>
 *   <li><strong>Consider not running an engine here at all.</strong> If your market services already own
 *       the FIX session — and they will — the admin UI should read session state from them rather than
 *       standing up a second engine. That usually turns this into a PULL source against the same admin
 *       API, which is strictly less machinery.</li>
 *   <li><strong>If the library truly owns threads</strong>, see ADR-0036 (issue #207): own its lifecycle,
 *       shut it down in {@code stop()}, and — the part the TCK actually checks — stop delivering before
 *       {@code stop()} returns.</li>
 * </ol>
 *
 * <p><strong>Per-key ordering is yours.</strong> The listener may be called from any scheduler task, but
 * two calls for the SAME key must not overlap: the host relies on call order to assign sequence numbers.
 * One duty-cycle task per session gives you that for free; a fan-out does not.
 */
public final class FixMarketDataPlugin implements DataSourcePlugin {

    public static final String PLUGIN_ID = "example.fix";

    /** MUST EQUAL the POM's {@code solis.spi.version} — see {@link AdminServicePlugin}. */
    private static final Version SPI_VERSION = Version.of(0, 5, 0);

    private final CopyOnWriteArrayList<ScheduledHandle> pumps = new CopyOnWriteArrayList<>();
    private PluginContext ctx;
    private volatile boolean stopped;

    public FixMarketDataPlugin() {
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), SPI_VERSION,
                Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of("symbol"), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
    }

    @Override
    public void start() {
        stopped = false;
        // Connect here if the session is per-source rather than per-subscription.
    }

    /**
     * The UNSCOPED overload, delegating to the scoped one with an empty scope.
     *
     * <p>Needed because the delegation in the SPI runs the other way: the scoped default calls the
     * unscoped form, so a plugin that overrides only the scoped one throws
     * {@code UnsupportedOperationException} from every unscoped call — and the TCK only ever calls the
     * unscoped form, so the whole SUBSCRIBE suite errors out. Found by running this template, not by
     * reading it. Filed as issue #209; until it is fixed, a scoped push source needs these three lines
     * to be conformance-testable at all.
     */
    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        return subscribe(table, SubscriptionRequest.unscoped(), listener);
    }

    /**
     * Stream the records of {@code table} that {@code request}'s params select.
     *
     * <p>Overriding the SCOPED overload is what makes this a parameterised source — the unscoped
     * default would be handed the scope and drop it, serving the whole table, so the host refuses to
     * start a source whose table declares params and whose plugin left this on the default. A
     * descriptor is a claim; the override is the capability.
     */
    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        final String symbol = request.params().has("symbol")
                ? request.params().getString("symbol") : "TEMPLATE";
        final RecordKey key = RecordKey.of(symbol);

        // The duty cycle on the HOST's scheduler — one task, so per-key ordering holds. Use
        // scheduleAtFixedRate for a polled library, or execute(...) for a loop that blocks on the
        // socket; VirtualThreadScheduler.close() interrupts either.
        //
        // The body below is a stand-in for "poll the FIX library and publish what it gave you". It
        // delivers rather than doing nothing on purpose: the TCK's listener contracts are only
        // exercised by a source that actually emits, and a subscribe() that emits nothing makes the
        // whole suite pass without testing anything.
        final ScheduledHandle pump = ctx.scheduler().scheduleAtFixedRate(() -> {
            if (stopped) {
                return;   // the fence: an in-flight run may still be executing when stop() is called
            }
            listener.onRecord(key, FieldMap.builder()
                    .put("symbol", symbol)
                    .put("lastPrice", System.nanoTime() % 1000 / 10.0)
                    .build());
        }, Duration.ZERO, Duration.ofMillis(10));
        pumps.add(pump);

        // The host closes this when demand for the scope goes away. It is also the ONLY release signal
        // a push source gets — `scopeReleased` is the pull path's equivalent and is not called here.
        return () -> {
            pump.cancel();
            pumps.remove(pump);
        };
    }

    @Override
    public void stop() {
        // Set the fence BEFORE cancelling: cancel() stops future runs but lets an in-flight one
        // finish, and nothing may reach a listener once stop() has returned. That ordering is the one
        // threading property the TCK enforces, and it is the property a thread-owning library makes
        // hard (ADR-0036).
        stopped = true;
        pumps.forEach(ScheduledHandle::cancel);
        pumps.clear();
        // Shut the session down here.
    }

    @Override
    public HealthStatus health() {
        // Report the SESSION's health honestly: a disconnected FIX session is `down`, and the host
        // turns that into the table status a user sees. It stays answerable AFTER stop() — the host
        // may call it during or after teardown, and throwing there is the classic thread-owning-plugin
        // defect (ADR-0036 section 5).
        return stopped ? HealthStatus.down("stopped") : HealthStatus.up();
    }
}
