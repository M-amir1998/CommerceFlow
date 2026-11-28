// CommerceFlow CI pipeline (Jenkins only; this repository has no GitHub Actions workflows).
// See docs/ci/jenkins.md for agent requirements, parameters and the stage-by-stage contract.
//
// Stages that cannot run on the current agent report themselves as NOT RUN in the build
// description instead of silently passing.
pipeline {
  agent { label 'commerceflow-java21' }

  options {
    disableConcurrentBuilds()
    timeout(time: 60, unit: 'MINUTES')
    buildDiscarder(logRotator(numToKeepStr: '20', artifactNumToKeepStr: '5'))
    timestamps()
  }

  parameters {
    booleanParam(name: 'RUN_INTEGRATION', defaultValue: true, description: 'Testcontainers integration tests (needs Docker on the agent)')
    booleanParam(name: 'RUN_LOAD_TESTS', defaultValue: false, description: 'k6 load studies (not yet implemented)')
    booleanParam(name: 'RUN_FAILURE_DRILLS', defaultValue: false, description: 'Fault-injection drills (not yet implemented)')
    booleanParam(name: 'RUN_K8S', defaultValue: false, description: 'Helm lint/template checks (not yet implemented)')
    booleanParam(name: 'RENDER_DOCS', defaultValue: false, description: 'Regenerate diagrams/visual assets (not yet implemented)')
  }

  environment {
    // Keep the Maven JVM and forked test JVMs small; builds run serially.
    MAVEN_ARGS = '-B -ntp'
  }

  stages {
    stage('Toolchain') {
      steps {
        sh 'java -version'
        sh './mvnw --version'
        sh 'git rev-parse HEAD'
      }
    }

    stage('Enforcer') {
      steps {
        sh './mvnw $MAVEN_ARGS validate'
      }
    }

    stage('Format and static analysis') {
      steps {
        sh './mvnw $MAVEN_ARGS spotless:check'
      }
    }

    stage('Unit, architecture tests and SpotBugs') {
      steps {
        // verify = compile, unit + ArchUnit tests, package, SpotBugs, JaCoCo report.
        // Integration tests are skipped here (skipITs=true by default).
        sh './mvnw $MAVEN_ARGS verify'
      }
      post {
        always {
          junit allowEmptyResults: false, testResults: '**/target/surefire-reports/*.xml'
        }
      }
    }

    stage('Integration tests') {
      when { expression { params.RUN_INTEGRATION } }
      steps {
        script {
          def dockerOk = sh(returnStatus: true, script: 'docker info > /dev/null 2>&1') == 0
          if (!dockerOk) {
            currentBuild.description = (currentBuild.description ?: '') + ' integration=BLOCKED(no docker)'
            unstable('Docker is not available on this agent: integration tests were NOT run')
          } else {
            sh './mvnw $MAVEN_ARGS -Pintegration verify'
          }
        }
      }
      post {
        always {
          junit allowEmptyResults: true, testResults: '**/target/failsafe-reports/*.xml'
        }
      }
    }

    stage('Not yet implemented') {
      when { expression { params.RUN_LOAD_TESTS || params.RUN_FAILURE_DRILLS || params.RUN_K8S || params.RENDER_DOCS } }
      steps {
        script {
          currentBuild.description = (currentBuild.description ?: '') + ' optional-stages=NOT_IMPLEMENTED'
          unstable('Requested optional stages are not implemented yet (see PROJECT_STATUS.md)')
        }
      }
    }
  }

  post {
    always {
      archiveArtifacts allowEmptyArchive: true, artifacts: '**/target/site/jacoco/jacoco.xml, **/target/spotbugsXml.xml'
    }
    cleanup {
      // Scoped to this build's workspace only.
      cleanWs(deleteDirs: true, notFailBuild: true)
    }
  }
}
