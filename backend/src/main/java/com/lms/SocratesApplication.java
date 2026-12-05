package com.lms;

import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableJpaAuditing(auditorAwareRef = "auditorProvider")
@EnableCaching
@EnableScheduling
public class SocratesApplication {

    public static void main(String[] args) {
        // Every LocalDateTime in the app means UTC, whatever host it runs on
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(SocratesApplication.class, args);
    }
}
