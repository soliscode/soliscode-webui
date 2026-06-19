package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Market-data simulator plugin (SUBSCRIBE capability, ADR-0009): a fixed instrument universe whose
 * prices follow a deterministic random walk, used for the M1 vertical slice and load tests. Each
 * subscription seeds full rows then patches a batch of instruments per tick, all via the host
 * scheduler so a misbehaving listener is contained. Seeding is resilient: it advances only on a
 * successful {@code onRecord}, so a contained listener failure resumes the universe instead of
 * skipping to patches. Prices and sizes are deterministic in {@code seed} (a per-subscription
 * {@link Random} driven by serialized, non-overlapping ticks); the {@code lastUpdate} field is
 * wall-clock ingest time — intentionally not reproducible, as it feeds L1 freshness measurement.
 *
 * <p>Config keys: {@code instrumentCount} (default 100), {@code ticksPerSecond} (default 50),
 * {@code updatesPerTick} (default min(count, 50)), {@code seed} (default 42).
 */
public final class MarketSimulatorPlugin implements DataSourcePlugin {

    /** Column ids of the simulated table. */
    public static final String COL_SYMBOL = "symbol";
    public static final String COL_PRICE = "price";
    public static final String COL_BID_SIZE = "bidSize";
    public static final String COL_ASK_SIZE = "askSize";
    public static final String COL_LAST_UPDATE = "lastUpdate";

    /** The order command this demo plugin applies its position-limit rule to. */
    private static final String ORDER_COMMAND_ID = "cmd.order";
    /** Orders with a {@code qty} above this are rejected — a server-only rule the client can't know. */
    private static final long QTY_LIMIT = 1_000_000L;

    private static final int PRICE_SCALE = 2;
    private static final BigDecimal MIN_PRICE = new BigDecimal("0.01");
    private static final double MAX_STEP = 0.02; // +/-1% per tick

    private final AtomicReference<HealthStatus> health =
            new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<SimSubscription> active = ConcurrentHashMap.newKeySet();

    private PluginContext ctx;
    private int instrumentCount;
    private int ticksPerSecond;
    private int updatesPerTick;
    private long seed;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.market-simulator",
                Version.of(0, 1, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE, Capability.COMMAND));
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.instrumentCount = Math.max(1, context.config().getInt("instrumentCount", 100));
        this.ticksPerSecond = Math.max(1, context.config().getInt("ticksPerSecond", 50));
        this.updatesPerTick = Math.max(1, Math.min(instrumentCount,
                context.config().getInt("updatesPerTick", Math.min(instrumentCount, 50))));
        this.seed = context.config().getLong("seed", 42L);
    }

    @Override
    public void start() {
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        for (final SimSubscription subscription : active) {
            subscription.close();
        }
        active.clear();
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    /**
     * Execute a command (COMMAND capability). The simulator has no external system to mutate, so it
     * acknowledges and returns a deterministic success echoing the command id — enough to exercise the
     * full COMMAND lifecycle end-to-end (ack → result).
     */
    @Override
    public void execute(final CommandRequest request, final CommandCallback callback) {
        callback.ack();
        // Demo affordance scoped to the order command: a server-authoritative business rule the client
        // cannot mirror (forms.md T5) — a schema-valid order whose qty exceeds the position limit is still
        // rejected, with a field error the form maps back onto the qty input. Other commands just succeed.
        if (ORDER_COMMAND_ID.equals(request.commandId())) {
            final Long qty = request.params().getLong("qty");
            if (qty != null && qty > QTY_LIMIT) {
                callback.reject("POSITION_LIMIT", "order rejected",
                        List.of(new FieldError("qty", "exceeds the position limit of " + QTY_LIMIT)));
                // Best-effort demo of plugin intake, AFTER the terminal reject and contained, so a
                // notification failure can never turn the POSITION_LIMIT reject into an internal error.
                // (A plugin-raised event is system-wide — the plugin has no session context.)
                try {
                    ctx.raiseNotification(NotificationSpec.of(NotificationSeverity.WARNING,
                            "An order was rejected: quantity exceeds the position limit",
                            "notification.order-reject"));
                } catch (final RuntimeException e) {
                    ctx.logger().log(System.Logger.Level.WARNING, "failed to raise notification", e);
                }
                return;
            }
        }
        callback.result(FieldMap.builder()
                .string("status", "ok")
                .string("commandId", request.commandId())
                .build());
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        final Random rnd = new Random(seed);
        final RecordKey[] keys = new RecordKey[instrumentCount];
        final BigDecimal[] prices = new BigDecimal[instrumentCount];
        final long[] bidSizes = new long[instrumentCount];
        final long[] askSizes = new long[instrumentCount];
        for (int i = 0; i < instrumentCount; i++) {
            keys[i] = RecordKey.of(symbol(i));
            prices[i] = BigDecimal.valueOf(50 + rnd.nextInt(450)).setScale(PRICE_SCALE, RoundingMode.HALF_UP);
            bidSizes[i] = 100L * (1 + rnd.nextInt(50));
            askSizes[i] = 100L * (1 + rnd.nextInt(50));
        }

        final SimSubscription subscription = new SimSubscription();
        final AtomicInteger seedCursor = new AtomicInteger();
        final Duration period = Duration.ofNanos(1_000_000_000L / ticksPerSecond);
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            if (seedCursor.get() < instrumentCount) {
                while (seedCursor.get() < instrumentCount) {
                    if (subscription.closed()) {
                        return;
                    }
                    final int i = seedCursor.get();
                    listener.onRecord(keys[i], FieldMap.builder()
                            .string(COL_SYMBOL, keys[i].value())
                            .decimal(COL_PRICE, prices[i])
                            .int64(COL_BID_SIZE, bidSizes[i])
                            .int64(COL_ASK_SIZE, askSizes[i])
                            .int64(COL_LAST_UPDATE, nowMicros())
                            .build());
                    // Advance only after a successful delivery, so a contained failure resumes here.
                    seedCursor.incrementAndGet();
                }
                return;
            }
            for (int u = 0; u < updatesPerTick; u++) {
                if (subscription.closed()) {
                    return;
                }
                final int i = rnd.nextInt(instrumentCount);
                prices[i] = nextPrice(prices[i], rnd);
                listener.onPatch(keys[i], FieldMap.builder()
                        .decimal(COL_PRICE, prices[i])
                        .int64(COL_LAST_UPDATE, nowMicros())
                        .build());
            }
        }, Duration.ZERO, period);
        subscription.bind(handle);
        active.add(subscription);
        return subscription;
    }

    private static BigDecimal nextPrice(final BigDecimal current, final Random rnd) {
        final double factor = 1.0 + (rnd.nextDouble() - 0.5) * MAX_STEP;
        final BigDecimal next = current.multiply(BigDecimal.valueOf(factor))
                .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
        return next.compareTo(MIN_PRICE) < 0 ? MIN_PRICE : next;
    }

    private static String symbol(final int index) {
        return String.format("SIM%05d", index);
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }

    /**
     * A simulator subscription: a {@code closed} flag gates every callback so no delivery occurs
     * after {@link #close()} or {@link MarketSimulatorPlugin#stop()} (even if a zero-delay tick
     * raced ahead of registration), plus the cancellable tick handle. {@code close} is idempotent.
     */
    private final class SimSubscription implements Subscription {

        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile ScheduledHandle handle;

        void bind(final ScheduledHandle scheduledHandle) {
            this.handle = scheduledHandle;
            if (closed.get()) {
                scheduledHandle.cancel();
            }
        }

        boolean closed() {
            return closed.get();
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                final ScheduledHandle current = handle;
                if (current != null) {
                    current.cancel();
                }
                active.remove(this);
            }
        }
    }
}
