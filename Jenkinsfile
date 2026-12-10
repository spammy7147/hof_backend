pipeline {
    agent { label 'spammy-builder' }

    options {
        disableConcurrentBuilds()
        skipDefaultCheckout(true)
        timestamps()
        timeout(time: 150, unit: 'MINUTES')
        buildDiscarder(logRotator(numToKeepStr: '20'))
    }

    environment {
        JAVA_HOME = '/opt/java/openjdk'
        PATH = "/opt/java/openjdk/bin:${env.PATH}"
        REGISTRY = 'registry.spammy.app'
        DEPLOY_HOST = '192.168.50.202'
        DEPLOY_USER = 'spammy'
        DEPLOY_DIR = '/docker/hof'
        SSH_CREDENTIAL_ID = 'hof-deploy-ssh'
        SSH_KNOWN_HOSTS_FILE = "${WORKSPACE}/.jenkins/known_hosts"
        GRADLE_USER_HOME = '/home/jenkins/workspace/.gradle-cache/hof-backend'
    }

    stages {
        stage('Checkout & Prepare') {
            steps {
                checkout scm
                // Keep Gradle's project-local incremental state between deployments.
                sh 'git clean -ffd'
                script {
                    env.GIT_REVISION = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                    env.IMAGE_TAG = sh(script: 'git rev-parse --short=12 HEAD', returnStdout: true).trim()
                }
                sh '''#!/usr/bin/env bash
                    set -Eeuo pipefail
                    echo "Building hof-backend:${IMAGE_TAG}"
                    java -version
                    chmod +x gradlew
                    test -r "$SSH_KNOWN_HOSTS_FILE"
                    ssh-keygen -F "$DEPLOY_HOST" -f "$SSH_KNOWN_HOSTS_FILE" >/dev/null
                '''
            }
        }

        stage('Scenario tests') {
            steps {
                sh './gradlew test --build-cache --console=plain'
            }
        }

        stage('Build & Push (Jib)') {
            steps {
                withCredentials([
                    usernamePassword(
                        credentialsId: 'zot-jenkins-credentials',
                        usernameVariable: 'ZOT_USER',
                        passwordVariable: 'ZOT_PASS'
                    )
                ]) {
                    sh '''#!/usr/bin/env bash
                        set -Eeuo pipefail
                        export DOCKER_CONFIG=$(mktemp -d)
                        chmod 700 "$DOCKER_CONFIG"
                        trap 'rm -rf "$DOCKER_CONFIG"' EXIT

                        AUTH_B64=$(printf '%s:%s' "$ZOT_USER" "$ZOT_PASS" | base64 -w 0)
                        cat > "${DOCKER_CONFIG}/config.json" << EOF
{"auths":{"${REGISTRY}":{"auth":"${AUTH_B64}"}}}
EOF
                        chmod 600 "${DOCKER_CONFIG}/config.json"

                        ./gradlew jib \
                            --no-configuration-cache \
                            --build-cache \
                            --console=plain \
                            -Djib.to.tags="${IMAGE_TAG}" \
                            -Djib.container.labels="org.opencontainers.image.revision=${GIT_REVISION},app.jenkins.build=${BUILD_NUMBER}" \
                            -Djib.baseImageCache="${GRADLE_USER_HOME}/jib/base" \
                            -Djib.applicationCache="${GRADLE_USER_HOME}/jib/application"
                    '''
                }
            }
        }

        stage('Deploy to 202') {
            steps {
                withCredentials([
                    sshUserPrivateKey(
                        credentialsId: "${SSH_CREDENTIAL_ID}",
                        keyFileVariable: 'SSH_KEY'
                    )
                ]) {
                    sh '''#!/usr/bin/env bash
                        set -Eeuo pipefail
                        ssh -i "$SSH_KEY" \
                            -o IdentitiesOnly=yes \
                            -o BatchMode=yes \
                            -o UserKnownHostsFile="$SSH_KNOWN_HOSTS_FILE" \
                            -o StrictHostKeyChecking=yes \
                            "${DEPLOY_USER}@${DEPLOY_HOST}" \
                            "bash -s" -- "${DEPLOY_DIR}" "${IMAGE_TAG}" << 'REMOTE'
set -Eeuo pipefail
DEPLOY_DIR="$1"
IMAGE_TAG="$2"
cd "$DEPLOY_DIR"

if [ -f .env.backend ]; then
    grep -v '^BACKEND_TAG=' .env.backend > .env.backend.tmp || true
else
    : > .env.backend.tmp
fi
printf 'BACKEND_TAG=%s\n' "$IMAGE_TAG" >> .env.backend.tmp
mv .env.backend.tmp .env.backend
chmod 600 .env.backend

docker compose -f compose.backend.yml --env-file .env.backend pull
docker compose -f compose.backend.yml --env-file .env.backend up -d --wait
REMOTE
                    '''
                }
            }
        }
    }
}
