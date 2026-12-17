package com.lms.security;

import com.lms.module.course.entity.Course;
import com.lms.module.course.repository.CourseRepository;
import com.lms.support.IntegrationTestBase;
import com.lms.tenant.TenantContext;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class AuthServerIntegrationTest extends IntegrationTestBase {

    private static final String PKCE_CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGv-h-6nE8";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JWKSource<SecurityContext> jwkSource;

    @Autowired
    private CourseRepository courseRepository;

    private org.springframework.test.web.servlet.ResultActions authorize(String redirectUri) throws Exception {
        return mockMvc.perform(get("/oauth2/authorize")
                .param("response_type", "code")
                .param("client_id", "lms-frontend")
                .param("redirect_uri", redirectUri)
                .param("scope", "openid profile email roles")
                .param("code_challenge", PKCE_CHALLENGE)
                .param("code_challenge_method", "S256"));
    }

    @Test
    void registeredRedirectUriGoesToLogin() throws Exception {
        authorize("https://ishaanvijaywargia12.github.io/adaptive-lms/callback")
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", containsString("/login")));
    }

    @Test
    void thisServersOwnOriginIsARegisteredRedirectUri() throws Exception {
        // The Docker stack serves the SPA from the same origin as the API
        authorize("http://localhost:8080/callback")
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", containsString("/login")));
    }

    @Test
    void unregisteredRedirectUriIsRejected() throws Exception {
        authorize("https://attacker.example/callback").andExpect(status().isBadRequest());
    }

    @Test
    void tokenEndpointAnswersCorsPreflightFromTheSpa() throws Exception {
        mockMvc.perform(options("/oauth2/token")
                        .header("Origin", "http://localhost:5173")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
    }

    @Test
    void sockJsHandshakeIsNotBlockedByFormLogin() throws Exception {
        mockMvc.perform(get("/ws/info")).andExpect(status().isOk());
    }

    private String tokenFor(String email, String tenantSchema, String role) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(email)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .claim("email", email)
                .claim("tenant_id", tenantSchema)
                .claim("realm_access", Map.of("roles", List.of(role)))
                .build();
        JwtEncoder jwtEncoder = new NimbusJwtEncoder(jwkSource);
        return jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();
    }

    @Test
    void passwordHashIsNeverReturnedByTheApi() throws Exception {
        mockMvc.perform(get("/api/admin/users")
                        .header("Authorization", "Bearer " + tokenFor("admin@demo.com", "tenant_demo", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].email").exists())
                .andExpect(jsonPath("$.data.content[0].passwordHash").doesNotExist());
    }

    @Test
    void tenantHeaderCannotOverrideTheTokensTenant() throws Exception {
        // Each tenant's copy of the demo course has its own id, so compare ids across schemas
        TenantContext.setCurrentTenant("tenant_demo");
        String demoCourseId;
        try {
            demoCourseId = courseRepository.findPublishedCourses().stream()
                    .map(Course::getId).findFirst().orElseThrow().toString();
        } finally {
            TenantContext.clear();
        }

        String acmeStudent = tokenFor("student@acme.com", "tenant_acme", "STUDENT");

        // An acme user naming tenant "demo" in the header still only sees acme's data
        String body = mockMvc.perform(get("/api/courses")
                        .header("Authorization", "Bearer " + acmeStudent)
                        .header("X-Tenant-ID", "demo"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(demoCourseId);

        mockMvc.perform(get("/api/courses/" + demoCourseId)
                        .header("Authorization", "Bearer " + acmeStudent)
                        .header("X-Tenant-ID", "demo"))
                .andExpect(status().isNotFound());
    }

    @Test
    void tenantDataIsRoutedToItsOwnSchema() throws Exception {
        mockMvc.perform(get("/api/courses")
                        .header("Authorization", "Bearer " + tokenFor("student@demo.com", "tenant_demo", "STUDENT")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].title", startsWith("Object-Oriented")));
    }
}
