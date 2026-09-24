package com.example.webuiplugin;

import java.util.Set;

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

    private PluginContext ctx;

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
        // Connect here if the session is per-source rather than per-subscription.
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
                ? request.params().getString("symbol") : null;

        // The duty cycle on the HOST's scheduler — one task, so per-key ordering holds. Use
        // scheduleAtFixedRate for a polled library, or execute(...) for a loop that blocks on the
        // socket; VirtualThreadScheduler.close() interrupts either.
        final ScheduledHandle pump = ctx.scheduler().scheduleAtFixedRate(() -> {
            // poll the FIX library; for each update call listener.onRecord(key, fields)
        }, java.time.Duration.ZERO, java.time.Duration.ofMillis(10));

        // The host closes this when demand for the scope goes away. It is also the ONLY release signal
        // a push source gets — `scopeReleased` is the pull path's equivalent and is not called here.
        return pump::cancel;
    }

    @Override
    public void stop() {
        // Shut the session down. Nothing may reach a listener after this returns — that is the one
        // threading property the TCK enforces.
    }

    @Override
    public HealthStatus health() {
        // Report the SESSION's health honestly: a disconnected FIX session is `down`, and the host
        // turns that into the table status a user sees.
        return HealthStatus.up();
    }
}
