/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;

/**
 * Registers the Jakarta WebSocket endpoint with the embedded container. The endpoint class is
 * registered (not exposed as a Spring bean) so the container instantiates one {@link SwpEndpoint}
 * per connection — per-session state (seq, sessionId) must not be shared.
 */
@Configuration
public class WebSocketConfig {

    /** Creates the configuration; Spring calls it once and then its {@code @Bean} methods. */
    public WebSocketConfig() {
        // Spring instantiates (and proxies) this configuration class; it holds no state.
    }

    /**
     * The exporter that registers {@link SwpEndpoint} with the container at {@code /swp}.
     *
     * @return an exporter for the one annotated endpoint class
     */
    @Bean
    public ServerEndpointExporter serverEndpointExporter() {
        final ServerEndpointExporter exporter = new ServerEndpointExporter();
        exporter.setAnnotatedEndpointClasses(SwpEndpoint.class);
        return exporter;
    }

    /**
     * The {@code Origin} check on the endpoint's path (#389): registered here, beside the exporter, so the
     * two name one path. A filter the application registers runs before Tomcat's {@code WsFilter}, so a
     * refused request is never upgraded (ADR-0053, Facts).
     *
     * @param environment where {@code webui.swp.allowed-origins} is read; a bad entry refuses boot
     * @param ledger counts each refusal in {@code swp.handshake.refused}
     * @return the filter, mapped to {@link SwpEndpoint#PATH}
     */
    @Bean
    FilterRegistrationBean<SwpOriginFilter> swpOriginFilter(final Environment environment,
            final AuthFailureLedger ledger) {
        final FilterRegistrationBean<SwpOriginFilter> registration = new FilterRegistrationBean<>(
                new SwpOriginFilter(AllowedOrigins.bind(environment),
                        () -> ledger.refused(SwpOriginFilter.REFUSAL_TAG)));
        registration.addUrlPatterns(SwpEndpoint.PATH);
        return registration;
    }
}
