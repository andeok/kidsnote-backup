package com.kidsnote.backup.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.kidsnote.backup.util.CryptoService;

@Configuration
public class CryptoConfig {

    /**
     * Builds the {@link CryptoService} from the configured master key.
     * Fails fast at startup when the key is missing or invalid.
     */
    @Bean
    public CryptoService cryptoService(CryptoProperties properties) {
        return new CryptoService(properties.getMasterKey());
    }
}
