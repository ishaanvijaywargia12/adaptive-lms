package com.lms.config;

import com.lms.module.user.entity.User;
import com.lms.module.user.repository.UserRepository;
import com.lms.tenant.Tenant;
import com.lms.tenant.TenantContext;
import com.lms.tenant.TenantRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;

/**
 * Seeds the default demo tenant, any extra tenants, and their demo users on startup.
 *
 * <p><strong>Ordering:</strong> {@code @Order(2)} runs after {@link FlywayMigrationRunner}
 * ({@code @Order(1)}). Both implement {@link InitializingBean}.
 *
 * <p><strong>Transaction safety:</strong> This class does NOT use a class-level
 * {@code @Transactional} because it switches {@code TenantContext} mid-execution.
 * Each database operation is wrapped in its own {@link TransactionTemplate} call
 * that opens a fresh connection AFTER setting the tenant schema, ensuring Hibernate
 * binds the correct schema for that session.
 *
 * <p>Idempotent — skips if data already exists.
 */
@Component
@RequiredArgsConstructor
@Slf4j
@Order(2)
@org.springframework.context.annotation.Lazy(false) // Must run at startup even with lazy-initialization on
public class DataSeeder implements InitializingBean {

    private final TenantRepository tenantRepository;
    private final UserRepository userRepository;
    private final FlywayMigrationRunner flywayMigrationRunner;
    private final TransactionTemplate transactionTemplate;
    private final DemoContentSeeder demoContentSeeder;

    @Value("${lms.tenant.default-slug:demo}")
    private String defaultTenantSlug;

    @Value("${lms.tenant.extra-seed-tenants:}")
    private String extraSeedTenants;

    @Value("${lms.seed.admin-password:Demo1234!}")
    private String adminPassword;

    @Value("${lms.seed.instructor-password:Demo1234!}")
    private String instructorPassword;

    @Value("${lms.seed.student-password:Demo1234!}")
    private String studentPassword;

    @Override
    public void afterPropertiesSet() {
        log.info("[SEEDER] Starting idempotent seed...");
        seedTenant(defaultTenantSlug);
        Arrays.stream(extraSeedTenants.split(","))
                .map(String::trim)
                .filter(slug -> !slug.isEmpty())
                .forEach(this::seedTenant);
        log.info("[SEEDER] Seed complete.");
    }

    private void seedTenant(String slug) {
        Tenant tenant = seedTenantRow(slug);
        seedDemoUsers(tenant, slug);
        demoContentSeeder.seed(tenant.getSchemaName(), "instructor@" + slug + ".com");
    }

    // ─── Tenant ───────────────────────────────────────────────────────────────

    private Tenant seedTenantRow(String slug) {
        // Check + create in a single transaction (public schema — no tenant context needed)
        return transactionTemplate.execute(status -> {
            var existing = tenantRepository.findBySubdomain(slug);
            if (existing.isPresent()) {
                log.info("[SEEDER] Tenant '{}' already exists. Skipping.", slug);
                return existing.get();
            }

            String schemaName = "tenant_" + slug;
            Tenant tenant = Tenant.builder()
                    .name(slug + " on Socrates")
                    .subdomain(slug)
                    .realmName("lms-" + slug)
                    .schemaName(schemaName)
                    .active(true)
                    .build();

            tenantRepository.save(tenant);
            log.info("[SEEDER] Created tenant subdomain='{}' schema='{}'", slug, schemaName);

            flywayMigrationRunner.migrateTenantSchema(schemaName);
            return tenant;
        });
    }

    // ─── Users ────────────────────────────────────────────────────────────────

    /**
     * Seeds demo users in the tenant schema.
     * Each call sets TenantContext BEFORE opening a transaction so Hibernate
     * routes to the correct schema. Context is always cleared in finally.
     */
    private void seedDemoUsers(Tenant tenant, String slug) {
        String schemaName = tenant.getSchemaName();

        seedUser(schemaName, "student@" + slug + ".com",    "Demo",  "Student",    User.UserRole.STUDENT, studentPassword);
        seedUser(schemaName, "instructor@" + slug + ".com", "Demo",  "Instructor", User.UserRole.INSTRUCTOR, instructorPassword);
        seedUser(schemaName, "admin@" + slug + ".com",      "LMS",   "Admin",      User.UserRole.ADMIN, adminPassword);
    }

    private void seedUser(String schemaName, String email,
                          String firstName, String lastName, User.UserRole role, String rawPassword) {
        TenantContext.setCurrentTenant(schemaName);
        try {
            transactionTemplate.execute(status -> {
                if (userRepository.existsByEmail(email)) {
                    log.debug("[SEEDER] User '{}' already exists.", email);
                    return null;
                }

                // keycloakId is intentionally null — it is filled on first login
                // by CurrentUserService.resolveOrProvision().
                // BCrypt-encode the provided password so Spring Auth Server can authenticate.
                String passwordHash = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode(rawPassword);
                User user = User.builder()
                        .keycloakId(null)
                        .email(email)
                        .firstName(firstName)
                        .lastName(lastName)
                        .role(role)
                        .active(true)
                        .passwordHash(passwordHash)
                        .build();

                userRepository.save(user);
                log.info("[SEEDER] Created demo user email='{}' role={}", email, role);
                return null;
            });
        } finally {
            // Not catching failures: an app that starts with no users looks healthy but
            // cannot log anyone in, so a failed seed has to stop startup visibly.
            TenantContext.clear();
        }
    }
}
