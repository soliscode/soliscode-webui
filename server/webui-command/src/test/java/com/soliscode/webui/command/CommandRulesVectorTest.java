/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandReply;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of {@code metadata/vectors/command-rules/rules.json} (ADR-0055 D2): each case's command is
 * compiled by {@link CommandCatalog#compile} and its wire params submitted through {@link CommandRouter}, so the
 * outcome is the router's, from the shape gate to the handoff. The TS half is {@code command-rules.vectors.test.ts}.
 */
class CommandRulesVectorTest {

    private static final Path FILE = Path.of("..", "..", "metadata", "vectors", "command-rules", "rules.json");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestFactory
    Stream<DynamicTest> theRouterAppliesTheSharedRules() throws IOException {
        final JsonNode cases = JSON.readTree(Files.readString(FILE)).path("cases");
        assertTrue(cases.size() >= 15, "expected the full shared fixture, got " + cases.size());
        return StreamSupport.stream(cases.spliterator(), false)
                .map(c -> DynamicTest.dynamicTest(c.path("name").asText(), () -> run(c)));
    }

    private static void run(final JsonNode c) {
        final CompiledCommand command = compile(c.path("params")).find("cmd").orElseThrow();
        final FieldMap params = toFieldMap(c.path("wire"));
        if (c.has("visible") && !c.path("visible").isNull()) {
            final ParamRuleSet.Outcome ruled = command.rules().apply(params);
            final Set<String> visible = new TreeSet<>();
            final Set<String> required = new TreeSet<>(ruled.required());
            for (final ParamValidator v : command.params()) {
                if (!ruled.hidden().contains(v.id())) {
                    visible.add(v.id());
                    if (v.required()) {
                        required.add(v.id());
                    }
                }
            }
            assertEquals(ids(c.path("visible")), visible, "visible");
            assertEquals(ids(c.path("required")), required, "required");
        }
        final Recorder rec = new Recorder();
        try (CommandRouter router = new CommandRouter(compile(c.path("params")), rec, CommandAdmission.ALLOW_ALL,
                rec, rec, 256, Runnable::run)) {
            router.submit(new CommandContext("s", "203.0.113.9", "u", "a", Set.of(), Map.of(), rec),
                    CommandFrame.ungrouped(1, 7L, "cmd", params));
        }
        final JsonNode outcome = c.path("outcome").has("server") ? c.path("outcome").path("server") : c.path("outcome");
        if (outcome.isTextual()) {
            assertTrue(rec.rejects().isEmpty(), "expected accepted, got " + rec.rejects());
            assertEquals(1, rec.sent.size(), "one handoff");
            if (c.has("sent")) {
                assertEquals(ids(c.path("sent")), new TreeSet<>(rec.sent.get(0).params().columns()), "sent");
            }
            return;
        }
        assertTrue(rec.sent.isEmpty(), "a rejected command is never handed off");
        final CommandEvent.Reject reject = assertInstanceOf(CommandEvent.Reject.class, rec.rejects().get(0));
        final Set<String> fields = new TreeSet<>();
        reject.fieldErrors().forEach(e -> fields.add(e.field()));
        assertEquals(ids(outcome.path("fieldErrors")), fields, "field errors: " + reject.fieldErrors());
        c.path("messages").properties().forEach(m -> assertTrue(reject.fieldErrors().stream()
                .anyMatch(e -> e.field().equals(m.getKey()) && e.message().contains(m.getValue().asText())),
                m.getKey() + " should say " + m.getValue() + ": " + reject.fieldErrors()));
        if (c.has("audited")) {
            assertEquals(ids(c.path("audited")), new TreeSet<>(rec.audited.get(0).redactedParams().columns()),
                    "audited");
        }
    }

    private static CommandCatalog compile(final JsonNode params) {
        final ObjectNode doc = JSON.createObjectNode();
        doc.put("metadataVersion", "1.34");
        doc.putObject("app").put("id", "a").put("version", "1");
        doc.putArray("dataSources").addObject().put("id", "src").put("plugin", "p").put("adapterGroup", "g");
        final ObjectNode command = doc.putArray("commands").addObject();
        command.put("id", "cmd").put("source", "src").put("timeoutMs", 1000).put("unknownOutcomeGuidance", "check");
        command.set("params", params);
        return CommandCatalog.compile(new AppDefinition("a", "1", "etag", doc.toString()));
    }

    private static Set<String> ids(final JsonNode array) {
        final Set<String> out = new TreeSet<>();
        array.forEach(id -> out.add(id.asText()));
        return out;
    }

    private static FieldMap toFieldMap(final JsonNode wire) {
        final FieldMap.Builder out = FieldMap.builder();
        wire.properties().forEach(e -> out.put(e.getKey(), carrier(e.getValue())));
        return out.build();
    }

    /** A {@code {t, v}} wire value as the endpoint decodes it ({@code FieldValues}). */
    private static Object carrier(final JsonNode value) {
        final JsonNode v = value.path("v");
        return switch (value.path("t").asText()) {
            case "int64", "timestamp" -> Long.parseLong(v.asText());
            case "decimal" -> new BigDecimal(v.asText());
            case "float64" -> v.asDouble();
            case "bool" -> v.asBoolean();
            case "list" -> {
                final List<Object> list = new ArrayList<>();
                v.forEach(e -> list.add(carrier(e)));
                yield list;
            }
            default -> text(v);
        };
    }

    private static String text(final JsonNode v) {
        return v.has("$repeat") ? v.path("$repeat").get(0).asText().repeat(v.path("$repeat").get(1).asInt())
                : v.asText();
    }

    /** One object for every port the router needs: client, audit, scheduler and outbound. */
    private static final class Recorder implements CommandClient, CommandAudit, DeadlineScheduler, CommandOutbound {
        private final List<CommandEnvelope> sent = new CopyOnWriteArrayList<>();
        private final List<CommandAudit.Submission> audited = new CopyOnWriteArrayList<>();
        private final List<CommandEvent> events = new CopyOnWriteArrayList<>();

        List<CommandEvent> rejects() {
            return events.stream().filter(e -> e instanceof CommandEvent.Reject).toList();
        }

        @Override
        public CompletionStage<Void> send(final String adapterGroup, final CommandEnvelope command) {
            sent.add(command);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public AutoCloseable onReply(final Consumer<CommandReply> handler) {
            return () -> { };
        }

        @Override
        public Disposition captureSubmission(final Submission submission) {
            audited.add(submission);
            return Disposition.DURABLE;
        }

        @Override
        public void recordOutcome(final Outcome outcome) {
            assertFalse(outcome.result().isEmpty());
        }

        @Override
        public long nowNanos() {
            return 0;
        }

        @Override
        public Cancellable schedule(final Runnable task, final Duration delay) {
            return () -> { };
        }

        @Override
        public void emit(final CommandEvent event) {
            events.add(event);
        }
    }
}
