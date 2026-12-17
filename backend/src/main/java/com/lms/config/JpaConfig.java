package com.lms.config;

import com.lms.tenant.MultiTenantConnectionProviderImpl;
import com.lms.tenant.TenantIdentifierResolver;
import org.hibernate.cfg.AvailableSettings;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

/**
 * Wires schema-per-tenant routing into Hibernate and orders Flyway before JPA.
 *
 * <p>Hibernate only routes queries by tenant when it is handed a connection provider
 * and a tenant resolver. Without these two settings it silently runs every query against
 * the connection's default schema ({@code public}), where the tenant tables do not exist.
 *
 * <p>{@code @DependsOn("flywayMigrationRunner")} forces migrations to finish before the
 * auto-configured {@code LocalContainerEntityManagerFactoryBean} is created, because that
 * factory consumes this customizer.
 */
@Configuration
@DependsOn("flywayMigrationRunner")
public class JpaConfig {

    @Bean
    public HibernatePropertiesCustomizer hibernatePropertiesCustomizer(
            MultiTenantConnectionProviderImpl connectionProvider,
            TenantIdentifierResolver tenantIdentifierResolver) {
        return hibernateProperties -> {
            hibernateProperties.put(AvailableSettings.MULTI_TENANT_CONNECTION_PROVIDER, connectionProvider);
            hibernateProperties.put(AvailableSettings.MULTI_TENANT_IDENTIFIER_RESOLVER, tenantIdentifierResolver);
        };
    }
}
