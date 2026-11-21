/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.ArrayList;
import java.util.List;

import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.common.config.TopicConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The lock topic's invariants (issue #44), checked on an EXISTING topic's described partitions and config:
 * each violation is refused with the message naming it, and a topic that keeps them all is accepted.
 * Kafka-free: the checks read only what {@code describeTopics}/{@code describeConfigs} return.
 */
class LockTopicCheckTest {

    private static final String TOPIC = "swp.lock";
    private static final long TTL = 10_000L;

    /** The config {@code ensureLockTopic} creates, with {@code overrides} replacing or removing entries. */
    private static Config config(final String... overrides) {
        final List<ConfigEntry> entries = new ArrayList<>(List.of(
                new ConfigEntry(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE),
                new ConfigEntry(TopicConfig.MESSAGE_TIMESTAMP_TYPE_CONFIG, "LogAppendTime"),
                new ConfigEntry(TopicConfig.RETENTION_MS_CONFIG, "600000"),
                new ConfigEntry(TopicConfig.RETENTION_BYTES_CONFIG, "-1")));
        for (int i = 0; i < overrides.length; i += 2) {
            final String name = overrides[i];
            entries.removeIf(entry -> entry.name().equals(name));
            if (overrides[i + 1] != null) {
                entries.add(new ConfigEntry(name, overrides[i + 1]));
            }
        }
        return new Config(entries);
    }

    private static String refusal(final Config config) {
        return assertThrows(IllegalStateException.class,
                () -> KafkaLeaseManager.checkLockTopicConfig(TOPIC, config, TTL)).getMessage();
    }

    @Test
    void aTopicKeepingEveryInvariantIsAccepted() {
        assertDoesNotThrow(() -> KafkaLeaseManager.checkLockTopicPartitions(TOPIC, 1));
        assertDoesNotThrow(() -> KafkaLeaseManager.checkLockTopicConfig(TOPIC, config(), TTL));
        // Unbounded time retention, and exactly the 2×TTL floor, are both long enough.
        assertDoesNotThrow(() -> KafkaLeaseManager.checkLockTopicConfig(TOPIC,
                config(TopicConfig.RETENTION_MS_CONFIG, "-1"), TTL));
        assertDoesNotThrow(() -> KafkaLeaseManager.checkLockTopicConfig(TOPIC,
                config(TopicConfig.RETENTION_MS_CONFIG, "20000"), TTL));
    }

    @Test
    void aTopicWithMoreThanOnePartitionIsRefused() {
        assertEquals("lock topic swp.lock must have 1 partition, has 3", assertThrows(IllegalStateException.class,
                () -> KafkaLeaseManager.checkLockTopicPartitions(TOPIC, 3)).getMessage());
    }

    @Test
    void anyCompactionOrNoDeletePolicyIsRefused() {
        for (final String policy : new String[] {"compact", "compact,delete", "delete, compact"}) {
            assertEquals("lock topic swp.lock must use delete-only retention (no compaction), is: " + policy,
                    refusal(config(TopicConfig.CLEANUP_POLICY_CONFIG, policy)), policy);
        }
        assertEquals("lock topic swp.lock must use delete-only retention (no compaction), is: null",
                refusal(config(TopicConfig.CLEANUP_POLICY_CONFIG, null)), "no policy at all");
    }

    @Test
    void createTimeTimestampsAreRefused() {
        assertEquals("lock topic swp.lock must use message.timestamp.type=LogAppendTime, is: CreateTime",
                refusal(config(TopicConfig.MESSAGE_TIMESTAMP_TYPE_CONFIG, "CreateTime")));
    }

    @Test
    void timeRetentionBelowTwiceTheTtlIsRefused() {
        assertEquals("lock topic swp.lock retention.ms=19999 is below the 2×TTL floor (20000)",
                refusal(config(TopicConfig.RETENTION_MS_CONFIG, "19999")));
    }

    @Test
    void anyByteRetentionIsRefused() {
        assertEquals("lock topic swp.lock has byte retention (0) that could truncate below the time-retention"
                + " invariant", refusal(config(TopicConfig.RETENTION_BYTES_CONFIG, "0")));
    }
}
