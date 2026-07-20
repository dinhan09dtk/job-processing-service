# syntax=docker/dockerfile:1

FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /build

# Dependencies resolve in their own layer, so editing source does not re-download the world.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN ./mvnw -B -q dependency:go-offline

COPY src/ src/
# Tests need a Docker daemon (Testcontainers) that is not available inside a build; ./mvnw verify
# covers them outside the image.
RUN ./mvnw -B -q clean package -DskipTests


FROM eclipse-temurin:21-jre-alpine AS runtime
RUN addgroup -S app && adduser -S -G app app
WORKDIR /app

COPY --from=build /build/target/job-service-*.jar app.jar

USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
