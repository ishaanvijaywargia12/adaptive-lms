package com.lms.config;

import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * MinIO (S3-compatible) client configuration.
 *
 * <p>When {@code minio.url=disabled} (set in the demo profile when no object
 * storage is configured), a client pointed at localhost is returned instead of null,
 * so calls fail at use and callers can fall back (e.g. base64 certificates in demo mode).
 */
@Configuration
@Slf4j
public class MinioConfig {

    /** Region is fixed so presigning never needs a network call to look it up. */
    private static final String REGION = "us-east-1";

    @Value("${minio.url:disabled}")
    private String minioUrl;

    /** Host the browser uses. Inside Docker {@code minio.url} is a name only containers can resolve. */
    @Value("${minio.public-url:${minio.url:disabled}}")
    private String minioPublicUrl;

    @Value("${minio.access-key:disabled}")
    private String accessKey;

    @Value("${minio.secret-key:disabled}")
    private String secretKey;

    @Bean
    @Primary
    public MinioClient minioClient() {
        if ("disabled".equalsIgnoreCase(minioUrl)) {
            log.warn("[MINIO] minio.url=disabled — object storage is not configured. " +
                     "File uploads will fall back to base64 in-DB storage.");
            return client("http://localhost:9000");
        }
        log.info("[MINIO] Connecting to {}", minioUrl);
        return client(minioUrl);
    }

    /**
     * Signs URLs handed to browsers. A presigned signature covers the host, so it has to be
     * signed for the public host. This client only signs and never connects.
     */
    @Bean
    public MinioClient minioPresignClient() {
        return client("disabled".equalsIgnoreCase(minioPublicUrl) ? "http://localhost:9000" : minioPublicUrl);
    }

    private MinioClient client(String endpoint) {
        return MinioClient.builder()
                .endpoint(endpoint)
                .region(REGION)
                .credentials(accessKey, secretKey)
                .build();
    }
}
