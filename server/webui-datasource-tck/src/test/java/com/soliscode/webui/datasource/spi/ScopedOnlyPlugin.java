/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * The shape ADR-0035 §2 asks a parameterised source to take, and the one the TCK could not run before
 * #209: it overrides <strong>only</strong> the scoped {@code subscribe} and never the unscoped one.
 *
 * <p>Before #209 every SUBSCRIBE case errored here with {@code UnsupportedOperationException}, because
 * the kit called the unscoped overload while {@link DataSourcePlugin}'s default delegation runs
 * scoped → unscoped. It must be a purpose-built double rather than one of the bundled plugins: both
 * in-repo scoped implementors ({@code SystemInfoPlugin}, and the plugin template's FIX source) carry an
 * unscoped→scoped shim that hides the defect, which is precisely why it went unnoticed.
 *
 * <p>It also REQUIRES its scope on both paths, so the inherited cases themselves prove the scope reaches
 * the plugin rather than being silently dropped. No extra case, so the suite's size does not move.
 *
 * <p>Exactly what this covers, since the enumeration is what a later audit will work from: the kit has
 * <strong>ten</strong> scoped call sites since #210, seven {@code subscribe} and three
 * {@code snapshot}. This double is the only thing in the tree that can see any of the <em>seven
 * subscribe</em> sites fail. The {@code snapshot} sites are also covered by
 * {@code FilesystemPluginTckTest}, whose source refuses a scope with no {@code dir}. Three suites carry
 * a non-empty {@code scopeParams()}: this one, the filesystem one, and the plugin template's FIX
 * source — and the last of those is built by no gate in this repo (#238).
 */
public final class ScopedOnlyPlugin implements DataSourcePlugin {

    /** The scope the TCK subclass supplies; asserted against what arrives. */
    public static final String PARAM_VENUE = "venue";

    /**
     * A second, DECIMAL-typed scope param, so the kit's comparison rule is falsifiable (#210).
     *
     * <p>Every other scoped subject in the tree scopes by a string, where {@code ScopeValues.matches}
     * and {@code Objects.equals} agree — so mutating the kit to the wrong one stayed green, and the
     * choice was justified only by assertion. The rows below carry this param at a DIFFERENT SCALE
     * from the scope the fixture asks with ({@code 0.5} against {@code 0.50}), which is the one shape
     * that separates them: {@code BigDecimal.equals} compares scale, {@code compareTo} does not.
     *
     * <p>Not a contrivance. It is what a real source does — a decimal arrives with whatever scale the
     * backend stored, and ADR-0035/#186 made the scope's side canonical precisely because the two
     * never agree on it. A plugin author whose source returns a differently-scaled decimal would
     * otherwise have every row dropped by {@code SourceIngestBridge.outOfScope} in production.
     */
    public static final String PARAM_TICK = "tick";

    /** What rows carry: the same value as the fixture's scope, at a different scale. */
    private static final BigDecimal TICK_AS_STORED = new BigDecimal("0.5");

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private final Set<ScheduledHandle> active = ConcurrentHashMap.newKeySet();
    private PluginContext ctx;

    /**
     * Fails loudly if the scope did not arrive — which is what makes the inherited cases the falsifier,
     * with no extra case and no change to the suite's size.
     *
     * <p>If the kit ever stops passing {@code scopeParams()} at any of its scoped call sites, the
     * inherited case that uses that site goes red here. That matters most for the snapshot sites: every
     * other suite in the tree leaves {@code scopeParams()} empty, so un-scoping one would otherwise be
     * invisible everywhere.
     */
    private static String requireScope(final FieldMap params, final String call) {
        requirePresent(params, PARAM_VENUE, call);
        // Required too, or the kit could silently stop carrying it and the decimal coverage above
        // would evaporate without a single red case.
        requirePresent(params, PARAM_TICK, call);
        return params.getString(PARAM_VENUE);
    }

    private static void requirePresent(final FieldMap params, final String param, final String call) {
        if (!params.has(param)) {
            throw new IllegalArgumentException("the TCK did not carry the scope into " + call
                    + ": expected a '" + param + "' param from scopeParams(), got " + params);
        }
    }

    @Override
    public PluginDescriptor descriptor() {
        // SPI 0.5.0, not 0.1.0: this double uses supportedParams and the scoped subscribe, both of
        // which arrived long after 0.1.0. It is never discovered, so the version is inert — but this
        // class is the repo's reference for "the shape ADR-0035 §2 asks for", and a reference should not
        // model a declaration inconsistent with what it implements.
        return new PluginDescriptor("test.scoped-only", Version.of(0, 1, 0), Version.of(0, 5, 0),
                Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of(PARAM_VENUE, PARAM_TICK), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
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

    // Deliberately NO `subscribe(TableSpec, SubscriptionListener)` override. That absence is the whole
    // point of this double: with one, the defect #209 fixes would be invisible here too.

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
            final SubscriptionListener listener) {
        final String venue = requireScope(request.params(), "subscribe");
        final AtomicReference<Integer> cursor = new AtomicReference<>(0);
        final ScheduledHandle handle = ctx.scheduler().scheduleAtFixedRate(() -> {
            final int i = cursor.getAndUpdate(c -> (c + 1) % 4);
            listener.onRecord(RecordKey.of(venue + ":" + i), FieldMap.builder()
                    .string(PARAM_VENUE, venue)
                    .decimal(PARAM_TICK, TICK_AS_STORED)
                    .string("id", String.valueOf(i))
                    .build());
            // TWO patch shapes, because after #239 a scoped source may legitimately emit either and
            // this double is the repo's reference for what one may do.
            //
            // (1) CARRYING its param columns. The subject for the carried-column rule: a param column
            // a patch does carry must still match the scope, since one carrying a different value
            // would MOVE the row. Changing `venue` here to a different value is that mutation.
            listener.onPatch(RecordKey.of(venue + ":" + i), FieldMap.builder()
                    .string(PARAM_VENUE, venue)
                    .decimal(PARAM_TICK, TICK_AS_STORED)
                    .string("seq", String.valueOf(i))
                    .build());
            // (2) OMITTING them, onto the key upserted above. Before #239 the host dropped this under
            // any real scope and the kit was strict to match; now the row it lands on answers the
            // scope. This is the falsifier for a kit left strict — and note it is only legitimate
            // BECAUSE the upsert came first: the same delta for a key nothing holds INSERTS, and both
            // host and kit hold it to an upsert's rule.
            listener.onPatch(RecordKey.of(venue + ":" + i), FieldMap.builder()
                    .string("seq", String.valueOf(i + 100))
                    .build());
        }, Duration.ZERO, Duration.ofMillis(5));
        active.add(handle);
        return () -> {
            handle.cancel();
            active.remove(handle);
        };
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final String venue = requireScope(request.params(), "snapshot");
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            rows.add(Map.entry(RecordKey.of(venue + ":" + i), FieldMap.builder()
                    .string(PARAM_VENUE, venue)
                    .decimal(PARAM_TICK, TICK_AS_STORED)
                    .string("id", String.valueOf(i))
                    .build()));
        }
        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator = rows.iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return iterator;
            }

            @Override
            public boolean truncated() {
                return false;
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
    }
}
