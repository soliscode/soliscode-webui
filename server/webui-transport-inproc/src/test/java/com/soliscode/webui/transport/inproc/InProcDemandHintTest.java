/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.inproc;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The in-proc DemandView hints a listener on each demand write/close and stops after the handle is closed (#45). */
class InProcDemandHintTest {

    @Test
    void firesTheChangeHintOnDemandAndCloseAndStopsAfterUnregister() throws Exception {
        final InProcTransport transport = new InProcTransport();
        final DemandView view = transport.demandView();
        final AtomicInteger hints = new AtomicInteger();
        final AutoCloseable handle = view.onChange(hints::incrementAndGet);

        final DemandPublisher publisher = transport.demandPublisher("ui-1");
        publisher.demand(Set.of("prices"));
        assertEquals(1, hints.get(), "a demand write hints the listener");
        assertEquals(Set.of("prices"), view.demandedTables(), "and the view reflects the new demand");

        publisher.demand(Set.of("prices", "blotter"));
        assertEquals(2, hints.get());

        publisher.close();
        assertEquals(3, hints.get(), "a publisher close (retract) also hints");
        assertTrue(view.demandedTables().isEmpty(), "the demand was retracted");

        handle.close(); // unregister the listener
        transport.demandPublisher("ui-2").demand(Set.of("x"));
        assertEquals(3, hints.get(), "no hint fires after the listener is unregistered");
    }
}
