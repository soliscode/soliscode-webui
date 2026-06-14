package com.soliscode.webui.monolith;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Monolith assembly entry point (ADR-0002): both roles in one process. M0 walking skeleton —
 * terminates a WebSocket and completes the SWP session handshake (auth stubbed).
 */
@SpringBootApplication
public class WebuiMonolithApplication {

    public static void main(final String[] args) {
        SpringApplication.run(WebuiMonolithApplication.class, args);
    }
}
