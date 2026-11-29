# Dependency matrix

Versions listed as **resolved** were seen in an actual local build (`./mvnw dependency:list`) on
the date shown. Versions listed as **pinned, not yet used** are chosen but not yet exercised by
the build. Anything not in this table is unverified.

Verified on 2026-11-28/29, Windows 11 Pro, Temurin 21.0.13.1+2, Docker Engine 29.8.1 (Docker Desktop).

## Platform

| Component | Version | Status | Why / source |
|---|---|---|---|
| Java (Eclipse Temurin) | 21.0.13.1+2 | resolved | Java 21 LTS, supported to 2029 (adoptium.net). Boot 4.1 supports Java 17 to 27. |
| Maven | 3.9.16 via Wrapper 3.3.4 (script-only) | resolved | Newest 3.9.x GA. Distribution SHA-256 pinned in `.mvn/wrapper/maven-wrapper.properties`. Maven 3.10.x exists; 3.9 kept as the most widely tested line. |
| Spring Boot | 4.1.3 | resolved | OSS support to 2027-07 (spring.io/projects/spring-boot#support). 4.2.0 (2026-11-19) was 9 days old, and springdoc only targets 4.1.x so far. Upgrade path: 4.2.x with Spring Cloud 2026.0.x. |
| Spring Framework | 7.0.11 | resolved | Managed by Boot 4.1.3 |
| Spring Cloud | 2025.1.5 (Oakwood) | pinned, not yet used | Release notes: "compatible with Spring Boot 4.0.x and 4.1.x" (spring.io blog, 2026-11-20). Imported as a BOM for the gateway (milestone 9). |

## Libraries (managed by the Boot BOM unless noted)

| Library | Version | Status |
|---|---|---|
| Jackson (databind, `tools.jackson`) | 3.1.8 | resolved |
| Hibernate Validator | 9.1.6.Final | resolved |
| Tomcat embed | 11.0.27 | resolved |
| Micrometer | 1.17.3 | resolved |
| Logback | 1.5.38 | resolved |
| JUnit Jupiter | 6.0.3 | resolved |
| AssertJ | 3.27.7 | resolved |
| Mockito | 5.23.0 | resolved |
| ArchUnit (not in Boot BOM) | 1.5.1 | resolved |
| springdoc-openapi-starter-webmvc-api (not in Boot BOM) | 3.2.0 | resolved. Built against Boot 4.1.2. 3.2.1 targets Boot 4.2.0, so it is not used. API-docs only; no Swagger UI is bundled. |
| Jackson 2 (`com.fasterxml.jackson`, via swagger-core) | 2.21.8 | resolved. Pulled in by springdoc next to Boot's Jackson 3. The application itself uses Jackson 3. |
| Hibernate ORM | 7.4.15.Final | resolved |
| HikariCP | 7.0.2 | resolved |
| Flyway (core + database-postgresql) | 12.4.0 | resolved |
| PostgreSQL JDBC driver | 42.7.14 | resolved |
| Testcontainers (junit-jupiter, postgresql) | 2.0.5 | resolved; `org.testcontainers.postgresql.PostgreSQLContainer` |
| Spring Security (OAuth2 resource server, test) | managed by Boot 4.1.3 | resolved (order-service) |
| WireMock standalone (not in Boot BOM) | 3.13.2 | resolved (order-service tests) |
| kafka-clients / spring-kafka | 4.2.2 / 4.1.3 (managed by Boot) | kafka-clients resolved (contracts tests); spring-kafka planned for milestone 6 |
| Testcontainers Kafka | 2.0.5 | resolved; `org.testcontainers.kafka.KafkaContainer` |
| networknt json-schema-validator (not in Boot BOM) | 3.0.9 | resolved (test scope); built on Jackson 3 |
| Spring Data Redis / Lettuce | 4.1.3 / 7.5.2.RELEASE (managed by Boot) | resolved (product-service cache; api-gateway rate limiting, reactive) |
| Resilience4j (circuitbreaker, bulkhead, micrometer; via the Spring Cloud BOM) | 2.3.0 | resolved (product-service, order-service). Core modules used programmatically: no annotations, no AOP. `resilience4j-micrometer` also brings bulkhead, retry, ratelimiter and timelimiter at runtime. |

## Container images

| Image | Reference | Status |
|---|---|---|
| PostgreSQL | `postgres:18.7-alpine3.24@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71` | pulled and run (Compose and Testcontainers). 18.x chosen over the new 19.0. |
| Apache Kafka | `apache/kafka:4.2.2@sha256:1213eb3943d551e5ed1fca7a4e109001cee35770b66a02a0c37a8964efe09b69` | pulled and run (Compose and Testcontainers), KRaft single node |
| Redis | `redis:8.12.0-alpine@sha256:5af80107c1eeecb484a2269b80a26d12bfa6521787da4663bd9f19f60a163483` | pulled and run (Compose and Testcontainers). Cache and rate-limit buckets only; no persistence. Redis 8 is licensed under RSALv2, SSPLv1 or AGPLv3; it is used here unmodified as a local service. |

## Build plugins (explicitly pinned in the parent POM)

| Plugin | Version | Notes |
|---|---|---|
| maven-enforcer-plugin | 3.6.3 | Java >= 21, Maven >= 3.9, pinned plugin versions, banned deps |
| spotless-maven-plugin | 3.12.0 | google-java-format **1.36.1**. GJF 1.37.0 fails inside Spotless 3.12.0 with `InvocationTargetException`, so it is held back until a compatible Spotless release. |
| spotbugs-maven-plugin / spotbugs | 4.10.5.0 / 4.10.5 | effort Max, threshold Medium, fails the build |
| jacoco-maven-plugin | 0.8.16 | report only; no threshold until a baseline exists |
| maven-site-plugin | 3.22.0 | Pinned only to satisfy `requirePluginVersions` |
| Surefire / Failsafe | managed by Boot parent | Surefire excludes `*IT`; Failsafe runs `*IT` only with `-Pintegration` |

## Licenses

All of the above are Apache-2.0, EPL-2.0 (JUnit, JaCoCo) or LGPL-2.1 (SpotBugs, build-time only,
not distributed). The JDK is GPLv2 with the Classpath Exception. The project itself is MIT.
