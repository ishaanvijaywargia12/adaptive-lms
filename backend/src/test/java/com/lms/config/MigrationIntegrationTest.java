package com.lms.config;

import com.lms.support.IntegrationTestBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Booting the application is the migration test: FlywayMigrationRunner and DataSeeder run at startup. */
@SpringBootTest
class MigrationIntegrationTest extends IntegrationTestBase {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private FlywayMigrationRunner flywayMigrationRunner;

    @Test
    void cleanDatabaseGetsSharedAndTenantSchemasWithSeededUsers() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'tenants'",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT value FROM public.global_configs WHERE key = 'platform.name'",
                String.class)).isEqualTo("Socrates");
        // Tenant tables must not leak into public: that is what schema-per-tenant means
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = 'users'",
                Integer.class)).isZero();

        for (String schema : new String[]{"tenant_demo", "tenant_acme"}) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + schema + ".users", Integer.class))
                    .as("seeded users in " + schema).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + schema + ".users WHERE password_hash IS NOT NULL",
                    Integer.class)).isEqualTo(3);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + schema + ".quizzes", Integer.class))
                    .as("demo quiz in " + schema).isEqualTo(1);
        }
    }

    /**
     * Tenant schemas created before the migrations were split into public/ and tenant/ folders
     * ran every script, so their history records V1, which the tenant folder no longer has.
     */
    @Test
    void tenantSchemaMigratedBeforeTheFolderSplitStillUpgrades() {
        Flyway.configure()
                .dataSource(dataSource)
                .schemas("tenant_legacy")
                .locations("classpath:db/migration/public", "classpath:db/migration/tenant")
                .target("3")
                .createSchemas(true)
                .load()
                .migrate();

        flywayMigrationRunner.migrateTenantSchema("tenant_legacy");

        assertThat(new JdbcTemplate(dataSource).queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = 'tenant_legacy' AND table_name = 'users' AND column_name = 'password_hash'",
                Integer.class)).isEqualTo(1);
    }
}
