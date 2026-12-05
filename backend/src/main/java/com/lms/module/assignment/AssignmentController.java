package com.lms.module.assignment;

import com.lms.module.assignment.entity.Assignment;

import com.lms.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;
import com.lms.security.CurrentUserService;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
@Tag(name = "Assignments", description = "Assignment submission and grading")
public class AssignmentController {

    private final CurrentUserService currentUserService;

    private final AssignmentService assignmentService;

    public record CreateAssignmentRequest(String title, String description, java.time.LocalDateTime dueDate) {}

    @PostMapping("/lessons/{lessonId}/assignments")
    @PreAuthorize("hasRole('INSTRUCTOR') or hasRole('ADMIN')")
    @Operation(summary = "Create an assignment on a lesson")
    public ResponseEntity<ApiResponse<Assignment>> create(
            @PathVariable UUID lessonId,
            @RequestBody CreateAssignmentRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Assignment created", assignmentService.create(lessonId, request)));
    }

    @GetMapping("/lessons/{lessonId}/assignments")
    @Operation(summary = "List a lesson's assignments")
    public ResponseEntity<ApiResponse<java.util.List<Assignment>>> listForLesson(@PathVariable UUID lessonId) {
        return ResponseEntity.ok(ApiResponse.success(assignmentService.listForLesson(lessonId)));
    }

    @PostMapping("/assignments/{id}/submit")
    @PreAuthorize("hasRole('STUDENT')")
    @Operation(summary = "Submit an assignment")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submit(
            @PathVariable UUID id,
            @RequestBody SubmitAssignmentRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        UUID studentId = currentUserService.resolveOrProvision(jwt).getId();
        return ResponseEntity.ok(ApiResponse.success("Submitted", assignmentService.submit(id, studentId, request)));
    }

    @GetMapping("/assignments/{id}/submissions")
    @PreAuthorize("hasRole('INSTRUCTOR') or hasRole('ADMIN')")
    @Operation(summary = "List all submissions for an assignment")
    public ResponseEntity<ApiResponse<Page<Map<String, Object>>>> listSubmissions(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(ApiResponse.success(assignmentService.listSubmissions(id, PageRequest.of(page, size))));
    }

    @PutMapping("/submissions/{id}/grade")
    @PreAuthorize("hasRole('INSTRUCTOR') or hasRole('ADMIN')")
    @Operation(summary = "Grade a submission")
    public ResponseEntity<ApiResponse<Map<String, Object>>> grade(
            @PathVariable UUID id,
            @RequestBody GradeRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        UUID instructorId = currentUserService.resolveOrProvision(jwt).getId();
        return ResponseEntity.ok(ApiResponse.success("Graded", assignmentService.grade(id, request, instructorId)));
    }

    @GetMapping("/submissions/{id}/plagiarism-report")
    @PreAuthorize("hasRole('INSTRUCTOR') or hasRole('ADMIN')")
    @Operation(summary = "Get plagiarism report for a submission")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getPlagiarismReport(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success(assignmentService.getPlagiarismReport(id)));
    }

    @GetMapping("/my/submissions")
    @PreAuthorize("hasRole('STUDENT')")
    @Operation(summary = "Get student's own submissions")
    public ResponseEntity<ApiResponse<Page<Map<String, Object>>>> mySubmissions(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        UUID studentId = currentUserService.resolveOrProvision(jwt).getId();
        return ResponseEntity.ok(ApiResponse.success(assignmentService.getStudentSubmissions(studentId, PageRequest.of(page, size))));
    }

    public record SubmitAssignmentRequest(String textContent, String fileObjectKey) {}
    public record GradeRequest(Double score, String feedback) {}
}
