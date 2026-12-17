package com.lms.kafka.consumer;

import com.lms.kafka.event.BaseEvent;
import com.lms.module.certificate.service.CertificateService;
import com.lms.module.enrollment.repository.EnrollmentRepository;
import com.lms.module.gamification.service.GamificationService;
import com.lms.module.notification.service.NotificationService;
import com.lms.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * All LMS event consumers. {@code @KafkaListener} is the path in kafka mode and
 * {@code @EventListener} the path in sync mode ({@code lms.events.mode=sync}).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LmsEventConsumer {

    private final GamificationService gamificationService;
    private final CertificateService certificateService;
    private final NotificationService notificationService;
    private final EventIdempotencyService idempotencyService;
    private final EnrollmentRepository enrollmentRepository;

    /**
     * Runs a handler at most once per event id, inside the event's tenant.
     *
     * <p>The processed-events table lives in each tenant schema, so the idempotency check has
     * to run after the tenant is set. Checking first would query {@code public}, where the
     * table does not exist. The previous tenant is restored rather than cleared because in
     * sync mode this runs on the request thread.
     */
    private void process(String tenantId, String eventId, String topic, Runnable handler) {
        String previousTenant = TenantContext.getCurrentTenant();
        TenantContext.setCurrentTenant(tenantId);
        try {
            if (idempotencyService.isProcessed(eventId)) return;
            handler.run();
            idempotencyService.markProcessed(eventId, topic);
        } finally {
            TenantContext.restore(previousTenant);
        }
    }

    @EventListener
    @KafkaListener(topics = "lms.lesson.completed", groupId = "lms-consumer-group")
    public void onLessonCompleted(BaseEvent.LessonCompletedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.lesson.completed", () -> {
            log.info("Lesson completed: student={} lesson={}", event.studentId(), event.lessonId());
            gamificationService.award(event.studentId(), "LESSON_COMPLETE", event.lessonId(),
                    GamificationService.PTS_LESSON_COMPLETE, "LESSON_COMPLETE:" + event.eventId());
            // Update streak (separate from award — no recursion)
            gamificationService.recordStreakActivity(event.studentId());
            notificationService.send(event.studentId(), "Lesson Completed! 🎯",
                    "You completed a lesson and earned 10 points.", "LESSON_COMPLETE");
        });
    }

    @EventListener
    @KafkaListener(topics = "lms.quiz.passed", groupId = "lms-consumer-group")
    public void onQuizPassed(BaseEvent.QuizPassedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.quiz.passed", () -> {
            boolean isAce = event.score() >= 90.0;

            gamificationService.award(event.studentId(), "QUIZ_PASS", event.quizId(),
                    GamificationService.PTS_QUIZ_PASS, "QUIZ_PASS:" + event.eventId());

            // Award ace bonus separately (so QUIZ_ACE badge evaluation works)
            if (isAce) {
                gamificationService.award(event.studentId(), "QUIZ_ACE_BONUS", event.quizId(),
                        GamificationService.PTS_QUIZ_ACE_BONUS, "QUIZ_ACE:" + event.eventId());
            }

            gamificationService.recordStreakActivity(event.studentId());

            int totalPoints = GamificationService.PTS_QUIZ_PASS + (isAce ? GamificationService.PTS_QUIZ_ACE_BONUS : 0);
            String message = isAce
                    ? String.format("Quiz Ace! 🏆 Scored %.0f%% and earned %d points (including +10 ace bonus).", event.score(), totalPoints)
                    : String.format("Quiz Passed! 🎉 Scored %.0f%% and earned %d points.", event.score(), totalPoints);

            notificationService.send(event.studentId(), isAce ? "Quiz Ace! 🏆" : "Quiz Passed! 🎉", message, "QUIZ_PASSED");
        });
    }

    @EventListener
    @KafkaListener(topics = "lms.course.completed", groupId = "lms-consumer-group")
    public void onCourseCompleted(BaseEvent.CourseCompletedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.course.completed", () -> {
            gamificationService.award(event.studentId(), "COURSE_COMPLETE", event.courseId(),
                    GamificationService.PTS_COURSE_COMPLETE, "COURSE_COMPLETE:" + event.eventId());
            gamificationService.recordStreakActivity(event.studentId());
            // Generate certificate (idempotent — checks existing before creating)
            certificateService.generateCertificate(event.studentId(), event.courseId(), event.tenantId());
            notificationService.send(event.studentId(), "🎓 Course Completed!",
                    "Congratulations! Your certificate is ready.", "COURSE_COMPLETE");
        });
    }

    @EventListener
    @KafkaListener(topics = "lms.assignment.submitted", groupId = "lms-consumer-group")
    public void onAssignmentSubmitted(BaseEvent.AssignmentSubmittedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.assignment.submitted", () -> {
            // The plagiarism check runs in PlagiarismService, which listens to the same event
            log.info("Assignment submitted: submission={}", event.submissionId());
            notificationService.send(event.studentId(), "Submission Received 📝",
                    "Your assignment submission is being processed.", "ASSIGNMENT_SUBMITTED");
        });
    }

    @EventListener
    @KafkaListener(topics = "lms.assignment.graded", groupId = "lms-consumer-group")
    public void onAssignmentGraded(BaseEvent.AssignmentGradedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.assignment.graded", () -> {
            if (event.score() >= 80.0) {
                gamificationService.award(event.studentId(), "ASSIGNMENT_HIGH_SCORE", event.submissionId(),
                        GamificationService.PTS_ASSIGNMENT_HIGH, "ASSIGNMENT_HIGH:" + event.eventId());
            }
            notificationService.send(event.studentId(), "Assignment Graded ✅",
                    String.format("Your assignment has been graded: %.0f/100", event.score()),
                    "ASSIGNMENT_GRADED");
        });
    }

    @EventListener
    @KafkaListener(topics = "lms.badge.earned", groupId = "lms-consumer-group")
    public void onBadgeEarned(BaseEvent.BadgeEarnedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.badge.earned", () ->
                notificationService.send(event.studentId(), "New Badge Earned! 🏅",
                        "You earned the '" + event.badgeName() + "' badge!", "BADGE_EARNED"));
    }

    @EventListener
    @KafkaListener(topics = "lms.live.session.started", groupId = "lms-consumer-group")
    public void onLiveSessionStarted(BaseEvent.LiveSessionStartedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.live.session.started", () -> {
            log.info("Live session started: session={} course={}", event.sessionId(), event.courseId());
            for (UUID studentId : enrollmentRepository.findStudentIdsByCourseId(event.courseId())) {
                notificationService.send(studentId, "Live class started 🎥",
                        "\"" + event.title() + "\" is live now.", "LIVE_SESSION_STARTED");
            }
        });
    }

    @EventListener
    @KafkaListener(topics = "lms.enrollment.confirmed", groupId = "lms-consumer-group")
    public void onEnrollmentConfirmed(BaseEvent.EnrollmentConfirmedEvent event) {
        process(event.tenantId(), event.eventId(), "lms.enrollment.confirmed", () -> {
            gamificationService.award(event.studentId(), "ENROLLMENT", event.courseId(), 0,
                    "ENROLLMENT:" + event.eventId());
            notificationService.send(event.studentId(), "Enrollment Confirmed! 🎉",
                    "You are now enrolled in your new course.", "ENROLLMENT_CONFIRMED");
        });
    }

    /** Generic notifications published by other pipelines, e.g. a resolved RAG doubt. */
    @EventListener
    @KafkaListener(topics = "lms.notification.send", groupId = "lms-consumer-group")
    public void onNotificationSend(BaseEvent.NotificationSendEvent event) {
        process(event.tenantId(), event.eventId(), "lms.notification.send", () ->
                notificationService.send(event.userId(), event.title(), event.message(), event.type()));
    }
}
