package com.socrates.ingestion.pipeline;

import java.util.ArrayList;
import java.util.List;

/** Sliding-window chunker, moved unchanged from the backend so existing indexes stay comparable. */
public final class TextChunker {

    private TextChunker() {}

    /**
     * Each chunk is at most {@code size} characters, overlaps the previous one by {@code overlap},
     * and ends on a space where possible so words stay whole. Never returns a blank chunk, so
     * chunk indexes are contiguous from 0.
     */
    public static List<String> chunk(String text, int size, int overlap) {
        if (overlap >= size) {
            throw new IllegalArgumentException("chunk-overlap must be smaller than chunk-size");
        }
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + size, text.length());
            if (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
                int lastSpace = text.lastIndexOf(' ', end);
                if (lastSpace > start) end = lastSpace;
            }
            String chunk = text.substring(start, end).strip();
            if (!chunk.isEmpty()) chunks.add(chunk);
            if (end == text.length()) break;
            // Always advance, even if a short word-boundary chunk is smaller than the overlap
            start = Math.max(end - overlap, start + 1);
        }
        return chunks;
    }
}
