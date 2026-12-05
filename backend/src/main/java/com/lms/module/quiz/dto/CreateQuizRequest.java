package com.lms.module.quiz.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

public record CreateQuizRequest(
        @NotBlank String title,
        @Min(0) @Max(100) int passingScore,
        @Min(0) int timeLimitSeconds,
        @Min(0) int maxAttempts,
        @NotEmpty @Valid List<QuestionInput> questions
) {
    public record QuestionInput(
            @NotBlank String questionText,
            String explanation,
            @NotEmpty @Valid List<OptionInput> options
    ) {}

    public record OptionInput(
            @NotBlank String optionText,
            boolean correct
    ) {}
}
