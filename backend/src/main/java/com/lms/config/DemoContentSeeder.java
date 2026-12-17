package com.lms.config;

import com.lms.module.course.entity.Course;
import com.lms.module.course.repository.CourseRepository;
import com.lms.module.gamification.entity.Badge;
import com.lms.module.gamification.repository.BadgeRepository;
import com.lms.module.lesson.entity.Lesson;
import com.lms.module.lesson.repository.LessonRepository;
import com.lms.module.module.entity.CourseModule;
import com.lms.module.module.repository.CourseModuleRepository;
import com.lms.module.quiz.dto.CreateQuizRequest;
import com.lms.module.quiz.dto.CreateQuizRequest.OptionInput;
import com.lms.module.quiz.dto.CreateQuizRequest.QuestionInput;
import com.lms.module.quiz.service.QuizService;
import com.lms.module.user.repository.UserRepository;
import com.lms.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Seeds the badge catalogue and one published course, so a fresh install has something
 * to enroll in and quiz on. Idempotent: skipped once the tenant has any badges.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DemoContentSeeder {

    private static final String SAMPLE_TEXT = """
            Object-oriented programming organises code around objects that combine data and behaviour.

            Its four pillars are encapsulation, inheritance, polymorphism and abstraction.
            """;

    private final TransactionTemplate transactionTemplate;
    private final BadgeRepository badgeRepository;
    private final CourseRepository courseRepository;
    private final CourseModuleRepository moduleRepository;
    private final LessonRepository lessonRepository;
    private final UserRepository userRepository;
    private final QuizService quizService;

    public void seed(String schemaName, String instructorEmail) {
        TenantContext.setCurrentTenant(schemaName);
        try {
            transactionTemplate.executeWithoutResult(status -> {
                if (badgeRepository.count() > 0) return;
                seedBadges();
                seedCourse(userRepository.findByEmail(instructorEmail).orElseThrow().getId());
                log.info("[SEEDER] Seeded badges and demo course in {}", schemaName);
            });
        } finally {
            TenantContext.clear();
        }
    }

    private void seedBadges() {
        badgeRepository.saveAll(List.of(
                badge("First Steps", "Enrolled in your first course", "FIRST_ENROLLMENT"),
                badge("Quiz Ace", "Scored 90% or more on a quiz", "QUIZ_ACE"),
                badge("Week Warrior", "Kept a 7-day streak", "STREAK_7"),
                badge("Graduate", "Completed a course", "COURSE_COMPLETE")));
    }

    private Badge badge(String name, String description, String criteriaType) {
        return Badge.builder().name(name).description(description).criteriaType(criteriaType).build();
    }

    private void seedCourse(UUID instructorId) {
        Course course = courseRepository.save(Course.builder()
                .title("Object-Oriented Programming Fundamentals")
                .description("The four pillars of OOP. Upload notes as a PDF lesson to try AI doubt resolution.")
                .instructorId(instructorId)
                .difficulty(Course.Difficulty.BEGINNER)
                .price(BigDecimal.ZERO)
                .status(Course.CourseStatus.PUBLISHED)
                .tags(new String[]{"java", "oop"})
                .build());

        CourseModule module = moduleRepository.save(CourseModule.builder()
                .courseId(course.getId()).title("Core Concepts").orderIndex(0).published(true).build());

        lessonRepository.save(Lesson.builder()
                .moduleId(module.getId()).title("What is OOP?")
                .contentType(Lesson.ContentType.TEXT).contentText(SAMPLE_TEXT)
                .orderIndex(0).preview(true).build());

        Lesson quizLesson = lessonRepository.save(Lesson.builder()
                .moduleId(module.getId()).title("OOP Basics Quiz")
                .contentType(Lesson.ContentType.QUIZ).orderIndex(1).build());

        quizService.createQuiz(quizLesson.getId(), new CreateQuizRequest(
                "OOP Basics Quiz", 70, 0, 0, List.of(
                new QuestionInput("Which pillar hides an object's internal state behind methods?",
                        "Encapsulation restricts direct access to an object's data.",
                        options("Encapsulation", "Inheritance", "Polymorphism", "Compilation")),
                new QuestionInput("Which keyword makes a Java class inherit from another?",
                        "A subclass names its parent with extends.",
                        options("extends", "implements", "inherits", "super")),
                new QuestionInput("What lets one method call behave differently by object type?",
                        "Polymorphism dispatches on the object's runtime type.",
                        options("Polymorphism", "Encapsulation", "Abstraction", "Recursion")))));
    }

    /** The first option is the correct one. */
    private List<OptionInput> options(String correct, String... wrong) {
        List<OptionInput> options = new java.util.ArrayList<>();
        options.add(new OptionInput(correct, true));
        for (String option : wrong) options.add(new OptionInput(option, false));
        return options;
    }
}
