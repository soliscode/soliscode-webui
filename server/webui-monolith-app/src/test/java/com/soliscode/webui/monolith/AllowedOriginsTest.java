/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code webui.swp.allowed-origins} (#389, doc 09 §Browser-side considerations): every entry that passes
 * boot is stored in the form a browser sends in {@code Origin}, so it can match, and every other refuses
 * boot naming itself. The binding is Spring's own property sources, in the order the Binder reads them.
 */
class AllowedOriginsTest {

    /** Each accepted entry and what a browser on that origin sends. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "https://app.example.com            | https://app.example.com",
        "HTTPS://App.Example.COM            | https://app.example.com",
        "https://app.example.com/           | https://app.example.com",
        "  https://app.example.com  \t      | https://app.example.com",
        "https://app.example.com:443        | https://app.example.com",
        "http://app.example.com:80          | http://app.example.com",
        "http://app.example.com:443         | http://app.example.com:443",
        "https://app.example.com:8443       | https://app.example.com:8443",
        "http://localhost:4174              | http://localhost:4174",
        "https://xn--bcher-kva.example      | https://xn--bcher-kva.example",
        "https://a-b.c-d.example            | https://a-b.c-d.example",
        "http://127.0.0.1:8080              | http://127.0.0.1:8080",
        "http://0.0.0.0                     | http://0.0.0.0",
        "http://255.255.255.255             | http://255.255.255.255",
        "http://[::1]:8080                  | http://[::1]:8080",
        "http://[0:0:0:0:0:0:0:1]           | http://[::1]",
        "http://[::ffff:192.0.2.1]          | http://[::ffff:c000:201]",
        "http://[::1.2.3.4]                 | http://[::102:304]",
        "http://[2001:DB8:0:0:1:0:0:1]      | http://[2001:db8::1:0:0:1]",
        "http://[2001:db8:0:0:0:1:0:0]      | http://[2001:db8::1:0:0]",
        "http://[1:0:0:2:0:0:0:3]           | http://[1:0:0:2::3]",
        "http://[1:0:2:3:4:5:6:7]           | http://[1:0:2:3:4:5:6:7]",
        "http://[0:0:0:0:0:0:0:0]           | http://[::]",
        "http://[1:2:3:4:5:6:7:0]           | http://[1:2:3:4:5:6:7:0]",
        "http://[0:0:1:0:0:0:0:0]           | http://[0:0:1::]",
        "http://[00ab:0001::]               | http://[ab:1::]",
        "http://[0000:0:0:0:0:0:0:1]        | http://[::1]",
        "http://[::ffff:0.0.0.0]            | http://[::ffff:0:0]"
    })
    void anEntryIsStoredAsTheBrowserSendsIt(final String entry, final String stored) {
        assertEquals(stored, AllowedOrigins.stored(entry));
    }

    /** Each refused entry: one the browser would never send, so it could never match. */
    @ParameterizedTest
    @ValueSource(strings = {
        "", "   ", "app.example.com", "null", "file:///tmp", "ws://app.example.com", "ftp://app.example.com",
        "https://", "https://app.example.com/shell.html", "https://app.example.com//",
        "https://app.example.com?x=1", "https://app.example.com#x", "https://user@app.example.com",
        "https://bücher.example", "https://app.example.com.", "https://app..example.com", "https://.example",
        "https://my_host.internal", "https://a b.example",
        "https://aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.example",
        "http://127.1", "http://0x7f.0.0.1", "http://0X7F.1", "http://1.2.3.08", "http://256.0.0.1",
        "http://1.2.3.4.5", "http://1.2.3", "http://01.2.3.4",
        "https://app.example.com:", "https://app.example.com:0", "https://app.example.com:08443",
        "https://app.example.com:65536", "https://app.example.com:123456", "https://app.example.com:8a",
        "https://app.example.com:-1", "https://app.example.com:+80",
        "http://[::1", "http://[::1]x", "http://[fe80::1%eth0]", "http://[fe80::1%25eth0]", "http://[1::2::3]",
        "http://[g::1]", "http://[1.2.3.4]", "http://[]", "http://::1",
        "http://[::00001]", "http://[00001::]", "http://[::ffff:01.2.3.4]", "http://[::ffff:1.2.3.04]"
    })
    void anEntryTheBrowserWouldNotSendRefusesBootNamingIt(final String entry) {
        final IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> AllowedOrigins.stored(entry));
        assertTrue(refused.getMessage().startsWith(AllowedOrigins.PROPERTY + ": \"" + entry + "\" is not an origin"),
                refused.getMessage());
    }

    @Test
    void aNonAsciiHostIsToldToUsePunycode() {
        assertTrue(assertThrows(IllegalStateException.class, () -> AllowedOrigins.stored("https://bücher.example"))
                .getMessage().contains("punycode"));
    }

    @Test
    void unsetIsEmpty() {
        assertEquals(Set.of(), AllowedOrigins.bind(environment()));
    }

    @Test
    void aSingleValueIsSplitOnCommasAndEachElementTrimmed() {
        assertEquals(Set.of("https://a.example", "https://b.example:8443"), AllowedOrigins.bind(environment(
                source("args", Map.of(AllowedOrigins.PROPERTY, "https://a.example, HTTPS://B.example:8443/")))));
    }

    /** The environment-variable spelling, through Spring's relaxed binding. */
    @Test
    void theEnvironmentVariableIsRead() {
        final StandardEnvironment environment = environment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of("WEBUI_SWP_ALLOWEDORIGINS", "https://a.example,https://b.example")));
        assertEquals(Set.of("https://a.example", "https://b.example"), AllowedOrigins.bind(environment));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", " \t "})
    void aBlankSingleValueIsEmpty(final String value) {
        assertEquals(Set.of(),
                AllowedOrigins.bind(environment(source("args", Map.of(AllowedOrigins.PROPERTY, value)))));
    }

    /** Spring's own converter would drop these elements; the server splits the value itself, and refuses. */
    @ParameterizedTest
    @ValueSource(strings = {"https://a.example,", ",https://a.example", "https://a.example,,https://b.example",
        "https://a.example, ,https://b.example"})
    void anEmptyElementInASingleValueRefusesBoot(final String value) {
        assertThrows(IllegalStateException.class,
                () -> AllowedOrigins.bind(environment(source("args", Map.of(AllowedOrigins.PROPERTY, value)))));
    }

    @Test
    void aListIsBoundAsAList() {
        assertEquals(Set.of("https://a.example", "https://b.example"), AllowedOrigins.bind(environment(source("yaml",
                Map.of(AllowedOrigins.PROPERTY + "[0]", "https://a.example",
                        AllowedOrigins.PROPERTY + "[1]", "https://b.example")))));
    }

    @Test
    void aBlankElementInAListRefusesBoot() {
        assertThrows(IllegalStateException.class, () -> AllowedOrigins.bind(environment(source("yaml",
                Map.of(AllowedOrigins.PROPERTY + "[0]", "https://a.example", AllowedOrigins.PROPERTY + "[1]", " ")))));
    }

    /** A list in a higher source wins, whole, over a string in a lower one, as the Binder decides it. */
    @Test
    void aHigherListWinsOverALowerString() {
        assertEquals(Set.of("https://list.example"), AllowedOrigins.bind(environment(
                source("high", Map.of(AllowedOrigins.PROPERTY + "[0]", "https://list.example")),
                source("low", Map.of(AllowedOrigins.PROPERTY, "https://string.example,")))));
    }

    @Test
    void aHigherStringWinsOverALowerList() {
        assertEquals(Set.of("https://string.example"), AllowedOrigins.bind(environment(
                source("high", Map.of(AllowedOrigins.PROPERTY, "https://string.example")),
                source("low", Map.of(AllowedOrigins.PROPERTY + "[0]", "https://list.example")))));
    }

    /** A blank value above a list turns the check off, as the Binder would: the boot line says so. */
    @Test
    void aHigherBlankValueWinsOverALowerList() {
        assertEquals(Set.of(), AllowedOrigins.bind(environment(
                source("high", Map.of(AllowedOrigins.PROPERTY, "")),
                source("low", Map.of(AllowedOrigins.PROPERTY + "[0]", "https://list.example")))));
    }

    /** Placeholders resolve, in either form, as the Binder resolves them anywhere else. */
    @Test
    void aPlaceholderResolvesInEitherForm() {
        final MapPropertySource values = source("values", Map.of("SHELL_HOST", "shell.example"));
        assertEquals(Set.of("https://shell.example", "https://b.example"), AllowedOrigins.bind(environment(
                source("args", Map.of(AllowedOrigins.PROPERTY, "https://${SHELL_HOST},${MISSING:https://b.example}")),
                values)));
        assertEquals(Set.of("https://shell.example"), AllowedOrigins.bind(environment(
                source("yaml", Map.of(AllowedOrigins.PROPERTY + "[0]", "https://${SHELL_HOST}")), values)));
    }

    /** A value that is not a string (set programmatically) converts as the Binder converts it. */
    @Test
    void aCollectionValueIsReadAsItsElements() {
        assertEquals(Set.of("https://a.example", "https://b.example"), AllowedOrigins.bind(environment(source("code",
                Map.of(AllowedOrigins.PROPERTY, java.util.List.of("https://a.example", "https://b.example"))))));
    }

    /** A collection whose one element is blank refuses boot, as a blank list element does; it is not a blank value. */
    @Test
    void aCollectionWithABlankElementRefusesBoot() {
        assertThrows(IllegalStateException.class, () -> AllowedOrigins.bind(environment(
                source("code", Map.of(AllowedOrigins.PROPERTY, java.util.List.of(" "))),
                source("low", Map.of(AllowedOrigins.PROPERTY + "[0]", "https://a.example")))));
    }

    /** A source with only a non-indexed child gives no list, so a lower source's list is taken, as the Binder does. */
    @Test
    void aNonIndexedChildDoesNotHideALowerList() {
        assertEquals(Set.of("https://a.example"), AllowedOrigins.bind(environment(
                source("high", Map.of(AllowedOrigins.PROPERTY + ".x", "y")),
                source("low", Map.of(AllowedOrigins.PROPERTY + "[0]", "https://a.example")))));
    }

    @Test
    void theBootLineSaysWhetherTheCheckIsOn() {
        assertEquals("on, 1 origin", AllowedOrigins.describe(Set.of("https://a.example")));
        assertEquals("off (webui.swp.allowed-origins is empty)", AllowedOrigins.describe(Set.of()));
        assertEquals("on, 2 origins", AllowedOrigins.describe(Set.of("https://a.example", "https://b.example")));
    }

    /** The bean really reads the setting: the application itself refuses to start on a bad entry. */
    @Test
    void theApplicationRefusesToStartOnABadEntry() {
        final Exception refused = assertThrows(Exception.class, () -> new SpringApplicationBuilder(
                WebuiMonolithApplication.class)
                .run("--server.port=0", "--" + AllowedOrigins.PROPERTY + "=https://app.example.com/shell.html")
                .close());
        Throwable cause = refused;
        while (cause.getCause() != null && !(cause instanceof IllegalStateException
                && cause.getMessage() != null && cause.getMessage().startsWith(AllowedOrigins.PROPERTY))) {
            cause = cause.getCause();
        }
        assertTrue(cause.getMessage() != null && cause.getMessage().contains("\"https://app.example.com/shell.html\""),
                String.valueOf(refused));
    }

    /** Sources highest priority first, attached as a booted application's are. */
    private static StandardEnvironment environment(final MapPropertySource... sources) {
        final StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().forEach(s -> environment.getPropertySources().remove(s.getName()));
        for (final MapPropertySource source : sources) {
            environment.getPropertySources().addLast(source);
        }
        ConfigurationPropertySources.attach(environment);
        return environment;
    }

    private static MapPropertySource source(final String name, final Map<String, Object> properties) {
        return new MapPropertySource(name, properties);
    }
}
