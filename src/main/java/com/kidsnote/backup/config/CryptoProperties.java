package com.kidsnote.backup.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.crypto")
public class CryptoProperties {

    /**
     * Base64-encoded 32-byte (256-bit) master key used for AES-256-GCM.
     * No default on purpose: production must supply it via KIDSNOTE_MASTER_KEY.
     */
    private String masterKey;

    public String getMasterKey() {
        return masterKey;
    }

    public void setMasterKey(String masterKey) {
        this.masterKey = masterKey;
    }

    /**
     * Never prints the master key itself (AGENTS.md 1.1): only whether it is set.
     */
    @Override
    public String toString() {
        boolean set = masterKey != null && !masterKey.isBlank();
        return "CryptoProperties[masterKey=" + (set ? "***" : "<unset>") + "]";
    }
}
