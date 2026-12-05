package com.socrates.ingestion.messaging;

/** A producer sent a schema version this build does not understand. Not retryable. */
public class UnsupportedSchemaVersionException extends RuntimeException {
    public UnsupportedSchemaVersionException(int version) {
        super("Unsupported schemaVersion " + version);
    }
}
