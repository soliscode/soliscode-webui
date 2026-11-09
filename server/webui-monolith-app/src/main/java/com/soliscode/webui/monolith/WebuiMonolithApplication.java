package com.soliscode.webui.monolith;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * Monolith assembly entry point (ADR-0002): both roles in one process. M0 walking skeleton —
 * terminates a WebSocket and completes the SWP session handshake (auth stubbed).
 */
@SpringBootApplication
// Named explicitly rather than @ConfigurationPropertiesScan: this module has exactly one bound record
// and naming it keeps a future @ConfigurationProperties from being picked up by accident. The
// alternative matters here because SessionProperties carries a claim MAP that the metadata publish
// gate reads — a property that silently binds to nothing is the failure SessionClaimsBindingTest
// exists for (#197).
@EnableConfigurationProperties(SessionProperties.class)
public final class WebuiMonolithApplication {

    private WebuiMonolithApplication() {
        // Spring Boot entry point; not instantiated (it has no @Bean methods to proxy).
    }

    public static void main(final String[] args) {
        SpringApplication.run(WebuiMonolithApplication.class, args);
    }
}
