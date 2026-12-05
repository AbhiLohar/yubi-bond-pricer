# Stage 1: Build, run full unit/edge/property test suite, and package fat JAR
FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build

COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline

COPY src ./src
RUN mvn -B -ntp clean package

# Stage 2: Minimal JRE 21 Alpine runtime image
FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

RUN addgroup -S yubi && adduser -S yubi -G yubi
COPY --from=builder /build/target/yubi-bond-pricer.jar /app/yubi-bond-pricer.jar
RUN chown -R yubi:yubi /app

USER yubi
ENTRYPOINT ["java", "-XX:+UseG1GC", "-Xms256m", "-Xmx1024m", "-jar", "/app/yubi-bond-pricer.jar"]
