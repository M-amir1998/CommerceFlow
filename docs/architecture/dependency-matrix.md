# Dependency matrix

Versions listed as **resolved** were seen in an actual local build (`./mvnw dependency:list`) on
the date shown. Versions listed as **pinned, not yet used** are chosen but not yet exercised by
the build. Anything not in this table is unverified.

Verified on 2026-11-28, Windows 11 Pro, Temurin 21.0.13.1+2.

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
| springdoc-openapi (not in Boot BOM) | 3.2.x (built against Boot 4.1.2) | planned for milestone 2; verify on first use |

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
