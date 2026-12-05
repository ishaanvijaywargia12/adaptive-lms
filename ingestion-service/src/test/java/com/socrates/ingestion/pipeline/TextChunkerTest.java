package com.socrates.ingestion.pipeline;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Moved from the backend with the chunker. */
class TextChunkerTest {

    private static String words(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append("word").append(i).append(' ');
        return text.toString().strip();
    }

    @Test
    void shortTextIsOneChunk() {
        assertThat(TextChunker.chunk("hello world", 1000, 200)).containsExactly("hello world");
    }

    @Test
    void chunksRespectTheSizeLimit() {
        assertThat(TextChunker.chunk(words(2000), 1000, 200))
                .hasSizeGreaterThan(1)
                .allSatisfy(chunk -> assertThat(chunk.length()).isLessThanOrEqualTo(1000));
    }

    @Test
    void adjacentChunksOverlapSoAFactAcrossABoundaryIsNotLost() {
        List<String> chunks = TextChunker.chunk(words(2000), 1000, 200);
        for (int i = 1; i < chunks.size(); i++) {
            String firstWordsOfNext = chunks.get(i).substring(0, 20);
            assertThat(chunks.get(i - 1)).contains(firstWordsOfNext);
        }
    }

    @Test
    void everyWordSurvivesChunking() {
        String joined = String.join(" ", TextChunker.chunk(words(2000), 1000, 200));
        for (String word : List.of("word0", "word999", "word1999")) {
            assertThat(joined).contains(word);
        }
    }

    @Test
    void textWithNoSpacesStillTerminates() {
        assertThat(TextChunker.chunk("x".repeat(5000), 1000, 200)).hasSizeGreaterThan(1);
    }

    @Test
    void neverReturnsABlankChunkSoIndexesAreContiguous() {
        assertThat(TextChunker.chunk("a   \n\n   " + " ".repeat(3000) + " b", 100, 20)).allSatisfy(c -> assertThat(c).isNotBlank());
    }

    @Test
    void overlapMustBeSmallerThanSize() {
        assertThatThrownBy(() -> TextChunker.chunk("text", 100, 100)).isInstanceOf(IllegalArgumentException.class);
    }
}
