# Changelog

All notable changes are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/). No release has been tagged yet.

## [Unreleased]

### Added

- Maven multi-module build: Spring Boot 4.1.3 parent, Maven Wrapper 3.3.4 pinned to Maven 3.9.16
  with a SHA-256 checksum, Enforcer, Spotless (google-java-format), SpotBugs, JaCoCo, and a
  Surefire/Failsafe split.
- `product-service` with a framework-free domain core (`Money`, `Sku`, `Product`) and unit and
  ArchUnit tests.
- Helper scripts: `doctor`, `storage-status`, `bootstrap-jdk`, guarded `clean` (dry run by default).
- Lean `Jenkinsfile`, ADRs 0001-0003, dependency matrix, project status and implementation plan.
