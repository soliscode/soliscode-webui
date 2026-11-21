/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Adapter-role assembly entry point (ADR-0002, server-apps-and-plugins.md): runs data-source plugins
 * on the {@link com.soliscode.webui.plugin.host.PluginHost plugin host} over the Kafka transport, with
 * no SWP/UI surface. The {@link AdapterHost} bean owns the transport + host lifecycle and starts the
 * configured sources once the context is ready.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public final class WebuiAdapterApplication {

    private WebuiAdapterApplication() {
        // Spring Boot entry point; not instantiated (it has no @Bean methods to proxy).
    }

    /**
     * Starts the adapter's Spring Boot application.
     *
     * @param args command-line arguments, passed to Spring Boot (e.g. {@code --webui.transport=kafka})
     */
    public static void main(final String[] args) {
        SpringApplication.run(WebuiAdapterApplication.class, args);
    }
}
