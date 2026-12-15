def call(Map config) {
    properties([disableConcurrentBuilds(abortPrevious: true)])

    def commitAuthor
    def commitMessage
    def currentStageName = "bootstrap"

    def PROJECT_NAME = ((config.projectName ?: '') as String).trim()
    if (!PROJECT_NAME) {
        error("config.projectName is required")
    }
    def infra = config.get("infra", false)
    def INFRA_PROJECT = ((config.get('infraProject', 'example-project') ?: 'example-project') as String).trim()
    def INFRA_ENV = ((config.get('infraEnv', 'prod') ?: 'prod') as String).trim()
    def INFRA_CLUSTER = ((config.get('infraCluster', 'beget-prod') ?: 'beget-prod') as String).trim()
    def INFRA_BRANCH = ((config.get('infraBranch', 'console-migration') ?: 'console-migration') as String).trim()

    def NODE_VER = (config.get('node', '20.19.5') as String).trim()
    def YARN_VER = (config.get('yarn', '4.11.0') as String).trim()
    def PNPM_VER = (config.get('pnpm', '10.12.4') as String).trim()

    def SPLIT_DEV_AND_PROD = config.get('env-values', false)
    def DEPLOY_MODE = config.get('deploy', 'image')
    def deploy_build = DEPLOY_MODE == "image"
    def deploy_npm_lib = DEPLOY_MODE == "npm-lib"

    // CI-failure -> AgentSync autofix webhook is on by default for every JS/TS
    // service; pass empty strings explicitly to opt a project out.
    def FAILURE_WEBHOOK_URL = ((config.get('failureWebhookUrl', 'http://agent-sync-hub-backend.argocd-prod.svc.cluster.local:8080/v1/agentsync/events/ci-failed') ?: '') as String).trim()
    def FAILURE_WEBHOOK_TOKEN_CREDENTIAL_ID = ((config.get('failureWebhookTokenCredentialId', 'agentsync-ci-webhook-token') ?: '') as String).trim()
    def FAILURE_WEBHOOK_AUTH_SCHEME = ((config.get('failureWebhookAuthScheme', 'Bearer') ?: 'Bearer') as String).trim()

    def CONSOLE_DEPLOY_TOKEN_CREDENTIAL_ID = ((config.get('consoleDeployTokenCredentialId', '') ?: '') as String).trim()
    def CONSOLE_URL = ((config.get('consoleUrl', 'https://console.dada-tuda.ru') ?: 'https://console.dada-tuda.ru') as String).trim()

    def BUILDER_IMAGE = ((config.get('builderImage', 'node:20-bookworm') ?: 'node:20-bookworm') as String).trim()

    def OPENAPI_BASE_URL = ((config.get('openapiBaseUrl', 'https://profi-backend.dada-tuda.ru') ?: '') as String).trim()
    def OPENAPI_SYNC_SOURCE = ((config.get('openapiSyncSource', 'prod') ?: '') as String).trim()
    def VALUES_PATH_OVERRIDE = ((config.get('valuesPath', '') ?: '') as String).trim()
    def DOCKERFILE_OVERRIDE = ((config.get('dockerfile', 'Dockerfile') ?: 'Dockerfile') as String).trim()
    def DOCKER_CONTEXT = ((config.get('dockerContext', '.') ?: '.') as String).trim()
    def IMAGE_BUILDER = ((config.get('imageBuilder', 'dind') ?: 'dind') as String).trim().toLowerCase()

    kubePodTemplate(
            builderProfile: 'node',
            builderImage: BUILDER_IMAGE,
            withDocker: true,
            imageBuilder: IMAGE_BUILDER,
    ) {

            // Failure reason, log excerpt and test results on the GitHub commit (vars/ciReport.groovy).
            def report = ciReport.start(project: PROJECT_NAME, junit: 'test-results/**/*.xml')
            def caught = null

            def runStage = { String stageName, Closure body ->
                currentStageName = stageName
                ciReport.track(report, stageName) {
                    stage(stageName) {
                        body()
                    }
                }
            }

            try {
                runStage('Checkout') {
                    checkout scm
                    commitAuthor = sh(script: "git log -1 --pretty=format:'%an'", returnStdout: true).trim()
                    commitMessage = sh(script: "git log -1 --pretty=format:'%s'", returnStdout: true).trim()
                }

                container('builder') {
                    runStage('Toolchain') {
                        sh '''
                            set -eux
                            if command -v python3 >/dev/null 2>&1; then
                              python3 -c "import os,socket,urllib.request; socket.setdefaulttimeout(60); p='/tools/yq'; urllib.request.urlretrieve('https://github.com/mikefarah/yq/releases/download/v4.40.5/yq_linux_amd64', p); os.chmod(p,0o755)"
                            else
                              echo "python3 not found in builder image, cannot bootstrap /tools/yq"
                              exit 1
                            fi
                            /tools/yq --version
                        '''

                        withEnv(["PATH=/tools:${env.PATH}"]) {
                            sh """
                                set -eux
                                id
                                hostname
                                node --version
                                npm --version
                                corepack enable
                                corepack --version
                                yq --version
                            """
                        }
                    }

                    runStage('Install deps') {
                        sh """
                            set -eux
                            corepack enable

                            if [ -f yarn.lock ]; then
                              echo "Detected yarn"
                              corepack prepare yarn@${YARN_VER} --activate
                              yarn --version
                              if [ -f .yarnrc.yml ] || [ -d .yarn ]; then
                                yarn install --immutable || yarn install
                              else
                                yarn install --frozen-lockfile || yarn install
                              fi
                            elif [ -f pnpm-lock.yaml ]; then
                              echo "Detected pnpm"
                              corepack prepare pnpm@${PNPM_VER} --activate
                              pnpm --version
                              pnpm install --frozen-lockfile || pnpm install
                            elif [ -f package-lock.json ] || [ -f npm-shrinkwrap.json ]; then
                              echo "Detected npm lockfile"
                              npm ci || npm install
                            elif [ -f package.json ]; then
                              echo "Detected plain npm project"
                              npm install
                            else
                              echo "No package.json found"
                              exit 1
                            fi
                        """
                    }

                    runStage('Sync OpenAPI') {
                        withEnv([
                                "VITE_API_BASE=${OPENAPI_BASE_URL}",
                                "OPENAPI_SYNC_SOURCE=${OPENAPI_SYNC_SOURCE}"
                        ]) {
                            sh '''
                                set -eux

                                if [ ! -f package.json ]; then
                                  echo "No package.json — skip OpenAPI sync"
                                  exit 0
                                fi

                                has_script() {
                                  node -e "const p=require('./package.json'); process.exit(p.scripts && p.scripts['$1'] ? 0 : 1)"
                                }

                                if [ -f ./scripts/sync-openapi.mjs ]; then
                                  echo "[sync-openapi] VITE_API_BASE=${VITE_API_BASE}"
                                  echo "[sync-openapi] OPENAPI_SYNC_SOURCE=${OPENAPI_SYNC_SOURCE}"
                                  node ./scripts/sync-openapi.mjs
                                elif has_script sync-openapi; then
                                  echo "Running package script: sync-openapi"
                                  if [ -f yarn.lock ]; then
                                    yarn run sync-openapi
                                  elif [ -f pnpm-lock.yaml ]; then
                                    pnpm run sync-openapi
                                  else
                                    npm run sync-openapi
                                  fi
                                else
                                  echo "No OpenAPI sync script/file found — skip"
                                fi

                                if has_script api:generate; then
                                  echo "Running package script: api:generate"
                                  if [ -f yarn.lock ]; then
                                    yarn api:generate
                                  elif [ -f pnpm-lock.yaml ]; then
                                    pnpm run api:generate
                                  else
                                    npm run api:generate
                                  fi
                                else
                                  echo "No api:generate script — skip"
                                fi
                           '''
                        }
                    }

                    runStage('Typecheck / Lint / Build / Tests') {
                        withEnv(["VITE_API_BASE=${OPENAPI_BASE_URL}"]) {
                            sh '''
                                set -eux

                                has_script() {
                                  node -e "const p=require('./package.json'); process.exit(p.scripts && p.scripts['$1'] ? 0 : 1)"
                                }

                                run_pm() {
                                  script_name="$1"
                                  shift
                                  if [ -f yarn.lock ]; then
                                    yarn run "$script_name" "$@"
                                  elif [ -f pnpm-lock.yaml ]; then
                                    pnpm run "$script_name" "$@"
                                  elif [ "$#" -gt 0 ]; then
                                    npm run "$script_name" -- "$@"
                                  else
                                    npm run "$script_name"
                                  fi
                                }

                                # JUnit XML for the Tests check and the report (vars/ciReport.groovy).
                                mkdir -p test-results
                                junit_args() {
                                  echo "--reporter=default --reporter=junit --outputFile.junit=test-results/$1.xml"
                                }
                                # The test script gets the junit reporter only when it is a single
                                # vitest call; a chained or non-vitest script runs untouched.
                                test_script=$(node -e "const p=require('./package.json'); process.stdout.write((p.scripts && p.scripts.test) || '')")
                                unit_junit=""
                                case "$test_script" in
                                  *'&&'*|*';'*|*'|'*) ;;
                                  vitest|vitest\\ *) unit_junit=$(junit_args unit) ;;
                                esac

                                typecheck_done=0
                                if has_script typecheck; then
                                  echo "Running typecheck"
                                  run_pm typecheck
                                  typecheck_done=1
                                else
                                  echo "No typecheck script — skip"
                                fi

                                if has_script lint; then
                                  echo "Running lint"
                                  run_pm lint
                                else
                                  echo "No lint script — skip"
                                fi

                                if [ "$typecheck_done" = "1" ] && has_script build:fast; then
                                  echo "Running build:fast (typecheck already ran)"
                                  run_pm build:fast
                                elif has_script build; then
                                  echo "Running build"
                                  run_pm build
                                else
                                  echo "No build script — skip"
                                fi

                                echo "[tests] VITE_API_BASE=${VITE_API_BASE}"

                                real_failed=0
                                unit_failed=0
                                real_ran=0

                                if [ -f tests/integration/uiApiCrud.real.test.ts ]; then
                                  real_ran=1
                                  REAL_API_TESTS=1 npx vitest run tests/integration/uiApiCrud.real.test.ts $(junit_args real-uiApiCrud) || real_failed=1
                                fi

                                if [ -f tests/integration/generatedApiCrud.real.test.ts ]; then
                                  real_ran=1
                                  REAL_API_TESTS=1 npx vitest run tests/integration/generatedApiCrud.real.test.ts $(junit_args real-generatedApiCrud) || real_failed=1
                                fi

                                if [ -f tests/integration/generatedApiCoverage.real.test.ts ]; then
                                  real_ran=1
                                  REAL_API_TESTS=1 npx vitest run tests/integration/generatedApiCoverage.real.test.ts $(junit_args real-generatedApiCoverage) || real_failed=1
                                fi

                                if has_script test; then
                                  REAL_API_TESTS=0 run_pm test $unit_junit || unit_failed=1
                                else
                                  echo "No test script — skip unit tests"
                                fi

                                if [ "$real_ran" = "0" ]; then
                                  echo "No real integration tests found — skip"
                                fi

                                if [ "$real_failed" = "1" ] || [ "$unit_failed" = "1" ]; then
                                  echo "Some JS tests failed"
                                  exit 1
                                fi
                            '''
                        }
                    }

                    runStage('Sonar (optional)') {
                        if (!isPR() && env.BRANCH_NAME == 'develop') {
                            def scannerHome = tool 'SonarScanner'

                            if (!fileExists('sonar-project.properties')) {
                                echo "⚠️ sonar-project.properties not found — skipping Sonar scan"
                            } else {
                                def props = readFile('sonar-project.properties')
                                def missing = []

                                ['sonar.projectKey', 'sonar.sources'].each { key ->
                                    if (!props.contains("${key}=")) {
                                        missing << key
                                    }
                                }

                                if (!missing.isEmpty()) {
                                    echo "⚠️ Missing mandatory Sonar properties: ${missing.join(', ')} — skipping Sonar scan"
                                } else {
                                    withSonarQubeEnv() {
                                        sh "${scannerHome}/bin/sonar-scanner"
                                    }
                                }
                            }
                        } else {
                            echo "Sonar skipped"
                        }
                    }
                }

                // maven-lib doDeploy/deployToArgo run cleanWs(): record the JUnit XML before it goes.
                ciReport.recordTests(report)

                if (!isPR() && deploy_build && (env.BRANCH_NAME == 'develop' || env.BRANCH_NAME == 'master')) {
                    container('docker') {
                        runStage('Docker Deploy && Deploy to ArgoCD') {
                            def values
                            if (VALUES_PATH_OVERRIDE != '') {
                                values = VALUES_PATH_OVERRIDE
                            } else {
                                if (infra) {
                                    values = "clusters/${INFRA_CLUSTER}/projects/${INFRA_PROJECT}/environments/${INFRA_ENV}/apps/${PROJECT_NAME}/values.yaml"
                                } else {
                                    if (!SPLIT_DEV_AND_PROD) {
                                        values = "helm/javascript/services/${PROJECT_NAME}/values.yaml"
                                    } else {
                                        if (env.BRANCH_NAME == 'master') {
                                            values = "helm/javascript/services/${PROJECT_NAME}/values-prod.yaml"
                                        } else {
                                            values = "helm/javascript/services/${PROJECT_NAME}/values-dev.yaml"
                                        }
                                    }
                                }
                            }

                            def dockerfile = DOCKERFILE_OVERRIDE
                            if (!fileExists(dockerfile)) {
                                writeFile file: dockerfile, text: libraryResource('templates/Dockerfile.javascript')
                            }
                            if (!fileExists('.dockerignore')) {
                                writeFile file: '.dockerignore', text: libraryResource('templates/.dockerignore')
                            }

                            def result = makeDockerImageInfo(PROJECT_NAME, 'dada', '1.0.0')
                            def image = result.getName() + ':' + result.getTag()
                            def cacheRef = result.getName() + ':buildcache-' + (env.BRANCH_NAME ?: 'main').replaceAll('[^A-Za-z0-9_.-]', '-')

                            dockerBuildxPush(
                                    image: image,
                                    cacheRef: cacheRef,
                                    dockerfile: dockerfile,
                                    context: DOCKER_CONTEXT,
                                    buildkitAddr: IMAGE_BUILDER == 'buildkit' ? 'tcp://127.0.0.1:1234' : ''
                            )

                            def repoUrl = 'https://github.com/DadaDevelopment/dada-argo.git'
                            def branch = 'develop'
                            def authType = 'https'
                            def credentialsId = 'gh-token'

                            if (infra) {
                                branch = INFRA_BRANCH
                                repoUrl = 'https://github.com/DadaDevelopment/argo-infra.git'
                            }

                            def digest = resolveImageDigest(image: image)
                            def pinnedTag = result.getTag() + '@' + digest
                            def pinnedImage = image + '@' + digest

                            withEnv([
                                    "PATH=/tools:${env.PATH}"
                            ]) {
                                deployToArgo(repoUrl,
                                        values,
                                        pinnedTag,
                                        commitAuthor,
                                        commitMessage,
                                        branch,
                                        credentialsId,
                                        authType
                                )
                            }

                            if (CONSOLE_DEPLOY_TOKEN_CREDENTIAL_ID != '') {
                                dadaConsoleDeploy(
                                        image: pinnedImage,
                                        tokenCredentialsId: CONSOLE_DEPLOY_TOKEN_CREDENTIAL_ID,
                                        consoleUrl: CONSOLE_URL,
                                )
                            }
                        }
                    }
                } else {
                    echo "Docker deploy skipped"
                }

                // ── npm-lib publish (deploy:'npm-lib') ──────────────────────
                // Публикует npm-пакет в Nexus npm-hosted.
                // Запускается только на main/master при merge-коммите.
                // Credentials: docker-nexus-admin-psws (те же, что Docker).
                if (!isPR() && deploy_npm_lib && (env.BRANCH_NAME == 'main' || env.BRANCH_NAME == 'master')) {
                    container('builder') {
                        runStage('Publish npm package') {
                            withCredentials([
                                usernamePassword(
                                    credentialsId: 'docker-nexus-admin-psws',
                                    usernameVariable: 'NPM_USER',
                                    passwordVariable: 'NPM_PASS'
                                )
                            ]) {
                                sh '''
                                    set -eux
                                    NPM_REGISTRY="https://nexus.dada-tuda.ru/repository/npm-hosted/"

                                    # Получаем токен через npm login (legacy base64)
                                    NPM_TOKEN=$(echo -n "${NPM_USER}:${NPM_PASS}" | base64)

                                    # Настраиваем .npmrc с авторизацией для Nexus
                                    echo "//nexus.dada-tuda.ru/repository/npm-hosted/:_auth=${NPM_TOKEN}" > .npmrc
                                    echo "//nexus.dada-tuda.ru/repository/npm-hosted/:always-auth=true" >> .npmrc
                                    echo "registry=https://nexus.dada-tuda.ru/repository/npm-hosted/" >> .npmrc

                                    # Сборка пакета
                                    if [ -f yarn.lock ]; then
                                        yarn run build
                                    else
                                        npm run build
                                    fi

                                    # Публикация
                                    npm publish --registry "${NPM_REGISTRY}"
                                '''
                            }
                        }
                    }
                }
                // ────────────────────────────────────────────────────────────

            } catch (err) {
                caught = err
                currentBuild.result = 'FAILURE'
                _maybeSendCiFailureWebhook(
                        projectName: PROJECT_NAME,
                        webhookUrl: FAILURE_WEBHOOK_URL,
                        webhookTokenCredentialId: FAILURE_WEBHOOK_TOKEN_CREDENTIAL_ID,
                        webhookAuthScheme: FAILURE_WEBHOOK_AUTH_SCHEME,
                        failedStage: currentStageName,
                        failureSummary: err.toString(),
                        branch: _pipelineBranchName(),
                        jobName: env.JOB_NAME,
                        buildNumber: env.BUILD_NUMBER,
                        buildUrl: env.BUILD_URL,
                        traceId: env.BUILD_TAG,
                        repoUrl: _safeGitValue("git config --get remote.origin.url"),
                        commitSha: _safeGitValue("git rev-parse HEAD"),
                )
                throw err
            } finally {
                ciReport.finish(
                        report: report,
                        error: caught,
                        failedStage: currentStageName,
                        commitAuthor: commitAuthor,
                        commitMessage: commitMessage,
                )
            }
        }
    }
