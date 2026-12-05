package com.socrates.ingestion.pipeline;

/**
 * The document itself is the problem (missing object, unreadable or empty PDF), so retrying
 * cannot help. The Kafka error handler skips the backoff for this type and dead-letters at once.
 */
public class UnprocessableDocumentException extends RuntimeException {
    public UnprocessableDocumentException(String message) {
        super(message);
    }

    public UnprocessableDocumentException(String message, Throwable cause) {
        super(message, cause);
    }
}
