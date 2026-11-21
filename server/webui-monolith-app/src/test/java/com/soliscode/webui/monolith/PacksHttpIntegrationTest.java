/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code /packs} over real HTTP (#275, ADR-0045 D10): the index, a bundle with its type and nosniff, and
 * every way a request could reach a file that is not one of an operator pack's own.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class PacksHttpIntegrationTest {

    private static final Path PACKS = installed();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void packsDir(final DynamicPropertyRegistry registry) {
        registry.add("webui.packs.dir", PACKS::toString);
    }

    @AfterAll
    static void removeInstall() throws IOException {
        try (Stream<Path> walk = Files.walk(PACKS.getParent())) {
            for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static Path installed() {
        try {
            final Path root = Files.createTempDirectory("webui-packs-it");
            final Path dir = Files.createDirectories(root.resolve("packs"));
            final Path probe = PackFixture.install(dir, "probe", "1.0.0");
            final Path secret = Files.writeString(root.resolve("secret.json"), "{\"secret\":true}");
            Files.createSymbolicLink(probe.resolve("escape.json"), secret);
            Files.writeString(probe.resolve(".hidden.js"), "hidden");
            Files.writeString(probe.resolve("notes.txt"), "text");
            return dir;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private HttpResponse<String> get(final String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theIndexListsTheInstalledPacksInFullAndNothingElse() throws Exception {
        final HttpResponse<String> reply = get("/packs/index.json");
        assertEquals(200, reply.statusCode());
        assertTrue(reply.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        assertEquals("nosniff", reply.headers().firstValue("X-Content-Type-Options").orElse(""));
        final JsonNode body = MAPPER.readTree(reply.body());
        // Only the installed packs: no pack is on the classpath, so nothing is listed beside them (ADR-0046).
        assertEquals(List.of("operator"), PackFixture.fieldNames(body));
        assertEquals(1, body.path("operator").size());
        final JsonNode probe = body.path("operator").path(0);
        assertEquals("probe", probe.path("declaration").path("id").asText());
        assertEquals("list", probe.path("declaration").path("viewTypes").path(0).path("name").asText());
        assertEquals("/packs/probe/probe-abc123.js", probe.path("bundle").asText());
        assertTrue(probe.path("problem").isNull());
    }

    @Test
    void aBundleIsServedAsAModuleThatMustNotBeSniffed() throws Exception {
        final HttpResponse<String> reply = get("/packs/probe/probe-abc123.js");
        assertEquals(200, reply.statusCode());
        assertEquals("text/javascript", reply.headers().firstValue("Content-Type").orElse("").split(";")[0]);
        assertEquals("nosniff", reply.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals("export default {};\n", reply.body());
    }

    @Test
    void theDevExtendEndpointPublishesOperatorPackPanelsAndRefusesBadOnesWithTheErrors() throws Exception {
        final String ok = "{\"panels\": [{\"id\": \"panel.probe-list\", \"title\": \"Probe\", \"view\": "
                + "{\"type\": \"probe.list\", \"table\": \"prices\", \"bind\": {\"label\": \"symbol\"}}}]}";
        final String bad = ok.replace("\"symbol\"", "\"no-such-column\"");
        final String other = ok.replace("panel.probe-list", "panel.probe-other");
        try {
            assertEquals(200, post("/dev/metadata/extend", ok).statusCode());
            assertEquals(200, post("/dev/metadata/extend", ok).statusCode(), "the same set republishes");
            // A DIFFERENT set is a different version, not a refused re-publish of an immutable one.
            assertEquals(200, post("/dev/metadata/extend", other).statusCode());
            final HttpResponse<String> refused = post("/dev/metadata/extend", bad);
            assertEquals(422, refused.statusCode());
            assertTrue(refused.body().contains("no-such-column"), refused.body());
        } finally {
            assertEquals(200, post("/dev/metadata/reset", "").statusCode());
        }
    }

    private HttpResponse<String> post(final String path, final String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void nothingOutsideAnOperatorPacksOwnFilesIsServed() throws Exception {
        for (final String path : new String[] {
            "/packs/probe/escape.json",            // a symlink out of the pack directory
            "/packs/probe/..%2Fprobe%2Fpack.json", // an encoded traversal
            "/packs/probe/%2e%2e/secret.json",
            "/packs/probe/.hidden.js",             // a dot file
            "/packs/probe/notes.txt",              // not a type a pack serves
            "/packs/probe/missing.js",
            "/packs/finance/pack.json",            // a pack this deployment does not install
            "/packs/nope/x.js",
        }) {
            final HttpResponse<String> reply = get(path);
            assertTrue(reply.statusCode() >= 400, path + " → " + reply.statusCode());
            // The secret file's CONTENT; an error body may echo the requested path, which names it.
            assertFalse(reply.body().contains("\"secret\":true"), path);
        }
    }
}
