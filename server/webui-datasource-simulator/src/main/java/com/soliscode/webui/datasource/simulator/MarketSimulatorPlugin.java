/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ActionPlugin;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.Config;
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
 * <p>It also serves a second, command-fed {@code blotter} table (M7.25 example app): an in-process
 * book of orders and their executions. An accepted {@code cmd.order} appends an order root row and
 * schedules a deterministic sequence of fills (execution child rows + order-row patches), raising a
 * {@code notification.fill} when an order completes. The blotter is a single self-referential table
 * (orders are roots with {@code parent=""}; executions are children keyed under their order), so it
 * reuses the existing {@code hierarchy.parentKey} grid mechanism.
 *
 * <p><b>Monolith-only affordance.</b> The blotter book is node-local in-process state shared between
 * the command path ({@code execute}) and the {@code blotter} subscription. That holds in the monolith
 * (one plugin instance) but does NOT carry to a two-tier/distributed deployment, where the command
 * bridge and the subscription may live on different nodes — an order accepted on one node's book would
 * not appear in a blotter served from another. It is therefore an example-app affordance only and out
 * of scope for the two-tier SLO run (#26); a real blotter belongs behind a shared store.
 *
 * <p>It also serves an {@code ohlc-bars} table (issue #55): a real candlestick source that aggregates
 * each symbol's ticks into a current OHLC bar per {@code barIntervalMs} bucket (open/high/low/close/volume).
 *
 * <p>And it serves {@code book} and {@code trades} (#294): one simulated limit order book per instrument
 * ({@link OrderBookMarket}), streamed by one {@link MarketFeed}. Both tables derive from that one model
 * and converge on it; delivery is not atomic across the two. They share it only when one source serves
 * both. With {@code pricesFromBook} (#302), {@code prices}, {@code ohlc-bars} and the blotter's
 * market-order fills are projections of the same model for the modelled symbols, so every table shows
 * one market; the unmodelled symbols keep the walk. Design: docs/design/modules/server-apps-and-plugins.md,
 * "Order-book and trade tables" and "One market for every table".
 *
 * <p>Config keys: {@code instrumentCount} (default 100), {@code ticksPerSecond} (default 50, clamped
 * to [1, 1000]), {@code updatesPerTick} (default min(count, 50)), {@code seed} (default 42),
 * {@code fillsPerOrder} (default 3), {@code fillDelayMs} (default 250), {@code barIntervalMs} (default
 * 60000, the OHLC bucket),
 * {@code maxBlotterOrders} (default 500, the bounded blotter retention), and for the order book
 * {@code bookInstruments} (default min(count, 100): the book models the first N symbols),
 * {@code bookDepth} (default 10, clamped to [1, 50]), {@code tradeHistory} (default 50, clamped to
 * [1, 1000]), {@code bookEventsPerTick} (default 10, clamped to [1, 1000]) and {@code tickSize}
 * (default 0.01; a malformed one refuses {@code init}), and {@code pricesFromBook} (default false; only
 * {@code true} or {@code false}, any other value refuses {@code init}). A book over its row, event-rate or
 * row-evaluation budget refuses {@code init} ({@link #checkBookBudget}).
 */
public final class MarketSimulatorPlugin implements DataSourcePlugin, ActionPlugin {

    /** Column ids of the simulated prices table. */
    public static final String COL_SYMBOL = "symbol";
    /**
     * The price (decimal): an instrument's current price on {@code prices}; on the blotter, an order's
     * base price or an execution's fill price; and the limit price {@code cmd.limitOrder} takes.
     */
    public static final String COL_PRICE = "price";
    /** {@code prices}: the bid size (int64), a multiple of 100. */
    public static final String COL_BID_SIZE = "bidSize";
    /** {@code prices}: the ask size (int64), a multiple of 100. */
    public static final String COL_ASK_SIZE = "askSize";
    /** {@code prices}: wall-clock ingest time of the row's last change (int64), epoch microseconds. */
    public static final String COL_LAST_UPDATE = "lastUpdate";

    /** The command-fed blotter table id, and its column ids (orders + executions share one schema). */
    public static final String BLOTTER_TABLE = "blotter";
    /** Blotter: the row key (string), the order id ({@code ORD-<n>}) or an execution id under it. */
    public static final String COL_ID = "id";
    /** Blotter: the parent row's id (string), empty for an order root, the order's id for an execution. */
    public static final String COL_PARENT = "parent";
    /** Blotter: the row kind (string), {@code order} or {@code exec}. */
    public static final String COL_KIND = "kind";
    /** Blotter: the order's side (string) as the command carried it, {@code BUY} when it carried none. */
    public static final String COL_SIDE = "side";
    /** Blotter: the order's quantity, or an execution's fill quantity (int64). */
    public static final String COL_QTY = "qty";
    /** Blotter: the quantity filled so far for an order, or the fill quantity for an execution (int64). */
    public static final String COL_FILLED = "filledQty";
    /** Blotter: {@code NEW}, {@code PARTIAL} or {@code FILLED} for an order; {@code EXEC} for an execution. */
    public static final String COL_STATUS = "status";
    /** Blotter: when the order was placed or the execution emitted (int64), epoch microseconds. */
    public static final String COL_TIME = "time";

    /**
     * The OHLC-bar table id + its column ids (issue #55): a REAL candlestick source. One row per symbol —
     * a "current bar" that updates in place: within a time bucket its high/low/close/volume are patched;
     * on a bucket rollover its {@code barStart} advances and open/high/low/close reset. So a window-1
     * candlestick chart accumulates a candle time series by the {@code barStart} x-column.
     */
    public static final String OHLC_TABLE = "ohlc-bars";
    /** The current bar's bucket start (int64), epoch microseconds, a multiple of {@code barIntervalMs}. */
    public static final String COL_OHLC_BAR_START = "barStart";
    /** The current bar's first price (decimal). */
    public static final String COL_OHLC_OPEN = "open";
    /** The current bar's highest price so far (decimal). */
    public static final String COL_OHLC_HIGH = "high";
    /** The current bar's lowest price so far (decimal). */
    public static final String COL_OHLC_LOW = "low";
    /** The current bar's latest price (decimal). */
    public static final String COL_OHLC_CLOSE = "close";
    /** The current bar's traded volume so far (int64). */
    public static final String COL_OHLC_VOLUME = "volume";

    /** The order-book tables (#294): one row per price level, and the recent trades as a ring. */
    public static final String BOOK_TABLE = "book";
    /** The recent-trades table id (#294): the last {@code tradeHistory} trades per instrument, as a ring. */
    public static final String TRADES_TABLE = "trades";

    private static final int DEFAULT_BAR_INTERVAL_MS = 60_000;

    private static final int DEFAULT_BOOK_DEPTH = 10;
    private static final int MAX_BOOK_DEPTH = 50;
    private static final int DEFAULT_TRADE_HISTORY = 50;
    private static final int MAX_TRADE_HISTORY = 1000;
    private static final int DEFAULT_BOOK_EVENTS_PER_TICK = 10;
    private static final int MAX_BOOK_EVENTS_PER_TICK = 1000;
    private static final BigDecimal DEFAULT_TICK_SIZE = new BigDecimal("0.01");
    private static final int DEFAULT_BOOK_INSTRUMENTS = 100;
    /**
     * The widest spread's gap rows (5 - 1): with both sides, a symbol's book between events. Mid-event it
     * can hold one row more (inserts go before deletes); OrderBookMarketTest pins both (#295).
     */
    private static final int MAX_GAP_ROWS = 4;
    /** Budget for the book's retained entries: book rows, trades and volume-at-price, over every symbol. */
    private static final long MAX_BOOK_ROWS = 250_000L;
    /**
     * Every tick loop runs at most this often: {@code ticksPerSecond} is clamped to [1, 1000] (#303), a 1 ms
     * period. Unclamped, a value above 10^9 made the period {@code 1_000_000_000 / ticksPerSecond} zero,
     * which {@code scheduleAtFixedRate} refuses, so every prices and ohlc-bars subscribe threw.
     */
    private static final int MAX_TICKS_PER_SECOND = 1000;
    /** Budget for the book's events per second. */
    private static final long MAX_BOOK_EVENTS_PER_SECOND = 100_000L;
    /**
     * Budget for book rows built and compared per second: each event rebuilds its symbol's window of
     * {@code 2 x bookDepth + 4} rows. Measured at about 1.3M per second on one thread, saturated (#294).
     */
    private static final long MAX_BOOK_ROW_EVALS_PER_SECOND = 600_000L;

    /** The order command this demo plugin applies its position-limit rule to. */
    private static final String ORDER_COMMAND_ID = "cmd.order";
    /** A limit order (the depth ladder's click to trade): an order at its {@code price} param. */
    private static final String LIMIT_ORDER_COMMAND_ID = "cmd.limitOrder";
    /** Orders with a {@code qty} above this are rejected — a server-only rule the client can't know. */
    private static final long QTY_LIMIT = 1_000_000L;

    /** The default order size a freshly-opened order form is prefilled with (ADR-0029 §7). */
    private static final long DEFAULT_ORDER_QTY = 100L;

    /**
     * The order sides this simulator will actually accept right now (ADR-0029 §3/§7, #152).
     *
     * Deliberately a STRICT SUBSET of what `dev-harness.json` declares for the same param: a document
     * that declares the same set the server returns makes a test that cannot tell "the server's
     * options rendered" from "the declared ones did", which is the shape this whole issue is about.
     */
    private static final List<String> LIVE_SIDES = List.of("BUY", "SELL");

    /** With nothing selected there is no instrument to trade, so there are no sides — a valid empty. */
    private static final Map<String, List<String>> NO_SIDES = Map.of("side", List.of());

    /** The action SPI this plugin implements; discovery cross-checks it against the jar manifest. */
    private static final Version ACTION_SPI_VERSION = Version.of(1, 0, 0);


    private static final String KIND_ORDER = "order";
    private static final String KIND_EXEC = "exec";
    private static final String STATUS_NEW = "NEW";
    private static final String STATUS_PARTIAL = "PARTIAL";
    private static final String STATUS_FILLED = "FILLED";
    private static final String STATUS_EXEC = "EXEC";
    /**
     * The side an order records when its command supplies none (#227).
     *
     * <p>It used to be the side every order recorded, unconditionally: {@code placeOrder} read
     * {@code symbol} and {@code qty} from the request and never {@code side}, so the declared
     * {@code enum} param — with the whole {@code optionsFromServer} apparatus around it
     * ({@link #LIVE_SIDES}, {@link #NO_SIDES}, #152) — was accepted on the wire and discarded. A
     * dropdown could offer four sides, a user could pick SHORT, and the blotter recorded BUY.
     *
     * <p>Nothing caught it because no bundled application declared the control that makes the param
     * pickable: dev-harness's dropdown was view-toolbar pinned and its row actions were all buttons,
     * so the only surface that sends a {@code side} had never been rendered. A button target that
     * binds no side (`row-order-now`) still supplies none, which is what this default is for.
     */
    private static final String DEFAULT_ORDER_SIDE = "BUY";
    private static final int DEFAULT_FILLS = 3;
    private static final int DEFAULT_FILL_DELAY_MS = 250;
    /** Bounded blotter retention (#93): keep at most this many orders (+ their fills) before evicting oldest. */
    private static final int DEFAULT_MAX_BLOTTER_ORDERS = 500;

    private static final int PRICE_SCALE = 2;
    private static final BigDecimal MIN_PRICE = new BigDecimal("0.01");
    private static final double MAX_STEP = 0.02; // +/-1% per tick
    private static final int PRICE_BASE = 50;
    private static final int PRICE_SPREAD = 450;

    private volatile HealthStatus health = HealthStatus.down("not started");
    private final Set<SimSubscription> active = ConcurrentHashMap.newKeySet();

    // Blotter book: orders (insertion-ordered) + the live blotter listeners, both guarded by the lock so
    // a subscribe-time replay can never interleave with a live order/fill emission (roots before children).
    // Emissions run UNDER the lock (unlike the lock-free prices path) — fine for a low-volume blotter and
    // it is what guarantees the replay/live ordering. Orders + their executions are retained for replay but
    // capped at maxBlotterOrders: the oldest are evicted (with onDelete) so the book can't grow without
    // bound (#93). Still node-local in-process — a production blotter belongs behind a shared store (#26).
    private final Object blotterLock = new Object();
    private final Map<String, OrderState> orders = new LinkedHashMap<>();
    private final Set<SubscriptionListener> blotterListeners = ConcurrentHashMap.newKeySet();
    private final AtomicLong orderSeq = new AtomicLong();

    // The settings are volatile because init() writes them on the host's thread, and the scheduler's and the
    // command callers' threads read them.
    private volatile @Nullable PluginContext ctx;   // null until init()
    private volatile int instrumentCount;
    private volatile int ticksPerSecond;
    // The only hot-patchable key (O7) — the tick loop reads it each tick, so reconfigure() takes
    // effect on the next tick without a restart or reschedule.
    private volatile int updatesPerTick;
    private volatile long seed;
    private volatile int fillsPerOrder;
    private volatile int fillDelayMs;
    private volatile int maxBlotterOrders;
    // OHLC bar bucket width (issue #55). Read at init (not hot-patchable): each ohlc-bars subscription
    // captures it, so a mid-bar interval change would split bars inconsistently — a restart is cleaner.
    private volatile int barIntervalMs;
    private volatile int bookDepth;
    private volatile int tradeHistory;
    private volatile int bookEventsPerTick;
    private volatile int bookInstruments;
    private volatile int bookTicksPerSecond;
    private volatile BigDecimal tickSize = DEFAULT_TICK_SIZE;   // init() replaces it with the configured tick
    // Built on the first book/trades subscription (or, with pricesFromBook, prices/ohlc-bars subscription
    // or model-priced fill), not at init: a load config of 10k instruments that
    // never reads the book should not hold one. Guarded by marketLock.
    private final Object marketLock = new Object();
    private @Nullable MarketFeed marketFeed;
    /** Set by {@code stop()}: a fill scheduled before it must not build a new feed after it (#302). */
    private boolean marketStopped;
    // #302: prices, ohlc-bars and market-order fills for the modelled symbols come from the model.
    private volatile boolean pricesFromBook;
    /** The modelled symbols, by exact name, to their model index: a client's symbol is matched exactly. */
    private final Map<String, Integer> modelledSymbols = new HashMap<>();

    /** Table ids this instance serves that are keyed by {@link #COL_SYMBOL}; populated by subscribe. */
    private final Set<String> symbolKeyedTables = ConcurrentHashMap.newKeySet();

    /**
     * The public no-arg constructor the host instantiates this plugin with, at discovery and on each
     * (re)start. Its {@link #descriptor()} can be read at once; it holds no configuration until the host
     * calls {@link #init}.
     */
    public MarketSimulatorPlugin() {
        // Nothing to set up: init() reads the configuration.
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.market-simulator", Version.of(0, 1, 0), Version.of(0, 2, 0),
                Set.of(Capability.SUBSCRIBE, Capability.COMMAND), Set.of("updatesPerTick"),
                ACTION_SPI_VERSION);
    }

    /**
     * Prefill a {@code cmd.order} form from the selection (ADR-0029 §7).
     *
     * <p>The instrument comes from the SELECTION, not from the action: this plugin's symbol-keyed
     * tables mean a single-row selection already names the instrument the user meant, and re-typing it
     * into the form is the step this exists to remove. A multi-row selection prefills no symbol — the
     * caller is about to submit one order per row and binds each symbol itself — and the quantity
     * defaults either way, because the plugin owns the house lot size and the client cannot know it.
     *
     * <p><strong>It prefills a symbol only for a table it KNOWS is keyed by one</strong>, learned from
     * the {@code TableSpec}s the host subscribes it to. {@code table_ref} is client-supplied and, for a
     * global- or panel-scoped action, only entitlement-checked — so "anything that is not the blotter
     * must be prices" is precisely the guess that prefills an order with an order id, and it fails
     * OPEN: {@code symbol} is a bare string, so nothing downstream would reject it. Not knowing yields
     * the quantity alone, which is the fail-closed direction.
     */
    @Override
    public ActionParams params(final ActionParamsRequest request) {
        final List<String> selection = request.selectionKeys();
        if (selection.size() != 1 || !symbolKeyedTables.contains(request.tableRef())) {
            // §7: an EMPTY option list is a valid answer meaning "no choices in this context" — the
            // control disables rather than erroring, which is exactly right with nothing selected.
            return ActionParams.of(Map.of("qty", DEFAULT_ORDER_QTY), NO_SIDES);
        }
        return ActionParams.of(Map.of("symbol", selection.get(0), "qty", DEFAULT_ORDER_QTY),
                Map.of("side", LIVE_SIDES));
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.instrumentCount = Math.max(1, context.config().getInt("instrumentCount", 100));
        this.ticksPerSecond = clamp(context.config().getInt("ticksPerSecond", 50), MAX_TICKS_PER_SECOND);
        this.updatesPerTick = Math.max(1, Math.min(instrumentCount,
                context.config().getInt("updatesPerTick", Math.min(instrumentCount, 50))));
        this.seed = context.config().getLong("seed", 42L);
        this.fillsPerOrder = Math.max(1, context.config().getInt("fillsPerOrder", DEFAULT_FILLS));
        this.fillDelayMs = Math.max(1, context.config().getInt("fillDelayMs", DEFAULT_FILL_DELAY_MS));
        this.maxBlotterOrders =
                Math.max(1, context.config().getInt("maxBlotterOrders", DEFAULT_MAX_BLOTTER_ORDERS));
        this.barIntervalMs =
                Math.max(1, context.config().getInt("barIntervalMs", DEFAULT_BAR_INTERVAL_MS));
        this.bookDepth = clamp(context.config().getInt("bookDepth", DEFAULT_BOOK_DEPTH), MAX_BOOK_DEPTH);
        this.tradeHistory =
                clamp(context.config().getInt("tradeHistory", DEFAULT_TRADE_HISTORY), MAX_TRADE_HISTORY);
        this.bookEventsPerTick = clamp(context.config().getInt("bookEventsPerTick",
                DEFAULT_BOOK_EVENTS_PER_TICK), MAX_BOOK_EVENTS_PER_TICK);
        this.tickSize = tickSize(context.config().getString("tickSize").orElse(null));
        this.bookInstruments = Math.max(1, Math.min(instrumentCount,
                context.config().getInt("bookInstruments", Math.min(instrumentCount, DEFAULT_BOOK_INSTRUMENTS))));
        this.bookTicksPerSecond = ticksPerSecond; // the book ticks at the clamped ticksPerSecond (#303)
        checkBookBudget(bookInstruments, bookDepth, tradeHistory, bookTicksPerSecond, bookEventsPerTick);
        modelledSymbols.clear();
        for (int i = 0; i < bookInstruments; i++) {
            modelledSymbols.put(symbol(i), i);
        }
        // Last: this volatile write also publishes modelledSymbols, which is read only once it is true.
        this.pricesFromBook = strictBool("pricesFromBook", context.config().getString("pricesFromBook", "false"));
    }

    /**
     * {@code true} or {@code false}, trimmed and in any case; anything else (an empty value included: an
     * unset {@code ${VAR}} resolves to empty) refuses {@code init}. The SPI's {@code getBool} would read a
     * typo as {@code false}, silently turning the option off (#302).
     */
    static boolean strictBool(final String key, final String raw) {
        final String value = raw == null ? "" : raw.trim();
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException(key + " must be true or false: '" + raw + "'");
    }

    /**
     * Refuse a book whose combined size or rate is over budget (#294). Each key is clamped on its own,
     * but the products are what cost memory and CPU: retained entries are {@code bookInstruments × (2 ×
     * bookDepth + 4 + tradeHistory + 20 × bookDepth + 1)} (book rows, the trade ring, and volume-at-price
     * within 10 × bookDepth ticks of the mid), and events per second are the book's tick rate times
     * {@code bookEventsPerTick}.
     * The inputs are already clamped ints, so the long products cannot overflow.
     */
    static void checkBookBudget(final int instruments, final int depth, final int history, final int ticks,
            final int eventsPerTick) {
        final long rows = (long) instruments
                * (2L * depth + MAX_GAP_ROWS + history + OrderBookMarket.maxVolumeEntries(depth));
        if (rows > MAX_BOOK_ROWS) {
            throw new IllegalArgumentException("the order book would retain " + rows + " rows and volume"
                    + " entries (bookInstruments " + instruments + " x (2 x bookDepth " + depth
                    + " + 4 + tradeHistory " + history + " + 20 x bookDepth + 1)), over the budget of "
                    + MAX_BOOK_ROWS);
        }
        final long events = (long) ticks * eventsPerTick;
        if (events > MAX_BOOK_EVENTS_PER_SECOND) {
            throw new IllegalArgumentException("the order book would run " + events + " events/s ("
                    + ticks + " ticks/s x bookEventsPerTick " + eventsPerTick + "), over the budget of "
                    + MAX_BOOK_EVENTS_PER_SECOND);
        }
        final long evals = events * (2L * depth + MAX_GAP_ROWS);
        if (evals > MAX_BOOK_ROW_EVALS_PER_SECOND) {
            throw new IllegalArgumentException("the order book would build " + evals + " row evaluations/s ("
                    + events + " events/s x (2 x bookDepth " + depth + " + 4)), over the budget of "
                    + MAX_BOOK_ROW_EVALS_PER_SECOND);
        }
    }

    int bookDepth() {
        return bookDepth;
    }

    int tradeHistory() {
        return tradeHistory;
    }

    int bookEventsPerTick() {
        return bookEventsPerTick;
    }

    int bookInstruments() {
        return bookInstruments;
    }

    /** Whether a market feed is built: a test reads it to see that a fill after stop builds none (#302). */
    boolean marketBuilt() {
        synchronized (marketLock) {
            return marketFeed != null;
        }
    }

    private static int clamp(final int value, final int max) {
        return Math.max(1, Math.min(max, value));
    }

    private PluginContext ctx() {
        final PluginContext context = ctx;
        if (context == null) {
            throw new IllegalStateException("market simulator plugin used before init()");
        }
        return context;
    }

    /**
     * The book's tick: a decimal in (0, 1] that is a multiple of 0.01, the price scale. A malformed tick
     * has no sensible value to clamp to, so it refuses {@code init} (the source does not start).
     *
     * <p>The sign and bound checks come before the scale check, and each is cheap on any BigDecimal, so
     * a hostile value such as {@code 1E-2000000000} or {@code 1E+2000000000} is refused without
     * expanding it.
     *
     * @param configured the configured {@code tickSize}, or null when none is set (the default)
     */
    static BigDecimal tickSize(final @Nullable String configured) {
        if (configured == null) {
            return DEFAULT_TICK_SIZE;
        }
        final BigDecimal tick;
        try {
            tick = new BigDecimal(configured.trim());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException("tickSize is not a decimal: '" + configured + "'", e);
        }
        if (tick.signum() <= 0 || tick.compareTo(BigDecimal.ONE) > 0
                || tick.stripTrailingZeros().scale() > PRICE_SCALE) {
            throw new IllegalArgumentException(
                    "tickSize must be in (0, 1] and a multiple of 0.01: '" + configured + "'");
        }
        return tick.setScale(PRICE_SCALE);
    }

    @Override
    public void start() {
        synchronized (marketLock) {
            marketStopped = false;
        }
        health = HealthStatus.up();
    }

    @Override
    public void stop() {
        synchronized (marketLock) {
            marketStopped = true;
            if (marketFeed != null) {
                marketFeed.stop();
                marketFeed = null;
            }
        }
        for (final SimSubscription subscription : active) {
            subscription.close();
        }
        active.clear();
        synchronized (blotterLock) {
            blotterListeners.clear();
            orders.clear();
        }
        health = HealthStatus.down("stopped");
    }

    @Override
    public HealthStatus health() {
        return health;
    }

    /**
     * Hot-patch config live (O7): {@code updatesPerTick} is the only patchable key. The tick loop reads it
     * (volatile) each tick, so a new value takes effect on the next tick with no restart or reschedule;
     * it is clamped to {@code [1, instrumentCount]} exactly as at {@link #init}.
     */
    @Override
    public void reconfigure(final Config newConfig) {
        // Same default as init(): if the key is absent (patchable key removed), reset to the init default
        // rather than freezing the current value — so a hot-patch and a restart converge to the same state.
        this.updatesPerTick = Math.max(1,
                Math.min(instrumentCount, newConfig.getInt("updatesPerTick", Math.min(instrumentCount, 50))));
    }

    /**
     * Execute a command (COMMAND capability). A schema-valid {@code cmd.order} whose qty exceeds the
     * position limit is rejected with a field error (forms.md T5) the form maps back onto the qty input;
     * an accepted order is recorded in the blotter book and begins filling. {@code cmd.limitOrder} is the
     * same order at its {@code price} param, filling at that price. Other commands just succeed.
     */
    @Override
    public void execute(final CommandRequest request, final CommandCallback callback) {
        callback.ack();
        if (ORDER_COMMAND_ID.equals(request.commandId())
                || LIMIT_ORDER_COMMAND_ID.equals(request.commandId())) {
            final Long qty = request.params().getLong("qty");
            if (qty != null && qty > QTY_LIMIT) {
                callback.reject("POSITION_LIMIT", "order rejected",
                        List.of(new FieldError("qty", "exceeds the position limit of " + QTY_LIMIT)));
                // Best-effort demo of plugin intake, AFTER the terminal reject and contained, so a
                // notification failure can never turn the POSITION_LIMIT reject into an internal error.
                // (A plugin-raised event is system-wide — the plugin has no session context.)
                try {
                    ctx().raiseNotification(NotificationSpec.of(NotificationSeverity.WARNING,
                            "An order was rejected: quantity exceeds the position limit",
                            "notification.order-reject"));
                } catch (final RuntimeException e) {
                    ctx().logger().log(System.Logger.Level.WARNING, "failed to raise notification", e);
                }
                return;
            }
            callback.result(orderResult(request));
            // Record the order + schedule its fills AFTER the terminal result, contained, so a blotter
            // failure can never turn an accepted order into a command error.
            if (qty != null) {
                try {
                    placeOrder(request, qty);
                } catch (final RuntimeException e) {
                    ctx().logger().log(System.Logger.Level.WARNING, "failed to record blotter order", e);
                }
            }
            return;
        }
        callback.result(orderResult(request));
    }

    private static FieldMap orderResult(final CommandRequest request) {
        return FieldMap.builder()
                .string("status", "ok")
                .string("commandId", request.commandId())
                .build();
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        // Remember which of THIS source's tables are keyed by symbol, from the spec the host hands
        // over. `params()` needs to know whether a selection key IS an instrument, and this is the
        // only place the plugin is ever told: the prices table's id is configured, not a constant here.
        if (List.of(COL_SYMBOL).equals(table.keyColumns())) {
            symbolKeyedTables.add(table.tableId());
        }
        if (BLOTTER_TABLE.equals(table.tableId())) {
            return subscribeBlotter(listener);
        }
        if (OHLC_TABLE.equals(table.tableId())) {
            return pricesFromBook
                    ? withModel(MarketFeed.Table.OHLC, listener, () -> subscribeOhlc(listener))
                    : subscribeOhlc(listener);
        }
        if (BOOK_TABLE.equals(table.tableId())) {
            return marketFeed().subscribe(MarketFeed.Table.BOOK, listener);
        }
        if (TRADES_TABLE.equals(table.tableId())) {
            return marketFeed().subscribe(MarketFeed.Table.TRADES, listener);
        }
        return pricesFromBook
                ? withModel(MarketFeed.Table.PRICES, listener, () -> subscribePrices(listener))
                : subscribePrices(listener);
    }

    /** The order-book feed, built on first use: a book or trades subscription, or a pricesFromBook one. */
    private MarketFeed marketFeed() {
        synchronized (marketLock) {
            if (marketFeed == null) {
                final OrderBookMarket market = new OrderBookMarket(bookInstruments, bookDepth, tradeHistory,
                        tickSize, seed, MarketSimulatorPlugin::nowMicros);
                marketFeed = new MarketFeed(market, ctx().scheduler(),
                        Duration.ofNanos(1_000_000_000L / bookTicksPerSecond), bookEventsPerTick, ctx().logger(),
                        (long) barIntervalMs * 1_000L);
            }
            return marketFeed;
        }
    }

    /** The feed for pricing a fill, built if none is yet; null after {@code stop()}, so the fill is dropped. */
    private @Nullable MarketFeed feedForFill() {
        synchronized (marketLock) {
            return marketStopped ? null : marketFeed();
        }
    }

    /**
     * A {@code prices} or {@code ohlc-bars} subscription with {@code pricesFromBook} (#302): the feed's tap
     * for the modelled symbols, registered FIRST, then the walk for the rest, so a refused tap leaves no
     * walk running (#94, "register last"). Closing it closes both.
     */
    private Subscription withModel(final MarketFeed.Table table, final SubscriptionListener listener,
            final Supplier<Subscription> walk) {
        final Subscription tap = marketFeed().subscribe(table, listener);
        if (bookInstruments >= instrumentCount) {
            return tap; // every symbol is modelled: no walk
        }
        final Subscription rest;
        try {
            rest = walk.get();
        } catch (final RuntimeException e) {
            tap.close();
            throw e;
        }
        return () -> {
            tap.close();
            rest.close();
        };
    }

    /** The first symbol the walk serves: past the modelled ones with {@code pricesFromBook}, else 0. */
    private int walkFrom() {
        return pricesFromBook ? bookInstruments : 0;
    }

    private Subscription subscribePrices(final SubscriptionListener listener) {
        final Random rnd = new Random(seed);
        final RecordKey[] keys = new RecordKey[instrumentCount];
        final BigDecimal[] prices = new BigDecimal[instrumentCount];
        final long[] bidSizes = new long[instrumentCount];
        final long[] askSizes = new long[instrumentCount];
        for (int i = 0; i < instrumentCount; i++) {
            keys[i] = RecordKey.of(symbol(i));
            prices[i] = BigDecimal.valueOf(PRICE_BASE + rnd.nextInt(PRICE_SPREAD))
                    .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
            bidSizes[i] = 100L * (1 + rnd.nextInt(50));
            askSizes[i] = 100L * (1 + rnd.nextInt(50));
        }

        // The walk serves [from, count): every symbol by default, the unmodelled ones with pricesFromBook.
        // The draws above are for EVERY symbol either way, so the default's sequence is today's.
        final int from = walkFrom();
        final SimSubscription subscription = new SimSubscription();
        final AtomicInteger seedCursor = new AtomicInteger(from);
        final Duration period = Duration.ofNanos(1_000_000_000L / ticksPerSecond);
        final ScheduledHandle handle = ctx().scheduler().scheduleAtFixedRate(() -> {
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
                final int i = from + rnd.nextInt(instrumentCount - from);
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

    /**
     * Subscribe to the OHLC-bar table (issue #55): a REAL candlestick source. Like {@link #subscribePrices}
     * this is per-subscriber and deterministic in {@code seed} — its own {@link Random} drives the same
     * price walk — but it aggregates each symbol's ticks into a **current bar** (one row per symbol keyed
     * by symbol). Within a {@code barIntervalMs} bucket a tick patches high/low/close/volume; when the
     * wall-clock bucket rolls over, the row's {@code barStart} advances and open/high/low/close reset to the
     * new tick's price — so the finance pack's candlestick (bars upserted by x=barStart) grows a candle time series.
     */
    private Subscription subscribeOhlc(final SubscriptionListener listener) {
        final Random rnd = new Random(seed);
        final RecordKey[] keys = new RecordKey[instrumentCount];
        final BigDecimal[] prices = new BigDecimal[instrumentCount];
        final long[] barStart = new long[instrumentCount];
        final BigDecimal[] open = new BigDecimal[instrumentCount];
        final BigDecimal[] high = new BigDecimal[instrumentCount];
        final BigDecimal[] low = new BigDecimal[instrumentCount];
        final BigDecimal[] close = new BigDecimal[instrumentCount];
        final long[] volume = new long[instrumentCount];
        final long intervalMicros = (long) barIntervalMs * 1_000L;
        for (int i = 0; i < instrumentCount; i++) {
            keys[i] = RecordKey.of(symbol(i));
            prices[i] = BigDecimal.valueOf(PRICE_BASE + rnd.nextInt(PRICE_SPREAD))
                    .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
        }

        final int from = walkFrom(); // as in subscribePrices
        final SimSubscription subscription = new SimSubscription();
        final AtomicInteger seedCursor = new AtomicInteger(from);
        final Duration period = Duration.ofNanos(1_000_000_000L / ticksPerSecond);
        final ScheduledHandle handle = ctx().scheduler().scheduleAtFixedRate(() -> {
            if (seedCursor.get() < instrumentCount) {
                while (seedCursor.get() < instrumentCount) {
                    if (subscription.closed()) {
                        return;
                    }
                    final int i = seedCursor.get();
                    barStart[i] = nowMicros() / intervalMicros * intervalMicros;
                    open[i] = prices[i];
                    high[i] = prices[i];
                    low[i] = prices[i];
                    close[i] = prices[i];
                    volume[i] = 0L;
                    listener.onRecord(keys[i], ohlcRow(keys[i].value(), barStart[i],
                            open[i], high[i], low[i], close[i], volume[i]));
                    seedCursor.incrementAndGet();
                }
                return;
            }
            for (int u = 0; u < updatesPerTick; u++) {
                if (subscription.closed()) {
                    return;
                }
                final int i = from + rnd.nextInt(instrumentCount - from);
                prices[i] = nextPrice(prices[i], rnd);
                final long tickVolume = 100L * (1 + rnd.nextInt(20));
                final long bucket = nowMicros() / intervalMicros * intervalMicros;
                if (bucket != barStart[i]) {
                    // Bucket rollover — a new bar (barStart + all four OHLC reset to this tick). DELIVER the
                    // new bar FIRST, commit the per-symbol arrays only after a successful onPatch — the same
                    // advance-on-success discipline as seeding. A contained onPatch failure then re-attempts
                    // the rollover next tick rather than stranding the client on the old candle x (its later
                    // same-bucket patches carry no barStart, so they'd corrupt the old candle).
                    listener.onPatch(keys[i], ohlcRow(keys[i].value(), bucket,
                            prices[i], prices[i], prices[i], prices[i], tickVolume));
                    barStart[i] = bucket;
                    open[i] = prices[i];
                    high[i] = prices[i];
                    low[i] = prices[i];
                    close[i] = prices[i];
                    volume[i] = tickVolume;
                } else {
                    high[i] = high[i].max(prices[i]);
                    low[i] = low[i].min(prices[i]);
                    close[i] = prices[i];
                    volume[i] += tickVolume;
                    listener.onPatch(keys[i], FieldMap.builder()
                            .decimal(COL_OHLC_HIGH, high[i])
                            .decimal(COL_OHLC_LOW, low[i])
                            .decimal(COL_OHLC_CLOSE, close[i])
                            .int64(COL_OHLC_VOLUME, volume[i])
                            .build());
                }
            }
        }, Duration.ZERO, period);
        subscription.bind(handle);
        active.add(subscription);
        return subscription;
    }

    private static FieldMap ohlcRow(final String symbol, final long barStart, final BigDecimal open,
            final BigDecimal high, final BigDecimal low, final BigDecimal close, final long volume) {
        return FieldMap.builder()
                .string(COL_SYMBOL, symbol)
                .int64(COL_OHLC_BAR_START, barStart)
                .decimal(COL_OHLC_OPEN, open)
                .decimal(COL_OHLC_HIGH, high)
                .decimal(COL_OHLC_LOW, low)
                .decimal(COL_OHLC_CLOSE, close)
                .int64(COL_OHLC_VOLUME, volume)
                .build();
    }

    /**
     * Subscribe to the command-fed blotter: replay the current book to the listener — each order root
     * before its executions — so a late subscriber syncs to a valid hierarchy, THEN register it. The lock
     * spans replay + registration so a concurrent order/fill can't deliver a child ahead of its root.
     *
     * <p>Register LAST, not first (#94): if a replay {@code onRecord} throws, the subscribe call fails
     * before returning the handle, so the caller never gets the {@link BlotterSubscription} that would
     * unregister the listener — registering first would leak a listener that keeps receiving records with
     * no owner. Registering after a successful replay means a failed replay leaves nothing registered. (A
     * plugin-SPI hazard, not just a simulator bug — the reference impl should model "register last".)
     */
    private Subscription subscribeBlotter(final SubscriptionListener listener) {
        final BlotterSubscription subscription = new BlotterSubscription(listener);
        synchronized (blotterLock) {
            for (final OrderState state : orders.values()) {
                listener.onRecord(RecordKey.of(state.id), orderRow(state));
                for (final RecordedExec exec : state.execs) {
                    listener.onRecord(RecordKey.of(exec.id), exec.row);
                }
            }
            blotterListeners.add(listener);
        }
        return subscription;
    }

    private void placeOrder(final CommandRequest request, final long qty) {
        final String orderSymbol = orderSymbol(request);
        final String orderSide = orderSide(request);
        final long id = orderSeq.incrementAndGet();
        final String orderId = "ORD-" + id;
        // A limit order carries its price and fills at it; a market order fills along a random walk. Only
        // cmd.limitOrder declares a price: the router forwards undeclared params, so cmd.order ignores one.
        final BigDecimal limit = LIMIT_ORDER_COMMAND_ID.equals(request.commandId())
                ? request.params().getDecimal(COL_PRICE) : null;
        // #302: a market order on a modelled symbol fills from the model, priced as each fill is emitted
        // (fillPrices stay null); a limit order, or any other symbol, keeps the drawn fills.
        final Integer modelled = pricesFromBook && limit == null ? modelledSymbols.get(orderSymbol) : null;
        final MarketFeed feed = modelled == null ? null : feedForFill();
        if (modelled != null && feed == null) {
            // Stopped: the result was already sent, and there is no market to price the order from.
            ctx().logger().log(System.Logger.Level.DEBUG, "order " + orderId + " not booked: the plugin is stopped");
            return;
        }
        final BigDecimal base = orderBase(limit, feed, modelled, !"SELL".equals(orderSide), orderSymbol);
        final long[] fillQtys = splitQty(qty, fillsPerOrder);
        final BigDecimal[] fillPrices = feed == null ? drawnFillPrices(base, limit, id) : new BigDecimal[fillsPerOrder];
        final OrderState state = new OrderState(orderId, orderSymbol, orderSide, qty, base, nowMicros(),
                fillQtys, fillPrices, modelled == null ? -1 : modelled);
        bookOrder(state);
        for (int k = 1; k <= fillsPerOrder; k++) {
            final int index = k;
            ctx().scheduler().schedule(() -> emitFill(state, index),
                    Duration.ofMillis((long) fillDelayMs * k));
        }
    }

    /** The symbol the command carried, or {@code ?} for one that carried none. */
    private static String orderSymbol(final CommandRequest request) {
        final String symbol = request.params().getString(COL_SYMBOL);
        return symbol == null ? "?" : symbol;
    }

    /**
     * The SIDE the command actually carried (#227). Absent for a target that binds none — a plain
     * "Buy 1 now" button — which is what the default means, and present for every dropdown pick.
     */
    private static String orderSide(final CommandRequest request) {
        final String side = request.params().getString(COL_SIDE);
        return side == null || side.isEmpty() ? DEFAULT_ORDER_SIDE : side;
    }

    /** The order's base price: its limit, else the model's best price for its side, else the symbol's base. */
    private BigDecimal orderBase(final @Nullable BigDecimal limit, final @Nullable MarketFeed feed,
            final @Nullable Integer modelled, final boolean buy, final String orderSymbol) {
        if (limit != null) {
            return limit;
        }
        return feed != null ? feed.fillPrice(Objects.requireNonNull(modelled,
                "a feed is fetched only for a modelled symbol"), buy) : basePrice(orderSymbol);
    }

    /** The drawn fills: each at the limit, or a random walk from {@code base} seeded by the order id. */
    private BigDecimal[] drawnFillPrices(final BigDecimal base, final @Nullable BigDecimal limit, final long id) {
        final BigDecimal[] fillPrices = new BigDecimal[fillsPerOrder];
        final Random rnd = new Random(seed * 31L + id);
        BigDecimal price = base;
        for (int k = 0; k < fillsPerOrder; k++) {
            price = limit != null ? limit : nextPrice(price, rnd);
            fillPrices[k] = price;
        }
        return fillPrices;
    }

    /** Book a new order: record it, send its root row to every blotter subscriber, then evict over the cap. */
    private void bookOrder(final OrderState state) {
        synchronized (blotterLock) {
            orders.put(state.id, state);
            final FieldMap row = orderRow(state);
            for (final SubscriptionListener listener : blotterListeners) {
                listener.onRecord(RecordKey.of(state.id), row);
            }
            evictOldestOverCap();
        }
    }

    /**
     * Bounded retention (#93): keep at most {@link #maxBlotterOrders} orders. When a new order pushes past
     * the cap, evict the OLDEST (LinkedHashMap insertion order) and emit {@code onDelete} for its executions
     * THEN its root — children-before-root so no consumer holds an orphaned execution — so the downstream
     * {@code LastValueCache} + {@code MaterializedTable} release the rows and the book can't grow without
     * bound (a demo left running, order spam, or the M7.26 load-gen). Called under {@code blotterLock}, so
     * the deletes are ordered w.r.t. live order/fill emissions.
     */
    private void evictOldestOverCap() {
        while (orders.size() > maxBlotterOrders) {
            final Iterator<OrderState> eldest = orders.values().iterator();
            final OrderState evicted = eldest.next();
            eldest.remove();
            for (final RecordedExec exec : evicted.execs) {
                for (final SubscriptionListener listener : blotterListeners) {
                    listener.onDelete(RecordKey.of(exec.id));
                }
            }
            for (final SubscriptionListener listener : blotterListeners) {
                listener.onDelete(RecordKey.of(evicted.id));
            }
        }
    }

    /** Emit one fill: an execution child row + the order-row patch (filledQty/status); notify on full. */
    private void emitFill(final OrderState state, final int index) {
        // A model-priced fill reads the feed BEFORE the blotter lock, never inside it: one lock order.
        BigDecimal modelPrice = null;
        if (state.modelIndex >= 0) {
            final MarketFeed feed = feedForFill();
            if (feed == null) {
                return; // stopped: drop the fill, as a fill whose order is gone is dropped
            }
            modelPrice = feed.fillPrice(state.modelIndex, !"SELL".equals(state.side));
        }
        final boolean full;
        synchronized (blotterLock) {
            if (!orders.containsKey(state.id)) {
                return; // order gone (stop) — drop the scheduled fill
            }
            final long fillQty = state.fillQtys[index - 1];
            if (fillQty <= 0) {
                return; // a zero-sized split (qty < fills) — nothing to fill on this tick
            }
            final BigDecimal fillPrice = modelPrice != null ? modelPrice : state.fillPrices[index - 1];
            final String execId = state.id + "-E" + index;
            state.filledQty += fillQty;
            full = state.filledQty >= state.qty;
            state.status = full ? STATUS_FILLED : STATUS_PARTIAL;
            final FieldMap execRow = execRow(execId, state, fillQty, fillPrice);
            state.execs.add(new RecordedExec(execId, execRow));
            final FieldMap patch = FieldMap.builder()
                    .int64(COL_FILLED, state.filledQty)
                    .string(COL_STATUS, state.status)
                    .build();
            for (final SubscriptionListener listener : blotterListeners) {
                listener.onRecord(RecordKey.of(execId), execRow);
                listener.onPatch(RecordKey.of(state.id), patch);
            }
        }
        if (full) {
            raiseFillNotification(state);
        }
    }

    private void raiseFillNotification(final OrderState state) {
        try {
            ctx().raiseNotification(NotificationSpec.of(NotificationSeverity.SUCCESS,
                    state.symbol + " order " + state.id + " filled (" + state.qty + ")",
                    "notification.fill"));
        } catch (final RuntimeException e) {
            ctx().logger().log(System.Logger.Level.WARNING, "failed to raise fill notification", e);
        }
    }

    private static FieldMap orderRow(final OrderState state) {
        return FieldMap.builder()
                .string(COL_ID, state.id)
                .string(COL_PARENT, "")
                .string(COL_KIND, KIND_ORDER)
                .string(COL_SYMBOL, state.symbol)
                .string(COL_SIDE, state.side)
                .int64(COL_QTY, state.qty)
                .decimal(COL_PRICE, state.price)
                .int64(COL_FILLED, state.filledQty)
                .string(COL_STATUS, state.status)
                .int64(COL_TIME, state.createdMicros)
                .build();
    }

    private static FieldMap execRow(final String execId, final OrderState state, final long fillQty,
            final BigDecimal fillPrice) {
        return FieldMap.builder()
                .string(COL_ID, execId)
                .string(COL_PARENT, state.id)
                .string(COL_KIND, KIND_EXEC)
                .string(COL_SYMBOL, state.symbol)
                .string(COL_SIDE, state.side)
                .int64(COL_QTY, fillQty)
                .decimal(COL_PRICE, fillPrice)
                .int64(COL_FILLED, fillQty)
                .string(COL_STATUS, STATUS_EXEC)
                .int64(COL_TIME, nowMicros())
                .build();
    }

    /** Split {@code qty} into {@code fills} parts; the last carries the remainder so the sum is exact. */
    private static long[] splitQty(final long qty, final int fills) {
        final long[] out = new long[fills];
        final long per = qty / fills;
        long allocated = 0;
        for (int i = 0; i < fills - 1; i++) {
            out[i] = per;
            allocated += per;
        }
        out[fills - 1] = qty - allocated;
        return out;
    }

    private static BigDecimal basePrice(final String symbol) {
        final int base = PRICE_BASE + Math.floorMod(symbol.hashCode(), PRICE_SPREAD);
        return BigDecimal.valueOf(base).setScale(PRICE_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal nextPrice(final BigDecimal current, final Random rnd) {
        final double factor = 1.0 + (rnd.nextDouble() - 0.5) * MAX_STEP;
        final BigDecimal next = current.multiply(BigDecimal.valueOf(factor))
                .setScale(PRICE_SCALE, RoundingMode.HALF_UP);
        return next.compareTo(MIN_PRICE) < 0 ? MIN_PRICE : next;
    }

    static String symbol(final int index) {
        // Locale.ROOT: the default locale's digits would change the symbol, and with it every key and
        // link (under ar-EG, "%05d" renders Arabic-Indic digits).
        return String.format(Locale.ROOT, "SIM%05d", index);
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1_000L;
    }

    /** Mutable per-order book entry; all fields are read/written only under {@link #blotterLock}. */
    private static final class OrderState {

        private final String id;
        private final String symbol;
        private final String side;
        private final long qty;
        private final BigDecimal price;
        private final long createdMicros;
        private final long[] fillQtys;
        private final BigDecimal[] fillPrices;
        /** The symbol's model index when its fills are priced from the model (#302), else -1. */
        private final int modelIndex;
        private final List<RecordedExec> execs = new ArrayList<>();
        private long filledQty;
        private String status = STATUS_NEW;

        OrderState(final String orderId, final String orderSymbol, final String orderSide,
                final long orderQty, final BigDecimal basePrice, final long created,
                final long[] qtys, final BigDecimal[] prices, final int modelled) {
            this.id = orderId;
            this.symbol = orderSymbol;
            this.side = orderSide;
            this.qty = orderQty;
            this.price = basePrice;
            this.createdMicros = created;
            this.fillQtys = qtys;
            this.fillPrices = prices;
            this.modelIndex = modelled;
        }
    }

    /** An emitted execution, retained so a late blotter subscriber can replay it under its order. */
    private record RecordedExec(String id, FieldMap row) {
    }

    /** A blotter subscription: unregisters its listener on close (idempotent). */
    private final class BlotterSubscription implements Subscription {

        private final SubscriptionListener listener;
        private final AtomicBoolean closed = new AtomicBoolean();

        BlotterSubscription(final SubscriptionListener subscriptionListener) {
            this.listener = subscriptionListener;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                synchronized (blotterLock) {
                    blotterListeners.remove(listener);
                }
            }
        }
    }

    /**
     * A simulator subscription: a {@code closed} flag gates every callback so no delivery occurs
     * after {@link #close()} or {@link MarketSimulatorPlugin#stop()} (even if a zero-delay tick
     * raced ahead of registration), plus the cancellable tick handle. {@code close} is idempotent.
     */
    private final class SimSubscription implements Subscription {

        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile @Nullable ScheduledHandle handle;   // null until bind()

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
