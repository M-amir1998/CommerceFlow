# Jenkins CI

CommerceFlow uses Jenkins only. There are no GitHub Actions workflows in this repository.

> **Status:** the `Jenkinsfile` has **not yet been executed on a Jenkins controller**: there is
> none for this project. `scripts/ci-local.sh` runs the same gates, in the same order, with the same
> pinned scanner images. Its latest result is recorded at the end of this page. A green local
> run is evidence for the commands, not for the Jenkins wiring (agents, plugins, credentials).

## Agent requirements

| Requirement | Why |
|---|---|
| Label `commerceflow-java21-docker` | The pipeline pins its agent by label |
| JDK 21 (`JAVA_HOME` or `PATH`), `sh`, `git`, `python3` | Build, scripts, benchmark orchestrator |
| Docker daemon and Compose v2 | Testcontainers, image build, the scanner containers, Helm and kubeconform |
| Plugins: Pipeline, JUnit, Timestamper, Workspace Cleanup | `options`, `junit` and `post` blocks |
| About 8 GB RAM and 20 GB disk | Integration tests and image builds; the optional stages need more (k8s: about 5 GiB of Docker memory) |
| A persistent `~/.cache/trivy` on the agent | The vulnerability database is downloaded once, not per stage |

Do not run a Jenkins controller on the development laptop together with the full Compose stack.

## Stages

| Stage | Command | Fails the build on |
|---|---|---|
| Toolchain and dependency manifest | `./mvnw validate` (Enforcer), `dependency:list` | wrong Java or Maven, unpinned plugins, banned dependencies |
| Secret scan | Gitleaks 8.30.1 over the whole history (redacted report) | any finding |
| Format and static analysis | `./mvnw spotless:check` | unformatted code |
| Unit, contract and architecture tests, SpotBugs, package | `./mvnw verify` | a test failure, an ArchUnit violation, a SpotBugs finding (effort Max, threshold Medium) |
| SBOM | `./mvnw cyclonedx:makeAggregateBom` | (always produced; CycloneDX 1.6, `target/bom.json`) |
| Integration tests | `./mvnw -Pintegration verify -pl '!integration-tests'` | an IT failure; **UNSTABLE + BLOCKED** without Docker |
| End-to-end smoke (authenticated) | `CheckoutEndToEndIT`, `KeycloakRealmIT` | any failure (separate and serial) |
| Failure drills (opt-in) | `FailureDrillsIT` | any failure |
| Dependency scan | Trivy 0.76.2 `rootfs` over the built jars | a CRITICAL finding with a fix available (HIGH is reported) |
| Images and image scan | `docker compose build`, tag with the short SHA, Trivy `image` | a CRITICAL finding with a fix available |
| Helm lint, template and schema | `deployment/helm/validate.sh` (Helm 3.19, kubeconform 0.7, Kubernetes 1.31 schemas, defaults and all optional features) | a lint error or an invalid object |
| Load test (opt-in) | Compose stack, then `benchmarks/run_benchmarks.py --profile smoke` | a broken invariant (duplicate capture, oversell, lost stock) |
| Kubernetes smoke (opt-in) | `deployment/k8s-local/up.sh` (kind), then `down.sh` | a rollout or demo failure |
| Docs drift (opt-in) | regenerate the Grafana dashboards, `git diff --exit-code` | generated JSON differs from the committed one |

Archived: JUnit XML, JaCoCo XML, SpotBugs XML, the SBOM, the dependency list, scanner reports,
rendered Helm manifests, drill and benchmark summaries.

## Parameters

| Parameter | Default | Meaning |
|---|---|---|
| `RUN_INTEGRATION` | true | Testcontainers ITs and the end-to-end smoke |
| `RUN_FAILURE_DRILLS` | false | Process kills and container freezes (about 6 minutes) |
| `RUN_LOAD_TESTS` | false | Start the Compose stack and run the k6 smoke profile |
| `RUN_K8S` | false | kind cluster plus chart plus demo |
| `RENDER_DOCS` | false | Check generated dashboards for drift |

## Policy

- `disableConcurrentBuilds()`, a 120-minute timeout, and a bounded build and artifact history.
  Workspace cleanup is scoped to the build. Docker images and the Trivy cache are kept.
- No credentials are needed by the default stages. Any future one is bound with
  `withCredentials`, which masks it in logs. The scanners print redacted reports.
- A stage that cannot run marks the build UNSTABLE with a reason in the description. It never
  passes silently.
- Accepted vulnerabilities are listed in `.trivyignore`, each with a reason and a review date.
  Checks are never disabled to make the build green.
- No registry push and no deployment: no target is configured, and none is assumed. Images are
  tagged with the short SHA locally only.

## Pinned tools

| Tool | Image |
|---|---|
| Gitleaks 8.30.1 | `ghcr.io/gitleaks/gitleaks@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f` |
| Trivy 0.76.2 | `aquasec/trivy@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb` |
| Helm 3.19.0 | `alpine/helm@sha256:aef9b56f64e866207d9591d0abd8f6d767b36aadd12edf68f8a719716d9d29c9` |
| kubeconform 0.7.0 | `ghcr.io/yannh/kubeconform@sha256:85dbef6b4b312b99133decc9c6fc9495e9fc5f92293d4ff3b7e1b30f5611823c` |
| k6 2.4.0 | `grafana/k6@sha256:d41bb79cd8de5a7ad619b53570e3712633e8bff0937010a5c6c57a4747e7a276` |
| CycloneDX Maven plugin | 2.9.3 (pinned in the parent POM) |

## Running the same gates locally

```bash
scripts/ci-local.sh           # every default gate
scripts/ci-local.sh --quick   # no Docker-heavy gates
```

## Latest local run

2026-11-29, `scripts/ci-local.sh` on the development laptop (Windows 11, Git Bash, Docker Desktop
29.8.1), all 16 gates **PASS**:

| Gate | Time |
|---|---|
| Toolchain and dependency manifest | 12 s |
| Secret scan (whole history, 22 commits at the time) | 24 s, 0 findings |
| Format | 4 s |
| Unit, contract and architecture tests, SpotBugs, package | 104 s |
| SBOM (CycloneDX 1.6, 236 components) | 16 s |
| Integration tests (all modules except the end-to-end one) | 527 s |
| End-to-end smoke (authenticated) | 206 s |
| Dependency scan (jars) | 152 s, including the first vulnerability database download |
| Images | 61 s |
| Image scan, six images | 9 to 13 s each |
| Helm lint, template and schema | 9 s |

Triage: the scans failed nothing (no CRITICAL), but reported **three HIGH findings with fixes**
in transitive dependencies of `kafka-clients`, in the four Kafka-using services: lz4-java 1.11.2
(CVE-2026-106451) and snappy-java 1.1.10.7 (CVE-2026-93451, CVE-2026-108106). They were fixed, not
accepted: the parent POM pins lz4-java 1.11.4 and snappy-java 1.1.10.12. A rescan of the jars and
all six rebuilt images then reported **0 HIGH or CRITICAL findings, including unfixed ones**.
`.trivyignore` stays empty.

### Rerun after the pins (same day)

The pins change every Kafka-using jar, so the gates ran again. Toolchain, secret scan, format,
unit (with SpotBugs), SBOM and integration: **PASS**. The end-to-end smoke **failed once**: the
laptop was under heavy memory pressure (about 2 GB free, the unit gate took 1,185 s instead of
104 s), and a service missed the 120 s readiness window. That run also showed a harness bug: when
startup failed, the already-launched service JVMs were never stopped. Fixed in `Platform`
(stop everything on a failed start). The readiness window is now 180 s. Rerun on a quieter
machine: `CheckoutEndToEndIT` 9/9 and `KeycloakRealmIT` 3/3, **PASS** (626 s including the
build). Jar and image scans of the rebuilt artifacts: 0 HIGH or CRITICAL. Helm validation: PASS.

### Release gate (v0.1.0)

`./mvnw clean verify -Pintegration` failed twice in the end-to-end module on the same laptop:
all six service JVMs, started together, froze early in startup (memory starvation, about 2.4 GB
available) while each one alone starts in seconds. The harness now starts services one at a
time, each ready before the next. The gate then passed in one run on the tagged tree: 481
tests. Details in PROJECT_STATUS.md, "Release gate".
