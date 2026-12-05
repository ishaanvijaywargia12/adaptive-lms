package com.lms.module.ai.service;

import com.lms.module.ai.dto.StructuredDoubtAnswer;
import com.lms.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Against real Redis: the bugs here were serialization failures a mock would never show. */
@SpringBootTest
class RagCacheServiceIntegrationTest extends IntegrationTestBase {

    @Autowired
    private RagCacheService cache;

    private final UUID courseId = UUID.randomUUID();

    private StructuredDoubtAnswer answer() {
        return StructuredDoubtAnswer.builder()
                .sessionId(UUID.randomUUID())
                .answer("Polymorphism is ...")
                .sourceChunks(List.of("chunk one"))
                .resolvedAt(LocalDateTime.now())
                .build();
    }

    @Test
    void answerWithATimestampRoundTripsThroughRedis() {
        cache.put("tenant_demo", courseId, "What is polymorphism?", answer());

        var cached = cache.get("tenant_demo", courseId, "What is polymorphism?");

        assertThat(cached).isPresent();
        assertThat(cached.get().getAnswer()).isEqualTo("Polymorphism is ...");
        assertThat(cached.get().getResolvedAt()).isNotNull();
    }

    @Test
    void questionsDifferingOnlyInCaseAndPunctuationShareAnEntry() {
        cache.put("tenant_demo", courseId, "What is polymorphism?", answer());

        assertThat(cache.get("tenant_demo", courseId, "  WHAT is POLYMORPHISM!! ")).isPresent();
    }

    @Test
    void cacheIsIsolatedByTenantAndCourse() {
        cache.put("tenant_demo", courseId, "What is polymorphism?", answer());

        assertThat(cache.get("tenant_acme", courseId, "What is polymorphism?")).isEmpty();
        assertThat(cache.get("tenant_demo", UUID.randomUUID(), "What is polymorphism?")).isEmpty();
    }

    @Test
    void evictionRemovesOnlyThatCoursesAnswers() {
        UUID otherCourse = UUID.randomUUID();
        cache.put("tenant_demo", courseId, "What is polymorphism?", answer());
        cache.put("tenant_demo", otherCourse, "What is polymorphism?", answer());

        cache.evictByCourse("tenant_demo", courseId);

        assertThat(cache.get("tenant_demo", courseId, "What is polymorphism?")).isEmpty();
        assertThat(cache.get("tenant_demo", otherCourse, "What is polymorphism?")).isPresent();
    }
}
