/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.webui.audit.AsyncAuditSink;
import com.soliscode.webui.audit.SqlAuditSink;
import com.soliscode.webui.repository.AuditSink;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Wires the audit pipeline into the monolith (repository-and-audit.md). The {@link DataSource} is
 * Spring-Boot-auto-configured (application.yaml; embedded H2 in dev, PostgreSQL in prod) and the schema
 * is applied by Spring Boot's Flyway at startup (it scans {@code classpath:db/migration}, picking up
 * webui-audit's {@code V1__audit_event.sql}). The exposed {@link AuditSink} is the async batching sink
 * over the SQL sink; {@code close} drains it on shutdown.
 */
@Configuration
public class AuditConfiguration {

    /** Creates the configuration; Spring calls it once and then its {@code @Bean} methods. */
    public AuditConfiguration() {
        // Spring instantiates (and proxies) this configuration class; it holds no state.
    }

    @Bean(destroyMethod = "close")
    AuditSink auditSink(final DataSource dataSource, final MeterRegistry registry) {
        return new AsyncAuditSink(new SqlAuditSink(dataSource), registry);
    }
}
