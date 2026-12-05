package com.lms.module.ai.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentChunkingTest {

    private static String words(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append("word").append(i).append(' ');
        return text.toString().strip();
    }

    @Test
    void shortTextIsOneChunk() {
        assertThat(DocumentIngestionService.chunkText("hello world", 1000, 200)).containsExactly("hello world");
    }

    @Test
    void chunksRespectTheSizeLimit() {
        assertThat(DocumentIngestionService.chunkText(words(2000), 1000, 200))
                .hasSizeGreaterThan(1)
                .allSatisfy(chunk -> assertThat(chunk.length()).isLessThanOrEqualTo(1000));
    }

    @Test
    void adjacentChunksOverlapSoAFactAcrossABoundaryIsNotLost() {
        List<String> chunks = DocumentIngestionService.chunkText(words(2000), 1000, 200);
        for (int i = 1; i < chunks.size(); i++) {
            String firstWordsOfNext = chunks.get(i).substring(0, 20);
            assertThat(chunks.get(i - 1)).contains(firstWordsOfNext);
        }
    }

    @Test
    void everyWordSurvivesChunking() {
        String text = words(2000);
        List<String> chunks = DocumentIngestionService.chunkText(text, 1000, 200);
        String joined = String.join(" ", chunks);
        for (String word : List.of("word0", "word999", "word1999")) {
            assertThat(joined).contains(word);
        }
    }

    @Test
    void textWithNoSpacesStillTerminates() {
        assertThat(DocumentIngestionService.chunkText("x".repeat(5000), 1000, 200)).hasSizeGreaterThan(1);
    }

    @Test
    void overlapMustBeSmallerThanSize() {
        assertThatThrownBy(() -> DocumentIngestionService.chunkText("text", 100, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
