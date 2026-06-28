# Base-image registry prefix. Empty default = public Docker Hub; a private
# deploy mirror passes --build-arg BASE=registry.example/library/ .
ARG BASE=
# katalog-manager-api — CAP Java + Spring Boot OData v4 (writer-side).
#
# Two-stage build. There's no UI stage here — the Fiori SPA lives in the
# sibling `katalog-manager-ui` repo and is served from its own
# nginx container; the console proxy fronts them together so to the
# operator they look like one app.
#
# Stage 1: maven + JDK 21, runs `cds build` + `mvn package`.
# Stage 2: distroless Java 21 runtime.
FROM ${BASE}docker.io/library/maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

# Cache-prime: copy only the pom + CDS bootstrap first so a dependency
# refresh doesn't invalidate every layer below it.
COPY pom.xml ./
COPY package.json ./
COPY package-lock.json* ./
COPY .cdsrc.json ./
RUN mvn -B dependency:go-offline -DskipTests=true || true

COPY db ./db
COPY srv ./srv
COPY src ./src

# `cds build --for java` reads srv/ + db/ and emits to
# src/main/resources/edmx + schema-postgres.sql.
RUN mvn -B clean package -DskipTests

# Stage 2: runtime.
FROM ${BASE}docker.io/library/eclipse-temurin:21-jre
WORKDIR /app

# OpenShift drops the container under a random UID that's a member of
# GID 0. Make the jar group-readable (already is from maven) and run
# as a non-root user with HOME at /app so the JVM caches don't try to
# write to /root.
RUN useradd --system --uid 1001 --gid 0 --home-dir /app --no-create-home --shell /usr/sbin/nologin appuser
COPY --chown=1001:0 --from=build /build/target/katalog-manager-api-exec.jar /app/app.jar

USER 1001
EXPOSE 8080
# MaxRAMPercentage so the heap obeys the deployment's `resources.limits`
# without us having to bake -Xmx into the image.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=80.0 -XX:+UseContainerSupport"

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
