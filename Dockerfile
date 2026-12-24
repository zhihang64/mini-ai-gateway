# Stage 1: Build executable JAR
FROM docker.m.daocloud.io/library/maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

# Stage 2: Minimal JRE runtime image
FROM docker.m.daocloud.io/library/eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S gateway && adduser -S gateway -G gateway
COPY --from=builder /app/target/ai-gateway-*.jar app.jar
USER gateway
EXPOSE 9080
ENTRYPOINT ["java", "-XX:+UseZGC", "-Xms256m", "-Xmx512m", "-jar", "app.jar"]
