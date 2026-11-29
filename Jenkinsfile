// CommerceFlow CI pipeline (Jenkins only; this repository has no GitHub Actions workflows).
// See docs/ci/jenkins.md for agent requirements, parameters and the stage-by-stage contract.
//
// Rules: a stage that cannot run reports itself as BLOCKED or NOT RUN in the build description
// and marks the build UNSTABLE; it never passes silently. Nothing is pushed or deployed: there is
// no registry or cluster target configured, and none is assumed.
//
// Not yet executed on a real Jenkins controller. scripts/ci-local.sh runs the same gates locally;
// docs/ci/jenkins.md records its latest result.
pipeline {
  agent { label 'commerceflow-java21-docker' }

  options {
    disableConcurrentBuilds()
    timeout(time: 120, unit: 'MINUTES')
    buildDiscarder(logRotator(numToKeepStr: '20', artifactNumToKeepStr: '5'))
    timestamps()
    skipDefaultCheckout(false)
  }

  parameters {
    booleanParam(name: 'RUN_INTEGRATION', defaultValue: true, description: 'Testcontainers integration tests and the end-to-end smoke (Docker required)')
    booleanParam(name: 'RUN_FAILURE_DRILLS', defaultValue: false, description: 'FailureDrillsIT: kills and restarts services, freezes Kafka and PostgreSQL (about 6 min)')
    booleanParam(name: 'RUN_LOAD_TESTS', defaultValue: false, description: 'k6 smoke profile against the Compose stack (starts and stops it)')
    booleanParam(name: 'RUN_K8S', defaultValue: false, description: 'kind cluster smoke deployment (about 5 GiB of Docker memory)')
    booleanParam(name: 'RENDER_DOCS', defaultValue: false, description: 'Regenerate the Grafana dashboards from their generator and fail on drift')
  }

  environment {
    MAVEN_ARGS = '-B -ntp'
    // Pinned scanner images (digests recorded in docs/ci/jenkins.md).
    GITLEAKS_IMAGE = 'ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f'
    TRIVY_IMAGE = 'aquasec/trivy:0.76.2@sha256:8f6bb947dbc528902e11f2f5be52f7b519f6a39d5d148f41166f2040499768fb'
    // Trivy's vulnerability database is cached between builds on the agent, not per stage.
    TRIVY_CACHE = "${env.HOME}/.cache/trivy"
  }

  stages {
    stage('Toolchain and dependency manifest') {
      steps {
        sh 'java -version && ./mvnw --version && git rev-parse HEAD'
        sh 'docker version --format "docker {{.Server.Version}}" || echo "docker: not available"'
        // Enforcer (Java/Maven versions, pinned plugins, banned dependencies) runs in validate.
        sh './mvnw $MAVEN_ARGS validate'
        sh './mvnw $MAVEN_ARGS -q dependency:list -DoutputFile=target/dependencies.txt -DappendOutput=false'
      }
    }

    stage('Secret scan') {
      steps {
        // Whole history; findings fail the build. Reports are redacted.
        sh 'mkdir -p target/security && docker run --rm -v "$PWD:/repo:ro" -v "$PWD/target/security:/out" $GITLEAKS_IMAGE git /repo --redact --no-banner --report-format json --report-path /out/gitleaks.json'
      }
    }

    stage('Format and static analysis') {
      steps {
        sh './mvnw $MAVEN_ARGS spotless:check'
      }
    }

    stage('Unit, contract and architecture tests, SpotBugs, package') {
      steps {
        // verify: compile, unit + contract + ArchUnit tests, package, SpotBugs (fails on findings),
        // JaCoCo report. Integration tests are skipped here (skipITs=true by default).
        sh './mvnw $MAVEN_ARGS verify'
      }
      post {
        always {
          junit allowEmptyResults: false, testResults: '**/target/surefire-reports/*.xml'
        }
      }
    }

    stage('SBOM') {
      steps {
        // CycloneDX for every module plus an aggregate (target/bom.json).
        sh './mvnw $MAVEN_ARGS -q cyclonedx:makeAggregateBom'
      }
    }

    stage('Integration tests') {
      when { expression { params.RUN_INTEGRATION } }
      steps {
        script {
          if (sh(returnStatus: true, script: 'docker info > /dev/null 2>&1') != 0) {
            currentBuild.description = (currentBuild.description ?: '') + ' integration=BLOCKED(no docker)'
            unstable('Docker is not available on this agent: integration tests were NOT run')
          } else {
            sh './mvnw $MAVEN_ARGS -Pintegration verify -pl "!integration-tests"'
          }
        }
      }
      post {
        always {
          junit allowEmptyResults: true, testResults: '**/target/failsafe-reports/*.xml'
        }
      }
    }

    stage('End-to-end smoke (authenticated)') {
      when { expression { params.RUN_INTEGRATION } }
      steps {
        // Separate and serial: launches the service jars as processes against real PostgreSQL,
        // Kafka, Redis, a test issuer and the real Keycloak image.
        sh './mvnw $MAVEN_ARGS -Pintegration -pl integration-tests verify -Dit.test="CheckoutEndToEndIT,KeycloakRealmIT"'
      }
      post {
        always {
          junit allowEmptyResults: true, testResults: 'integration-tests/target/failsafe-reports/*.xml'
        }
      }
    }

    stage('Failure drills') {
      when { expression { params.RUN_FAILURE_DRILLS } }
      steps {
        sh './mvnw $MAVEN_ARGS -Pintegration -pl integration-tests verify -Dit.test=FailureDrillsIT'
      }
      post {
        always {
          archiveArtifacts allowEmptyArchive: true, artifacts: 'integration-tests/target/drills/*.md'
        }
      }
    }

    stage('Dependency scan') {
      steps {
        // Known vulnerabilities in the packaged jars (Java dependencies). HIGH and CRITICAL are
        // reported; CRITICAL with a fix available fails. Accepted findings live in .trivyignore
        // with a reason each.
        sh '''
          mkdir -p target/security "$TRIVY_CACHE"
          docker run --rm -v "$PWD:/src:ro" -v "$PWD/target/security:/out" -v "$TRIVY_CACHE:/root/.cache/trivy" $TRIVY_IMAGE \
            rootfs --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --ignorefile /src/.trivyignore \
            --format json --output /out/trivy-jars.json /src/services
          docker run --rm -v "$PWD:/src:ro" -v "$TRIVY_CACHE:/root/.cache/trivy" $TRIVY_IMAGE \
            rootfs --scanners vuln --severity CRITICAL --ignore-unfixed --ignorefile /src/.trivyignore --exit-code 1 --quiet /src/services
        '''
      }
    }

    stage('Images and image scan') {
      steps {
        sh 'docker compose --profile demo build'
        sh '''
          for s in product-service inventory-service payment-service order-service notification-worker api-gateway; do
            docker tag commerceflow/$s:local commerceflow/$s:$(git rev-parse --short HEAD)
            docker run --rm -v /var/run/docker.sock:/var/run/docker.sock:ro -v "$PWD:/src:ro" -v "$PWD/target/security:/out" \
              -v "$TRIVY_CACHE:/root/.cache/trivy" $TRIVY_IMAGE image --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed \
              --ignorefile /src/.trivyignore --format json --output /out/trivy-image-$s.json commerceflow/$s:local
            docker run --rm -v /var/run/docker.sock:/var/run/docker.sock:ro -v "$PWD:/src:ro" -v "$TRIVY_CACHE:/root/.cache/trivy" \
              $TRIVY_IMAGE image --scanners vuln --severity CRITICAL --ignore-unfixed --ignorefile /src/.trivyignore \
              --exit-code 1 --quiet commerceflow/$s:local
          done
        '''
      }
    }

    stage('Helm lint, template and schema') {
      steps {
        sh 'deployment/helm/validate.sh'
      }
    }

    stage('Load test (smoke profile)') {
      when { expression { params.RUN_LOAD_TESTS } }
      steps {
        sh 'scripts/init-env.sh && docker compose -f compose.yaml -f compose.observe.yaml --profile demo up -d --wait --wait-timeout 300'
        sh 'python3 benchmarks/run_benchmarks.py --profile smoke'
      }
      post {
        always {
          sh 'docker compose -f compose.yaml -f compose.observe.yaml --profile demo down || true'
          archiveArtifacts allowEmptyArchive: true, artifacts: 'results/B*/**/*.json, results/B*/plots/*.png'
        }
      }
    }

    stage('Kubernetes smoke (kind)') {
      when { expression { params.RUN_K8S } }
      steps {
        sh 'deployment/k8s-local/up.sh'
      }
      post {
        always {
          sh 'deployment/k8s-local/down.sh || true'
        }
      }
    }

    stage('Docs drift') {
      when { expression { params.RENDER_DOCS } }
      steps {
        sh 'python3 deployment/observability/grafana/generate_dashboards.py && git diff --exit-code deployment/observability/grafana/dashboards'
      }
    }
  }

  post {
    always {
      archiveArtifacts allowEmptyArchive: true, artifacts: '**/target/site/jacoco/jacoco.xml, **/target/spotbugsXml.xml, target/bom.json, target/bom.xml, target/dependencies.txt, target/security/*.json, target/helm/*.yaml'
    }
    cleanup {
      // Scoped to this build's workspace only; Docker images and caches are left alone.
      cleanWs(deleteDirs: true, notFailBuild: true)
    }
  }
}
