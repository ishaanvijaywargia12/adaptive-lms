package com.lms.module.lesson.service;

import com.lms.common.exception.ResourceNotFoundException;
import com.lms.common.service.MinioStorageService;
import com.lms.common.exception.BusinessLogicException;
import com.lms.kafka.event.RagDocumentIngestionEvent;
import com.lms.kafka.producer.KafkaProducerService;
import com.lms.module.lesson.entity.Lesson;
import com.lms.module.module.repository.CourseModuleRepository;
import com.lms.tenant.TenantContext;
import com.lms.module.lesson.repository.LessonRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class LessonService {

    private final LessonRepository lessonRepository;
    private final MinioStorageService minioStorageService;
    private final CourseModuleRepository moduleRepository;
    private final KafkaProducerService kafkaProducer;

    @Transactional
    public Lesson createLesson(UUID moduleId, CreateLessonRequest request) {
        Lesson lesson = Lesson.builder()
                .moduleId(moduleId)
                .title(request.title())
                .contentType(Lesson.ContentType.valueOf(request.contentType()))
                .contentText(request.contentText())
                .orderIndex(request.orderIndex())
                .preview(request.preview())
                .build();
        return lessonRepository.save(lesson);
    }

    public List<Lesson> getLessonsForModule(UUID moduleId) {
        return lessonRepository.findByModuleIdOrderByOrderIndex(moduleId);
    }

    public Map<String, String> getUploadUrl(UUID lessonId, String filename, String contentType) {
        Lesson lesson = getLesson(lessonId);
        String objectName = buildObjectKey(lesson, filename);
        String uploadUrl = minioStorageService.getPresignedUploadUrl("lms-content", objectName);
        return Map.of("uploadUrl", uploadUrl, "objectKey", objectName);
    }

    /**
     * Stores the durable object key (NOT a presigned URL) in {@code content_url}.
     * Fresh download URLs are generated on demand via {@link #getContentUrl}.
     */
    @Transactional
    public Lesson confirmUpload(UUID lessonId, String objectKey) {
        Lesson lesson = getLesson(lessonId);
        if (!objectKey.startsWith(buildObjectKey(lesson, ""))) {
            throw new BusinessLogicException("That object key does not belong to this lesson");
        }
        // Store the durable key, not an expiring presigned URL
        lesson.setContentUrl(objectKey);
        Lesson saved = lessonRepository.save(lesson);

        if (lesson.getContentType() == Lesson.ContentType.PDF) {
            requestRagIngestion(lesson, objectKey);
        }
        return saved;
    }

    /** A PDF lesson is course material, so make it searchable by the doubt pipeline. */
    private void requestRagIngestion(Lesson lesson, String objectKey) {
        UUID courseId = moduleRepository.findCourseIdByModuleId(lesson.getModuleId())
                .orElseThrow(() -> new ResourceNotFoundException("Course for lesson " + lesson.getId()));
        kafkaProducer.publishDocumentIngestionEvent(RagDocumentIngestionEvent.builder()
                .eventId(UUID.randomUUID().toString())
                .tenantId(TenantContext.getCurrentTenant())
                .occurredAt(LocalDateTime.now())
                .courseId(courseId)
                .minioKey(objectKey)
                .originalFilename(Path.of(objectKey).getFileName().toString())
                .build());
        log.info("[RAG] Ingestion requested for lesson {} key={}", lesson.getId(), objectKey);
    }

    /**
     * Generates a fresh presigned download URL for a lesson's content.
     * The URL is valid for 1 hour (configurable in MinIO).
     */
    public Map<String, String> getContentUrl(UUID lessonId) {
        Lesson lesson = getLesson(lessonId);
        if (lesson.getContentUrl() == null || lesson.getContentUrl().isBlank()) {
            return Map.of("url", "", "available", "false");
        }
        String presignedUrl = minioStorageService.getPresignedDownloadUrl("lms-content", lesson.getContentUrl());
        return Map.of("url", presignedUrl, "objectKey", lesson.getContentUrl(), "available", "true");
    }

    public Lesson getLesson(UUID lessonId) {
        return lessonRepository.findById(lessonId)
                .orElseThrow(() -> new ResourceNotFoundException("Lesson not found: " + lessonId));
    }

    @Transactional
    public void deleteLesson(UUID lessonId) {
        if (!lessonRepository.existsById(lessonId)) {
            throw new ResourceNotFoundException("Lesson not found: " + lessonId);
        }
        lessonRepository.deleteById(lessonId);
    }

    private String buildObjectKey(Lesson lesson, String filename) {
        String folder = switch (lesson.getContentType()) {
            case VIDEO -> "videos";
            case PDF -> "pdfs";
            default -> "misc";
        };
        // getFileName drops any path a client put in the name, so a key cannot escape this folder
        String safeName = filename.isEmpty() ? "" : Path.of(filename).getFileName().toString();
        return folder + "/" + lesson.getModuleId() + "/" + lesson.getId() + "/" + safeName;
    }

    public record CreateLessonRequest(
            String title,
            String contentType,
            String contentText,
            int orderIndex,
            boolean preview
    ) {}
}
