package com.socrates.ingestion.pipeline;

import org.apache.tika.Tika;
import org.apache.tika.exception.TikaException;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;

@Component
public class TextExtractor {

    private final Tika tika = new Tika();

    public TextExtractor() {
        // Tika truncates at 100,000 characters by default, about the first 40 pages of a PDF
        tika.setMaxStringLength(-1);
    }

    public String extract(byte[] document) throws IOException {
        try {
            String text = tika.parseToString(new ByteArrayInputStream(document));
            if (text == null || text.isBlank()) {
                throw new UnprocessableDocumentException("Document produced empty text content");
            }
            return text;
        } catch (TikaException e) {
            throw new UnprocessableDocumentException("Could not parse document: " + e.getMessage(), e);
        }
    }
}
