# Build stage
FROM maven:3.9.6-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -q
COPY src ./src
RUN mvn -f pom.xml clean package -DskipTests -q

# Runtime stage (multi-arch: amd64 + arm64)
FROM eclipse-temurin:17-jre-jammy
WORKDIR /app

RUN groupadd -r ingestion && useradd -r -g ingestion ingestion
USER ingestion

COPY --from=build /app/target/socrates-ingestion-service-*.jar app.jar

EXPOSE 8081

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=5 \
    CMD wget --no-verbose --tries=1 --spider http://localhost:8081/actuator/health/readiness || exit 1

ENTRYPOINT ["java", \
    "-XX:+UseContainerSupport", \
    "-XX:MaxRAMPercentage=70.0", \
    "-jar", "app.jar"]
