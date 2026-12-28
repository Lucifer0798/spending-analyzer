# syntax=docker/dockerfile:1

# Builds the whole app — React client compiled and packaged inside the Spring Boot jar — so the
# result is one image serving one port. The frontend build is driven by the pom's `frontend`
# profile rather than a separate Node stage, so there is a single definition of how the client
# is built and `./mvnw -Pfrontend package` produces the same artifact outside Docker.

FROM eclipse-temurin:25-jdk AS build
WORKDIR /src

COPY client client
COPY server-springboot server-springboot

WORKDIR /src/server-springboot
# Fetch Maven itself first, retrying: Maven Central sometimes answers a busy CI runner with HTTP 429,
# which failed a whole PR's image build once. The wrapper retries by itself, but gives up within
# seconds; this waits longer. (Maven's own dependency downloads already retry 429s.) It lands in the
# cached ~/.m2, so the build below reuses it; a failing build is never retried.
RUN --mount=type=cache,target=/root/.m2 \
    for attempt in 1 2 3 4 5; do \
      ./mvnw -B -q -v > /dev/null && break; \
      if [ "$attempt" = 5 ]; then echo "Couldn't download Maven after 5 attempts." >&2; exit 1; fi; \
      echo "Maven download failed (attempt $attempt of 5); retrying in $((attempt * 15))s." >&2; \
      sleep $((attempt * 15)); \
    done
# Tests run in CI against the full matrix; re-running them here would only slow image builds.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -ntp -Pfrontend -DskipTests clean package


FROM eclipse-temurin:25-jre AS runtime

# Runs unprivileged: nothing in the app needs root, and the only writable path it wants is /data.
RUN groupadd --system app && useradd --system --gid app --home-dir /app app \
    && mkdir -p /app /data \
    && chown -R app:app /app /data

WORKDIR /app
COPY --from=build --chown=app:app /src/server-springboot/target/spending-analyzer.jar app.jar

USER app

# The SQLite file lives on a volume so the database survives `docker rm`.
ENV SPENDING_ANALYZER_DB=/data/spending-analyzer.sqlite

# An image exists to be run somewhere reachable, so it refuses to start without a password
# rather than coming up open on a network. Set APP_PASSWORD when you run it. A local
# `mvnw spring-boot:run` is unaffected and stays open by default.
ENV APP_AUTH_REQUIRED=true
VOLUME ["/data"]

EXPOSE 4000
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
