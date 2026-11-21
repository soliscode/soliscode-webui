/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The default methods of the publisher, view and handler interfaces: what a transport that overrides none of
 * them gets, as their Javadoc promises it.
 */
class InterfaceDefaultsTest {

    @Test
    void demandScopesDeclaresEachScopesTableOnceInOrder() {
        final List<Set<String>> declared = new ArrayList<>();
        final DemandPublisher publisher = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                declared.add(tableIds);
            }

            @Override
            public void close() {
                // nothing held
            }
        };
        final Set<TableScope> scopes = new LinkedHashSet<>();
        scopes.add(new TableScope("files", FieldMap.builder().string("dir", "/a").build()));
        scopes.add(TableScope.unscoped("orders"));
        scopes.add(new TableScope("files", FieldMap.builder().string("dir", "/b").build()));

        publisher.demandScopes(scopes);

        assertEquals(1, declared.size(), "one full-set declaration, not one per scope");
        assertEquals(List.of("files", "orders"), List.copyOf(declared.get(0)),
                "the params are dropped, each table named once, in first-seen order");
    }

    @Test
    void demandScopesOfNothingDeclaresTheEmptySet() {
        final List<Set<String>> declared = new ArrayList<>();
        final DemandPublisher publisher = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                declared.add(tableIds);
            }

            @Override
            public void close() {
                // nothing held
            }
        };

        publisher.demandScopes(Set.of());

        assertEquals(List.of(Set.of()), declared, "an empty scope set releases every demand");
    }

    @Test
    void demandedScopesAreOneUnscopedScopePerDemandedTable() {
        final Set<String> tables = new LinkedHashSet<>(List.of("orders", "quotes"));
        final DemandView view = () -> tables;

        final Set<TableScope> scopes = view.demandedScopes();

        assertEquals(List.of(TableScope.unscoped("orders"), TableScope.unscoped("quotes")), List.copyOf(scopes));
        assertTrue(scopes.stream().allMatch(TableScope::isUnscoped), "no params are invented");
    }

    @Test
    void theDefaultChangeHintNeverFiresAndClosesQuietly() throws Exception {
        final AtomicInteger fired = new AtomicInteger();
        final DemandView view = Set::of;

        final AutoCloseable registration = view.onChange(fired::incrementAndGet);
        registration.close();
        registration.close();

        assertEquals(0, fired.get(), "a transport without a push signal never calls the listener");
    }

    @Test
    void publishWithEpochDropsTheEpoch() {
        final List<String> published = new ArrayList<>();
        final RecordPublisher publisher = new RecordPublisher() {
            @Override
            public void publish(final RecordDelta delta, final long srcTimestampMicros) {
                published.add(delta + "@" + srcTimestampMicros);
            }

            @Override
            public void status(final TableStatus status) {
                // not used
            }

            @Override
            public void close() {
                // nothing held
            }
        };
        final RecordDelta delta = new RecordDelta.Delete(RecordKey.of("k1"));

        publisher.publish(delta, 123L, 9L);

        assertEquals(List.of(delta + "@123"), published);
    }

    @Test
    void theDefaultTakeoverCallbackDeliversNothingElse() {
        final List<String> delivered = new ArrayList<>();
        final RecordHandler handler = new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                delivered.add("delta");
            }

            @Override
            public void onClear() {
                delivered.add("clear");
            }

            @Override
            public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                delivered.add("gap");
            }

            @Override
            public void onStatus(final TableStatus status) {
                delivered.add("status");
            }
        };

        assertDoesNotThrow(() -> handler.onTakeover(2L));

        assertTrue(delivered.isEmpty(), "the source-compatible default is a no-op, not a clear or a gap");
    }

    @Test
    void eachLeaseFromTheSingleMemberManagerIsHeldAtTheSameEpoch() {
        final SourceLease first = SingleMemberLeaseManager.INSTANCE.lease("src.a", "member-1");
        final SourceLease second = SingleMemberLeaseManager.INSTANCE.lease("src.b", "member-2");

        assertTrue(first.isHeld(), "held before the first heartbeat: there is no one to contend with");
        assertTrue(second.tryAcquireOrRenew(), "a second member is granted too");
        assertEquals(first.epoch(), second.epoch(), "the epoch never moves: there is never a takeover");
        first.close();
        assertTrue(first.isHeld(), "closing releases nothing");
    }
}
