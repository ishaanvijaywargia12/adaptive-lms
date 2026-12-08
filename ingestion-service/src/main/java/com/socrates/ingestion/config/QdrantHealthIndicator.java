package com.socrates.ingestion.config;

import io.qdrant.client.QdrantClient;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/** Part of the readiness group: no point taking work while the vector store is unreachable. */
@Component("qdrant")
public class QdrantHealthIndicator implements HealthIndicator {

    private final QdrantClient qdrant;

    public QdrantHealthIndicator(QdrantClient qdrant) {
        this.qdrant = qdrant;
    }

    @Override
    public Health health() {
        try {
            var reply = qdrant.healthCheckAsync().get(2, TimeUnit.SECONDS);
            return Health.up().withDetail("version", reply.getVersion()).build();
        } catch (Exception e) {
            return Health.down(e).build();
        }
    }
}
