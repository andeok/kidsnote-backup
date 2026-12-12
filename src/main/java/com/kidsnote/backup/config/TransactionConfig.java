package com.kidsnote.backup.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link TransactionTemplate} for the multi-step API operations (signup +
 * invite-code consumption, source/target cascade deletes). The underlying
 * {@link PlatformTransactionManager} ({@code DataSourceTransactionManager})
 * is auto-configured by Spring Boot from the single SQLite {@code DataSource}.
 */
@Configuration
public class TransactionConfig {

    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }
}
