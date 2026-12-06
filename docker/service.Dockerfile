# syntax=docker/dockerfile:1
# One Dockerfile for every Spring Boot service:  --build-arg SERVICE=user-service
# Build context: repository root.

FROM eclipse-temurin:21-jdk-alpine AS build
ARG SERVICE
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY common common
COPY user-service user-service
COPY event-service event-service
COPY ticket-service ticket-service
COPY notification-service notification-service
COPY api-gateway api-gateway
# Cache mount: the local Maven repository survives between builds, so dependencies download once.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -q -pl ${SERVICE} -am package -DskipTests && \
    cp ${SERVICE}/target/${SERVICE}-*.jar /app.jar

FROM eclipse-temurin:21-jre-alpine
# Never run the app as root inside the container.
RUN addgroup -S app && adduser -S app -G app
USER app
COPY --from=build /app.jar /app/app.jar
# Container-aware heap sizing instead of a fixed -Xmx.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
