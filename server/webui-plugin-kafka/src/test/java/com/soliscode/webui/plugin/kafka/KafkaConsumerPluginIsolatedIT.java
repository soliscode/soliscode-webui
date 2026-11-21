/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.kafka;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.SourceHandle;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shaded plugin, loaded through the real discovery into its child-first loader and driven by the real
 * host, consumes a topic when the calling thread's CONTEXT loader cannot see kafka-clients (#221).
 *
 * <p><strong>Why the existing ITs cannot see this.</strong> {@link KafkaConsumerPluginPackagingIT} loads
 * the same jar through the same loader and {@link KafkaConsumerPluginTckTest} drives a real broker, and
 * both pass with the defect present. The reason is this module's own classpath: kafka-clients is a
 * compile dependency, so in its test JVM the application loader — and therefore the default context
 * loader — can see every Kafka class. Kafka resolves class-typed config defaults through
 * {@code Utils.getContextOrKafkaClassLoader()}, which prefers the context loader, so there it finds them.
 * In the monolith there is no kafka-clients outside the plugin jar, {@code ConsumerConfig}'s static
 * initialiser cannot resolve the default of {@code sasl.oauthbearer.jwt.retriever.class}, and the first
 * subscribe dies with {@code ExceptionInInitializerError} (every one after it with
 * {@code NoClassDefFoundError}, the JVM's record of the failed initialisation).
 *
 * <p><strong>Through the host, not the plugin.</strong> An earlier version of this test called
 * {@code plugin.subscribe(...)} directly. That reproduces the defect but cannot verify the fix, because
 * the guarantee lives in how the HOST crosses into a plugin — so the test would have been asserting
 * against a path production never takes. It now starts a source and raises demand, which is what makes
 * the host subscribe.
 *
 * <p><strong>The stand-in, and which half it pins.</strong> The context loader is set to the PLATFORM
 * loader. That is not production's — production's is the monolith's application loader — and the
 * difference is deliberate: the defect needs a context loader that cannot see kafka-clients, and in this
 * JVM the application loader can. The platform loader reproduces the PROPERTY rather than the identity,
 * and it is a real loader rather than a fixture. The identity is not load-bearing:
 * {@code getContextOrKafkaClassLoader} asks the context loader for a class and either gets it or not.
 *
 * <p>Arriving at a delivered record covers both crossings, which succeed for different reasons: the
 * host wraps {@code subscribe}, where the consumer is constructed; and the poll loop the plugin hands to
 * {@code ctx.scheduler().execute(...)} inherits its submitter's context loader, so it keeps the plugin's
 * without the host doing anything further.
 */
@Testcontainers
class KafkaConsumerPluginIsolatedIT {

    @Container
    @SuppressWarnings("resource")
    private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.1"));

    private static final String PLUGIN_ID = "soliscode.kafka-consumer";

    @Test
    void theHostSubscribesAnIsolatedPluginWhoseLibraryResolvesClassesByName(@TempDir final Path pluginDir)
            throws Exception {
        final String topic = "isolated-" + UUID.randomUUID();
        seed(topic, "ROW1", "{\"id\":\"ROW1\",\"v\":7}");

        final Path jar = shadedPluginJar();
        Files.copy(jar, pluginDir.resolve(jar.getFileName()));
        final DiscoveredPlugin discovered =
                PluginDiscovery.discover(pluginDir).find(PLUGIN_ID).orElseThrow();
        assertNotSame(getClass().getClassLoader(), discovered.pluginClass().getClassLoader(),
                "the plugin must be in the isolated child-first loader — the path the fix is for");

        final TableSpec table = new TableSpec("kt", List.of("id"),
                TableSchema.of(TableSchema.column("id", FieldType.STRING),
                        TableSchema.column("v", FieldType.INT64)),
                Map.of("topic", topic));
        final CountDownLatch delivered = new CountDownLatch(1);

        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (InProcTransport transport = new InProcTransport()) {
            transport.subscribeRecords("kt", new DeliveryLatch(delivered));
            // From here to the finally, this thread is the monolith's reconcile thread: a context loader
            // with no kafka-clients in it.
            Thread.currentThread().setContextClassLoader(ClassLoader.getPlatformClassLoader());
            // `create` is the public embedder path — production defaults over a pre-built registry.
            final DefaultPluginHost host =
                    DefaultPluginHost.create(transport, PluginRegistry.of(List.of(discovered)));
            try {
                final SourceHandle handle = host.startSource(new SourceDefinition("md", PLUGIN_ID,
                        Map.of("bootstrapServers", bootstrap(),
                                "groupId", "isolated-" + UUID.randomUUID(),
                                "autoOffsetReset", "earliest"),
                        List.of(table)));
                // Lazy: the source does not subscribe until a table is demanded. This is the call that
                // reaches KafkaConsumerPlugin.subscribe, and so the KafkaConsumer constructor.
                handle.demand(Set.of("kt"));
                assertTrue(delivered.await(60, TimeUnit.SECONDS),
                        "no record reached the bus — the isolated plugin's consumer never ran");
            } finally {
                host.close();
            }
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /** Counts down on the first delta the host publishes for the table. */
    private record DeliveryLatch(CountDownLatch delivered) implements RecordHandler {
        @Override
        public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                final RecordDelta delta) {
            delivered.countDown();
        }

        @Override
        public void onClear() {
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
        }

        @Override
        public void onStatus(final TableStatus status) {
        }
    }

    private static void seed(final String topic, final String key, final String value) {
        final Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            producer.send(new ProducerRecord<>(topic, key, value));
            producer.flush();
        }
    }

    private static String bootstrap() {
        return KAFKA.getBootstrapServers().replace("PLAINTEXT://", "");
    }

    private static Path shadedPluginJar() throws IOException {
        final List<Path> jars;
        try (Stream<Path> files = Files.list(Path.of("target"))) {
            jars = files.filter(p -> p.getFileName().toString().endsWith("-plugin.jar")).toList();
        }
        assertEquals(1, jars.size(),
                "expected exactly one *-plugin.jar in target/ (stale jar? run mvn clean): " + jars);
        return jars.get(0);
    }
}
