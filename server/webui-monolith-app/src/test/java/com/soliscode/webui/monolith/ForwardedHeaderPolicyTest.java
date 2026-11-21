/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.filter.ForwardedHeaderFilter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The boot check on how X-Forwarded-For is trusted (ADR-0053 D2): it looks at what is installed. */
class ForwardedHeaderPolicyTest {

    private static TomcatServletWebServerFactory withValve() {
        final TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
        factory.addEngineValves(new RemoteIpValve());
        return factory;
    }

    private static String customizeAndCapture(final TomcatServletWebServerFactory factory,
            final MockEnvironment env) {
        try (CapturedLog captured = CapturedLog.of(ForwardedHeaderPolicy.class)) {
            new ForwardedHeaderPolicy(new DefaultListableBeanFactory(), env).customize(factory);
            return String.join("\n", captured.lines());
        }
    }

    @Test
    void aValveWithTheDefaultProxiesWarns() {
        final String log = customizeAndCapture(withValve(), new MockEnvironment());
        assertTrue(log.startsWith("WARN X-Forwarded-For is trusted from every private-range peer"), log);
    }

    @Test
    void aValveWithNarrowedProxiesDoesNotWarn() {
        final MockEnvironment env = new MockEnvironment()
                .withProperty(ForwardedHeaderPolicy.INTERNAL_PROXIES, "10.0.0.5/32");
        assertEquals("", customizeAndCapture(withValve(), env));
    }

    @Test
    void noValveDoesNotWarn() {
        assertEquals("", customizeAndCapture(new TomcatServletWebServerFactory(), new MockEnvironment()));
    }

    @Test
    void aForwardedHeaderFilterRefusesBootAsABeanOrARegistration() {
        final DefaultListableBeanFactory bare = new DefaultListableBeanFactory();
        bare.registerSingleton("forwarded", new ForwardedHeaderFilter());
        assertThrows(IllegalStateException.class, () -> new ForwardedHeaderPolicy(bare, new MockEnvironment())
                .customize(new TomcatServletWebServerFactory()));

        final DefaultListableBeanFactory registered = new DefaultListableBeanFactory();
        registered.registerSingleton("forwardedRegistration",
                new FilterRegistrationBean<>(new ForwardedHeaderFilter()));
        assertThrows(IllegalStateException.class, () -> new ForwardedHeaderPolicy(registered,
                new MockEnvironment()).customize(new TomcatServletWebServerFactory()));
    }

    /**
     * In a real boot, under the shipped {@code none}, setting only {@code protocol-header} makes Spring Boot
     * install the valve, and the check (ordered after Boot's customizer) sees it. Order it first, or key it
     * on the strategy property, and this WARN never comes.
     */
    @Test
    void theApplicationWarnsWhenAProtocolHeaderAloneInstallsTheValve() {
        try (CapturedLog captured = CapturedLog.of(ForwardedHeaderPolicy.class)) {
            new SpringApplicationBuilder(WebuiMonolithApplication.class)
                    .run("--server.port=0", "--server.tomcat.remoteip.protocol-header=X-Forwarded-Proto")
                    .close();
            assertTrue(captured.lines().stream().anyMatch(l -> l.startsWith("WARN X-Forwarded-For is trusted")),
                    String.valueOf(captured.lines()));
        }
    }

    /**
     * The customizer is really applied: the application itself refuses to start under {@code framework}.
     * Drop the check (or let the customizer's type stop matching the factory) and it starts.
     */
    @Test
    void theApplicationRefusesToStartUnderTheFrameworkStrategy() {
        final Exception refused = assertThrows(Exception.class, () -> new SpringApplicationBuilder(
                WebuiMonolithApplication.class)
                // Arguments, not .properties(): those are DEFAULTS, and application.yaml's explicit `none`
                // would win over them, so the application would start for the wrong reason.
                .run("--server.port=0", "--server.forward-headers-strategy=framework").close());
        Throwable cause = refused;
        while (cause.getCause() != null && !(cause instanceof IllegalStateException
                && cause.getMessage() != null && cause.getMessage().contains("ForwardedHeaderFilter"))) {
            cause = cause.getCause();
        }
        assertTrue(cause.getMessage() != null && cause.getMessage().contains("ForwardedHeaderFilter"),
                String.valueOf(refused));
    }
}
