package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Market-data simulator plugin (SUBSCRIBE capability, ADR-0009): a fixed instrument universe whose
 * prices follow a deterministic random walk, used for the M1 vertical slice and load tests. Each
 * subscription seeds full rows then patches a batch of instruments per tick, all via the host
 * scheduler so a misbehaving listener is contained. Determinism: a per-subscription
 * {@link Random}{@code (seed)} driven by serialized (non-overlapping) ticks.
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

    private static final int PRICE_SCALE = 2;
    private static final BigDecimal MIN_PRICE = new BigDecimal("0.01");
    private static final double MAX_STEP = 0.02; // +/-1% per tick

    private final AtomicReference<HealthStatus> health =
            new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();

    private PluginContext ctx;
    private int instrumentCount;
    private int ticksPerSecond;
    private int updatesPerTick;
    private long seed;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.market-simulator",
                Version.of(0, 1, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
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
        for (final ScheduledHandle handle : active) {
            handle.cancel();
        }
        active.clear();
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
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

        final AtomicBoolean seeded = new AtomicBoolean();
        final Duration period = Duration.ofNanos(1_000_000_000L / ticksPerSecond);
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            if (seeded.compareAndSet(false, true)) {
                for (int i = 0; i < instrumentCount; i++) {
                    listener.onRecord(keys[i], FieldMap.builder()
                            .string(COL_SYMBOL, keys[i].value())
                            .decimal(COL_PRICE, prices[i])
                            .int64(COL_BID_SIZE, bidSizes[i])
                            .int64(COL_ASK_SIZE, askSizes[i])
                            .int64(COL_LAST_UPDATE, nowMicros())
                            .build());
                }
                return;
            }
            for (int u = 0; u < updatesPerTick; u++) {
                final int i = rnd.nextInt(instrumentCount);
                prices[i] = nextPrice(prices[i], rnd);
                listener.onPatch(keys[i], FieldMap.builder()
                        .decimal(COL_PRICE, prices[i])
                        .int64(COL_LAST_UPDATE, nowMicros())
                        .build());
            }
        }, Duration.ZERO, period);
        active.add(handle);

        return () -> {
            handle.cancel();
            active.remove(handle);
        };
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
}
