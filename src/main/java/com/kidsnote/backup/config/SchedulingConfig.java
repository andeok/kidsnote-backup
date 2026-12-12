package com.kidsnote.backup.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables {@code @Scheduled} batch triggers only when
 * {@code app.backup.scheduling-enabled=true} (default). Tests override the
 * property to {@code false} so no scheduled batch fires during test runs.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "app.backup", name = "scheduling-enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
