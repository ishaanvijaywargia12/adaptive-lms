package com.socrates.ingestion.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.minio.MinioClient;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import org.springframework.boot.autoconfigure.kafka.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

@Configuration
public class ClientConfig {

    /** Name carried in every DocumentIndexed event; the backend must embed queries with the same model. */
    public static final String EMBEDDING_MODEL_NAME = "all-minilm-l6-v2";

    /**
     * Outbound events use Boot's ObjectMapper, which writes java.time values as ISO-8601 strings,
     * and carry no Java type header: the reader decides which class to read them into.
     */
    @Bean
    public DefaultKafkaProducerFactoryCustomizer jsonValueSerializer(ObjectMapper objectMapper) {
        return factory -> {
            JsonSerializer<Object> serializer = new JsonSerializer<>(objectMapper);
            serializer.setAddTypeInfo(false);
            @SuppressWarnings({"unchecked", "rawtypes"})
            DefaultKafkaProducerFactory<Object, Object> typed = (DefaultKafkaProducerFactory) factory;
            typed.setValueSerializer(serializer);
        };
    }

    @Bean
    public EmbeddingModel embeddingModel() {
        return new AllMiniLmL6V2EmbeddingModel();
    }

    @Bean(destroyMethod = "close")
    public QdrantClient qdrantClient(IngestionProperties props) {
        IngestionProperties.Qdrant q = props.qdrant();
        QdrantGrpcClient.Builder grpc = QdrantGrpcClient.newBuilder(q.host(), q.port(), q.useTls());
        if (q.apiKey() != null && !q.apiKey().isBlank()) {
            grpc.withApiKey(q.apiKey());
        }
        return new QdrantClient(grpc.build());
    }

    @Bean
    public MinioClient minioClient(IngestionProperties props) {
        IngestionProperties.Minio m = props.minio();
        return MinioClient.builder()
                .endpoint(m.url())
                .region("us-east-1")
                .credentials(m.accessKey(), m.secretKey())
                .build();
    }
}
