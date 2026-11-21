/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import javax.sql.DataSource;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.webui.repository.ThemeRepository;
import com.soliscode.webui.repository.sql.SqlThemeRepository;

/**
 * Wires the user-owned-theme persistence into the monolith (ADR-0017; repository-and-audit.md). The
 * {@link DataSource} is Spring-Boot-auto-configured (application.yaml; embedded H2 in dev, PostgreSQL in
 * prod) and the schema is applied by Spring Boot's Flyway at startup (scanning {@code
 * classpath:db/migration}, which now also carries webui-repository-sql's {@code V2__user_theme.sql}).
 * The SQL repository is a plain library class (no Spring annotations, doc 12); this assembly-level
 * {@code @Configuration} is the only place that constructs it.
 */
@Configuration
public class ThemeConfiguration {

    /** Creates the configuration; Spring calls it once and then its {@code @Bean} methods. */
    public ThemeConfiguration() {
        // Spring instantiates (and proxies) this configuration class; it holds no state.
    }

    @Bean
    ThemeRepository themeRepository(final DataSource dataSource) {
        return new SqlThemeRepository(dataSource);
    }
}
