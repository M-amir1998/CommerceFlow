# ADR 0013: Jenkins-only CI, with a script that runs the same gates locally

- Status: accepted
- Date: 2026-11-29

## Context

The project requirement is Jenkins as the only CI system: no GitHub Actions workflows. No Jenkins
controller is available to this project, and running one on the development laptop alongside the
stack would compete for the same memory. Without an executed pipeline, a `Jenkinsfile` is only a
claim, and a green badge would be invented.

## Decision

- One declarative `Jenkinsfile`. It covers the toolchain and Enforcer, a Gitleaks secret scan,
  formatting, unit, contract and architecture tests with SpotBugs, a CycloneDX SBOM, integration
  tests, a separate authenticated end-to-end stage, Trivy dependency and image scans, and Helm
  lint plus schema checks. Failure drills, load tests, the kind deployment and docs drift are
  opt-in parameters.
- Every scanner and validator is a **pinned container image** (tag and digest), so the gates do
  not depend on what is installed on an agent, and a local run uses the same versions.
- A stage that cannot run marks the build UNSTABLE with a reason. It never passes silently.
- `scripts/ci-local.sh` runs the same default gates locally, in the same order, and its latest
  result is recorded in docs/ci/jenkins.md.
- No badges for CI that has not run. No registry push or deployment without an explicit target.

## Consequences

- The commands of the pipeline are exercised regularly. The Jenkins wiring (agent labels,
  plugins, credentials, workspace handling) is not, and is reported as not executed until a
  controller runs it.
- Scanner databases (Trivy) are downloaded at run time and cached on the agent, so results can
  change from day to day as advisories are published. Accepted findings need a reason and a
  review date in `.trivyignore`.
