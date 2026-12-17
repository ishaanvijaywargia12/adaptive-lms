package com.lms.config;

import com.lms.support.IntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Asks Hibernate to validate every entity against the migrated tenant schema.
 *
 * <p>The app runs with {@code ddl-auto: none}, so a mismatch otherwise only surfaces when the
 * statement runs. Three JSONB columns mapped as plain strings broke notifications and RAG
 * answers that way. A plain JPA context is used here because Hibernate's validation needs a
 * single schema, while the real application routes per tenant.
 */
class EntitySchemaValidationTest extends IntegrationTestBase {

    @EnableAutoConfiguration
    @EntityScan(basePackages = "com.lms")
    static class JpaOnly {
    }

    @Test
    void everyEntityMatchesTheTenantSchema() {
        String jdbcUrl = POSTGRES.getJdbcUrl() + "&currentSchema=validation_target,public";
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("public")
                .locations("classpath:db/migration/public")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("validation_target")
                .locations("classpath:db/migration/tenant")
                .createSchemas(true)
                .load()
                .migrate();

        SpringApplication application = new SpringApplication(JpaOnly.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setDefaultProperties(Map.of(
                "spring.config.name", "no-application-config",
                "spring.datasource.url", jdbcUrl,
                "spring.datasource.username", POSTGRES.getUsername(),
                "spring.datasource.password", POSTGRES.getPassword(),
                "spring.jpa.hibernate.ddl-auto", "validate",
                "spring.flyway.enabled", "false",
                "spring.batch.job.enabled", "false",
                "spring.autoconfigure.exclude",
                "org.springframework.boot.autoconfigure.batch.BatchAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                        + "org.springframework.boot.autoconfigure.security.oauth2.server.servlet.OAuth2AuthorizationServerAutoConfiguration"));

        try (ConfigurableApplicationContext context = application.run()) {
            assertThat(context.isRunning()).isTrue();
        }
    }
}
