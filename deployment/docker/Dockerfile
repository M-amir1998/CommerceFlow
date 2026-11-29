# One image recipe for every CommerceFlow Spring Boot service.
#
# The jar is built on the host first (./mvnw package, or scripts/build-images.*), so the image
# build needs no Maven, no network and no credentials. The multi-stage build only splits the
# Spring Boot jar into layers. Dependencies change rarely and the application layer often, so a
# rebuild after a code change reuses the large dependency layer.
#
#   docker build -f deployment/docker/Dockerfile --build-arg SERVICE=product-service \
#     -t commerceflow/product-service:local .
#
# Base: Eclipse Temurin 21.0.13.1+2 JRE on Alpine 3.24 (same JDK build as the local toolchain).
# Digest verified 2026-11-29.
ARG BASE=eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70

FROM ${BASE} AS layers
ARG SERVICE
WORKDIR /build
COPY services/${SERVICE}/target/${SERVICE}-*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM ${BASE}
ARG SERVICE
LABEL org.opencontainers.image.title="commerceflow-${SERVICE}" \
      org.opencontainers.image.source="https://github.com/M-amir1998/CommerceFlow" \
      org.opencontainers.image.licenses="MIT"

# Unprivileged, fixed uid/gid, no login shell, no home directory contents.
RUN addgroup -S -g 10001 app && adduser -S -D -H -u 10001 -G app -s /sbin/nologin app
WORKDIR /app
COPY --from=layers --chown=10001:10001 /build/extracted/dependencies/ ./
COPY --from=layers --chown=10001:10001 /build/extracted/spring-boot-loader/ ./
COPY --from=layers --chown=10001:10001 /build/extracted/snapshot-dependencies/ ./
COPY --from=layers --chown=10001:10001 /build/extracted/application/ ./
USER 10001:10001

# Container-aware JVM: the heap is a share of the cgroup memory limit, leaving headroom for
# metaspace, thread stacks, direct buffers and the code cache. A JVM that runs out of memory
# exits, so the orchestrator restarts it instead of leaving it half-alive.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -Xss512k" \
    SERVER_ADDRESS=0.0.0.0

ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
