# syntax=docker/dockerfile:1
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /workspace

COPY gateway/pom.xml pom.xml
COPY gateway/src src/
COPY gateway/.mvn .mvn/
COPY gateway/mvnw mvnw

RUN chmod +x mvnw && ./mvnw --no-transfer-progress -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN addgroup -S illg && adduser -S illg -G illg
USER illg

COPY --from=build /workspace/target/*.jar app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-XX:+UseZGC", "-XX:+ZGenerational", "-jar", "app.jar"]
