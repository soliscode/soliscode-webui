/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import javax.sql.DataSource;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.webui.monolith.notification.AsyncNotificationHistory;
import com.soliscode.webui.repository.sql.SqlNotificationHistoryRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Wires the notification history into the monolith (notification-service.md §Persistence, #51). The
 * {@link DataSource} is Spring-Boot-auto-configured and the schema applied by Flyway at startup
 * (webui-repository-sql's {@code V4__notification_history.sql}). The exposed bean is the async bounded
 * adapter over the SQL repository — mirror of {@link AuditConfiguration}; {@code close} drains it on
 * shutdown. {@link NotificationGateway} injects it into the fan-out core.
 */
@Configuration
public class NotificationHistoryConfiguration {

    /** Creates the configuration; Spring calls it once and then its {@code @Bean} methods. */
    public NotificationHistoryConfiguration() {
        // Spring instantiates (and proxies) this configuration class; it holds no state.
    }

    @Bean(destroyMethod = "close")
    // The adapter's startup retention sweep touches notification_history immediately, so the bean must
    // initialize AFTER Flyway has applied V4 — without this it races the migration in a fresh context.
    @DependsOnDatabaseInitialization
    AsyncNotificationHistory notificationHistory(final DataSource dataSource, final MeterRegistry registry) {
        return new AsyncNotificationHistory(new SqlNotificationHistoryRepository(dataSource), registry);
    }
}
