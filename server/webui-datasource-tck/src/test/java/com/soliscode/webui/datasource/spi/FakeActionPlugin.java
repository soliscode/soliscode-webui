/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A conformant reference {@link ActionPlugin}, the counterpart to {@link FakeSubscribePlugin} — and until
 * #214 the action kit had none.
 *
 * <p>That absence was not cosmetic. `AbstractActionPluginTck` had exactly one subclass in the whole repo,
 * in `webui-datasource-simulator`, so the kit was never run against a plugin whose only job is to satisfy
 * it, and nothing proved the kit passes a well-behaved plugin rather than merely failing bad ones. The gap
 * became visible when the TCK moved to its own module and 75 of its lines turned out to be unreachable
 * from every test that moved with it.
 *
 * <p>It answers on the SUCCESS arm with a non-empty {@code options()} map, because those are the arms the
 * kit's assertions actually reach — the failure arm is mutually exclusive with them for a single
 * plugin+request, so a double that refuses would leave the larger half uncovered.
 */
public final class FakeActionPlugin implements ActionPlugin {

    /** The parameter the kit's request asks about. */
    public static final String PARAM_VENUE = "venue";

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));

    @Override
    public PluginDescriptor descriptor() {
        // actionSpiVersion is REQUIRED for an ActionPlugin -- the kit caught its absence on the first
        // run of this double, which is the sort of thing a conformance kit with no self-test never says.
        // No capabilities and no spiVersion: capabilities describe the DATA-SOURCE SPI, and a pure
        // action plugin implements none of it. actionSpiVersion is what it declares instead. Both of
        // these the kit told me on the first two runs of this double -- which is precisely what a
        // conformance kit with no reference plugin of its own can never tell anyone.
        return new PluginDescriptor("test.fake-action", Version.of(0, 1, 0), null,
                Set.of(), Set.of(), Version.of(0, 1, 0));
    }

    @Override
    public void init(final PluginContext context) {
    }

    @Override
    public void start() {
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    @Override
    public ActionParams params(final ActionParamsRequest request) {
        // A repeatable read: the same request answers the same way every time, which the kit checks.
        return ActionParams.of(
                Map.of(PARAM_VENUE, "XLON"),
                Map.of(PARAM_VENUE, List.of("XLON", "XPAR", "XETR")));
    }
}
