/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-language asset-ref drift fixture (ADR-0026, #141). The SAME
 * {@code metadata/vectors/assets/asset-refs.json} the TypeScript {@code asset-ref.vectors.test.ts}
 * runs is read here, so the publish gate and the client fail-safe cannot drift into two rules.
 *
 * <p>The contract is <strong>accept/reject parity only</strong>. Error wording is deliberately not
 * pinned, so diagnostics can improve on either side independently — the same split the expr vectors
 * use.
 *
 * <p>The fixture is stored pure-ASCII on purpose: it is a fixture about exact codepoints, and a
 * literal U+00A0 or U+FEFF in a file is invisible to a reviewer where {@code \\u00a0} is not. For the
 * same reason the canary test below builds its codepoints with {@link Character#toChars} rather than
 * embedding them — and because a Java {@code \\uXXXX} escape is processed BEFORE lexing, so writing
 * one for a control character corrupts the source file rather than the string.
 */
class AssetRefVectorTest {

    private static final Path VECTOR_FILE =
            Path.of("../../metadata/vectors/assets/asset-refs.json");

    private record RefCase(String name, String ref, boolean accept, String why) { }

    private static List<RefCase> load() {
        try {
            final JsonNode doc = new ObjectMapper().readTree(Files.readString(VECTOR_FILE));
            final List<RefCase> cases = new ArrayList<>();
            for (final JsonNode c : doc.path("cases")) {
                cases.add(new RefCase(
                        c.path("name").asText(),
                        c.path("ref").asText(),
                        c.path("accept").asBoolean(false),
                        c.path("why").asText()));
            }
            return cases;
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot read the shared asset-ref vectors at " + VECTOR_FILE, e);
        }
    }

    private static String pathContaining(final int codePoint) {
        return "/icons/" + new String(Character.toChars(codePoint)) + "x.svg";
    }

    @TestFactory
    Stream<DynamicTest> assetRefVectors() {
        return load().stream().map(c -> DynamicTest.dynamicTest(c.name(), () -> {
            if (c.accept()) {
                assertTrue(AssetRef.isSafe(c.ref()),
                        "expected ACCEPT but was rejected: " + c.name() + " - " + c.why());
            } else {
                assertFalse(AssetRef.isSafe(c.ref()),
                        "expected REJECT but was accepted: " + c.name() + " - " + c.why());
            }
        }));
    }

    /**
     * The fixture is the contract, so an empty or truncated one must fail loudly rather than pass
     * vacuously — a vector runner that silently runs zero cases is the classic green-but-dead gate.
     */
    @Test
    void theFixtureIsActuallyPopulated() {
        final List<RefCase> cases = load();
        assertTrue(cases.size() >= 30, "expected the full vector set, got " + cases.size());
        assertTrue(cases.stream().anyMatch(RefCase::accept), "no accept cases");
        assertTrue(cases.stream().anyMatch(c -> !c.accept()), "no reject cases");
    }

    /**
     * The drift canary, stated as a property rather than as data: the rejected set is a CODEPOINT
     * RANGE, not "whitespace". JavaScript's {@code /\s/} matches U+00A0, U+2028, U+FEFF and U+3000;
     * Java's {@code \s} matches none of them. If either side is ever "simplified" to a whitespace
     * predicate the vectors catch it — this test says why.
     */
    @Test
    void unicodeWhitespaceIsAPathCharacterButAsciiSpaceIsNot() {
        for (final int cp : new int[] {0x00A0, 0x2028, 0x2029, 0xFEFF, 0x3000, 0x2003}) {
            assertTrue(AssetRef.isSafe(pathContaining(cp)),
                    "U+" + Integer.toHexString(cp) + " is a path character, not whitespace to this rule");
        }
        for (final int cp : new int[] {0x0000, 0x0009, 0x000A, 0x000D, 0x001F, 0x0020, 0x007F}) {
            assertFalse(AssetRef.isSafe(pathContaining(cp)),
                    "U+" + Integer.toHexString(cp) + " is in the rejected range");
        }
    }

    /** Every codepoint in the rejected range, exhaustively — the range is small enough to just prove. */
    @Test
    void theEntireRejectedRangeIsRejected() {
        for (int cp = 0x0000; cp <= 0x0020; cp++) {
            assertFalse(AssetRef.isSafe(pathContaining(cp)), "U+" + Integer.toHexString(cp));
        }
        assertFalse(AssetRef.isSafe(pathContaining(0x007F)), "U+7f");
        // ...and the codepoints immediately outside it are not, so the boundary is exact.
        assertTrue(AssetRef.isSafe(pathContaining(0x0021)), "U+21 '!' is fine");
        assertTrue(AssetRef.isSafe(pathContaining(0x007E)), "U+7e '~' is fine");
        assertTrue(AssetRef.isSafe(pathContaining(0x0080)), "U+80 is outside the rejected set");
    }
}
