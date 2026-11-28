# Jenkins CI

CommerceFlow uses Jenkins only. There are no GitHub Actions workflows in this repository.

> **Status:** the `Jenkinsfile` has **not yet been executed on a Jenkins controller.** The same
> commands have been run locally. See `PROJECT_STATUS.md` for actual results.

## Agent requirements

| Requirement | Why |
|---|---|
| Label `commerceflow-java21` | The pipeline pins its agent by label |
| JDK 21 on `PATH` (or `JAVA_HOME`) | Enforcer requires Java >= 21 |
| `sh` (Linux agent) | Stages use `sh` steps |
| Docker daemon (optional) | Testcontainers integration tests; without it, that stage is marked UNSTABLE and NOT RUN |
| Plugins: Pipeline, JUnit, Timestamper, Workspace Cleanup | Used by the `options`/`post` blocks |
| About 4 GB RAM free | Maven is capped at 1 GB heap (`.mvn/jvm.config`); integration tests run serially |

Do not run a Jenkins controller on the development laptop at the same time as the full Docker
Compose demo.

## Stages

| Stage | Command | Fails the build on |
|---|---|---|
| Toolchain | `java -version`, `./mvnw --version` | missing JDK or wrapper |
| Enforcer | `./mvnw validate` | wrong Java/Maven, unpinned plugins, banned dependencies |
| Format and static analysis | `./mvnw spotless:check` | unformatted code |
| Unit, architecture tests and SpotBugs | `./mvnw verify` | test failure, ArchUnit violation, SpotBugs finding |
| Integration tests | `./mvnw -Pintegration verify` | IT failure; **UNSTABLE + NOT RUN** without Docker |
| Not yet implemented | (none) | marks UNSTABLE if an unimplemented optional stage is requested |

Planned additions (milestone 15): contract tests, authenticated end-to-end smoke, dependency and
container scans, SBOM, image build, Helm lint/template.

## Parameters

| Parameter | Default | Meaning |
|---|---|---|
| `RUN_INTEGRATION` | true | Run Testcontainers ITs if Docker is available |
| `RUN_LOAD_TESTS` | false | k6 studies (not implemented) |
| `RUN_FAILURE_DRILLS` | false | Fault-injection drills (not implemented) |
| `RUN_K8S` | false | Helm checks (not implemented) |
| `RENDER_DOCS` | false | Visual asset generation (not implemented) |

## Policy

- `disableConcurrentBuilds()`, a 60-minute timeout and a bounded build history.
- Credentials are only ever used through `withCredentials` bindings, which mask them. None are
  needed yet.
- A skipped stage is reported in the build description, never as a pass.
- No deployment or registry publishing from this pipeline without an explicitly configured
  target and credentials.

## Running the same checks locally

```bash
./mvnw -B -ntp validate
./mvnw -B -ntp spotless:check
./mvnw -B -ntp verify
./mvnw -B -ntp -Pintegration verify   # requires Docker
```
