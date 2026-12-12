# syntax=docker/dockerfile:1
#
# Kidsnote Auto-Backup Service - lightweight multi-stage build.
# Target: 1GB RAM VM (SPEC.md section 2). Both stages are published for
# ARM64 and AMD64, so the same Dockerfile works on ARM cloud VMs and x86 hosts.

# ---------- Frontend build stage: Node 22 (BUILD-TIME ONLY) ----------
# The React SPA is built here and only its static output (dist/) crosses into
# the Maven stage. The final runtime image never contains Node.js (AGENTS.md
# 1.3 / SPEC.md section 2 lightweight rule).
# glibc (bookworm-slim), NOT alpine/musl: package-lock.json was generated on
# glibc, and the native binaries of @tailwindcss/oxide / @rolldown/binding are
# glibc-linked — on musl `npm ci && npm run build` would fail to load them.
FROM node:22-bookworm-slim AS frontend-build
WORKDIR /frontend
# Install dependencies first so the (small) source layer is the only thing
# that changes on code edits. package-lock.json is required for `npm ci`.
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

# ---------- Build stage: JDK 25 + Maven ----------
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /build
# Resolve dependencies first so the (small) source layer is the only thing
# that changes on code edits.
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline
COPY src ./src
# SPA build output: pom.xml <resources> maps frontend/dist -> classpath:/static,
# so `mvn package` bundles the SPA into app.jar as static resources.
COPY --from=frontend-build /frontend/dist ./frontend/dist
RUN mvn -B -ntp package -DskipTests

# ---------- Runtime stage: lightweight JRE 25 ----------
FROM eclipse-temurin:25-jre-noble

# SPEC.md section 2: 1GB RAM VM -> small heap + SerialGC (no G1 overhead).
# MaxMetaspaceSize caps the non-heap area so the container keeps headroom
# under the compose mem_limit (640m) for code cache, threads, SQLite mmap.
ENV JAVA_OPTS="-Xms64m -Xmx384m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC"

# Dedicated non-root user with a FIXED uid/gid 10001:10001. The noble base
# image already ships its own `ubuntu` user at 1000:1000, so we deliberately
# do not reuse that id — a fixed 10001 makes the build deterministic and free
# of any collision with base-image users. Which uid/gid the container PROCESS
# runs as is chosen at runtime (docker-compose `user:`); the jar is copied
# world-readable (0444) and /app is 0755 so ANY non-root user can read it.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid 10001 \
       --home-dir /app --shell /usr/sbin/nologin app \
    && mkdir -p /app/data /app/staging /app/outbox \
    && chown -R app:app /app \
    && chmod 0755 /app /app/data /app/staging /app/outbox

WORKDIR /app
# finalName=app in pom.xml makes this a single deterministic path (no wildcard).
# --chmod=0444: world-readable, so the container can run as any non-root
# user: UID:GID (e.g. the host user via compose `user:`) and still read the jar.
COPY --from=build --chown=app:app --chmod=0444 /build/target/app.jar /app/app.jar
# Healthcheck probe script (see the MEMORY NOTE inside it): pure-bash /dev/tcp
# HTTP probe, ~2MB peak RSS — no curl install, no second JVM on the 1GB VM.
# --chmod=0555: world-executable for any runtime uid/gid.
COPY --chmod=0555 docker/healthcheck.sh /app/healthcheck.sh

USER app
EXPOSE 8080

# Exec form (no shell), so no shell/compose $ interpolation is involved.
HEALTHCHECK --interval=30s --timeout=5s --retries=3 --start-period=30s \
    CMD ["/app/healthcheck.sh"]

# $JAVA_OPTS is intentionally word-split so operators can override the heap
# flags via `docker run -e JAVA_OPTS=...`; exec replaces sh so java becomes
# PID 1 and receives SIGTERM directly.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
