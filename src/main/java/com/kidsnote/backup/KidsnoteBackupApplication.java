package com.kidsnote.backup;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class KidsnoteBackupApplication {

    public static void main(String[] args) {
        SpringApplication.run(KidsnoteBackupApplication.class, args);
    }
}
