package com.socrates.ingestion;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Socrates ingestion service: turns uploaded course PDFs into tenant-filtered vectors in Qdrant.
 * It owns the write side of the vector store; the main backend only searches it.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class IngestionServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(IngestionServiceApplication.class, args);
    }
}
