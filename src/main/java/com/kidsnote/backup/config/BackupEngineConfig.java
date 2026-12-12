package com.kidsnote.backup.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.kidsnote.backup.service.Sleeper;

/**
 * Infrastructure beans for the batch engine: the {@link Clock} all services
 * use (injectable/fixed in tests) and the default {@link Sleeper}
 * ({@code Thread::sleep}, replaced by a recording sleeper in tests so the
 * 15-45s / 500-1500ms pacing never actually waits).
 */
@Configuration
public class BackupEngineConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public Sleeper sleeper() {
        return Thread::sleep;
    }
}
