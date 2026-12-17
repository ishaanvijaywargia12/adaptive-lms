package com.socrates.ingestion.pipeline;

import com.socrates.ingestion.config.IngestionProperties;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.errors.ErrorResponseException;
import org.springframework.stereotype.Component;

import java.io.InputStream;

/** Reads uploaded course material from the MinIO content bucket. */
@Component
public class DocumentStore {

    private final MinioClient minio;
    private final String bucket;

    public DocumentStore(MinioClient minio, IngestionProperties props) {
        this.minio = minio;
        this.bucket = props.minio().bucket();
    }

    public byte[] fetch(String objectKey) throws Exception {
        try (InputStream in = minio.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build())) {
            return in.readAllBytes();
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) {
                throw new UnprocessableDocumentException("Object not found in " + bucket + ": " + objectKey, e);
            }
            throw e;
        }
    }
}
