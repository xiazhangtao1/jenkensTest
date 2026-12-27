// 仅管理员可修改的受信流水线；被选择的业务分支只提供源码和原构建脚本。
def cfg = XranStorage.parseJson(new File('/var/xran/site.json').text)
def project = env.JOB_NAME as String
def projectSpec = cfg.projects[project]
if (projectSpec == null || projectSpec.enabled != true) error('未知或已禁用的构建项目')
def isXcn = projectSpec.adapter == 'xcn'
def genericProject = projectSpec.adapter == 'command'
new File(currentBuild.rawBuild.rootDir, 'xran-project.json').text = groovy.json.JsonOutput.toJson(projectSpec)
if (isXcn) cfg.putAll(cfg.xcn as Map)
cfg.putAll(projectSpec.findAll { key, value -> key in ['gitUrl', 'gitCredentialsId', 'registry', 'registryCredentialsId', 'imageRepositories'] })
def sourceType = params.REF_TYPE as String
def ref = params.GIT_REF as String
def picks = projectSpec.adapter == 'xran' ? (params.CHERRY_PICKS ?: '').trim() : ''
if (picks && !(picks ==~ /[0-9a-zA-F\/ ]+/)) error('CHERRY_PICKS 请用空格分隔 Gerrit 变更号/补丁集号或 Git Commit SHA，例如 5215/2 b222222 5217/3')
def kind = isXcn ? 'xcn' : (genericProject ? 'service' : params.BUILD_KIND as String)
def target = isXcn ? 'release' : (kind == 'service' ? params.SERVICE_TARGET : params.IMAGE_TARGET) as String
def today = new Date(currentBuild.startTimeInMillis).format('yy.M.d', TimeZone.getTimeZone('Asia/Shanghai'))
def chartVersion = isXcn ? ((params.CHART_VERSION as String)?.trim() ?: today) : ''
def imageTag = isXcn ? ((params.APP_VERSION as String)?.trim() ?: today) : params.IMAGE_TAG as String
def offline = false // resolved from the settings snapshot at admission
def needsDocker = kind != 'service'
def compilerImage = (params.containsKey('COMPILER_IMAGE') ? params.COMPILER_IMAGE : XranCompiler.defaults(kind).builderImage) as String
def compilerPolicy = (params.containsKey('COMPILER_IMAGE_PULL_POLICY') ? params.COMPILER_IMAGE_PULL_POLICY :
    XranCompiler.defaults(kind).compilerImagePullPolicy) as String
XranCompiler.validate(compilerImage, compilerPolicy)
if (!(sourceType in ['branch', 'tag', 'commit']) || !(kind in ['service', 'image', 'xcn'])) error('非法构建类型或引用类型')
if (!genericProject && kind == 'service' && target == 'all') error('服务目标 all 已取消，请选择单个服务或 services_all')
if (!isXcn && !(target in (genericProject ? projectSpec.targets.keySet() : (kind == 'service' ? projectSpec.services + ['services_all'] : projectSpec.images)))) error('非法构建目标')
if (!ref || ref.startsWith('-') || ref.contains('\n')) error('非法 Git 引用')
if (needsDocker && !(imageTag ==~ /[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}/)) error('非法镜像标签')
if (isXcn && !(chartVersion ==~ /(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)(?:-(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*)(?:\.(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*))*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?/)) error('非法 Chart 版本，请使用不带前导零的 SemVer')
if (isXcn) XranCompiler.recordVersions(currentBuild.rawBuild, [CHART_VERSION: chartVersion, APP_VERSION: imageTag])
def trigger = currentBuild.rawBuild.getCause(hudson.model.Cause.UserIdCause)
def started = currentBuild.startTimeInMillis
def metadata = [buildNumber: env.BUILD_NUMBER, buildUrl: env.BUILD_URL, job: env.JOB_NAME, project: project,
    userId: trigger?.userId ?: 'system', userName: trigger?.userName ?: 'system',
    kind: kind, target: target, projectRulesSha256: projectSpec.rulesSha256, imageTag: kind == 'image' ? imageTag : null,
    runtimeScriptsSha256: cfg.runtimeScriptsSha256,
    builderImage: compilerImage, builderImagePullPolicy: compilerPolicy,
    startedAt: new Date(started).format("yyyy-MM-dd'T'HH:mm:ssXXX", TimeZone.getTimeZone('Asia/Shanghai'))]
if (isXcn) metadata.putAll([chartVersion: chartVersion, appVersion: imageTag])
trigger = null // Cause 对象不跨 Pipeline 挂起点序列化。
def reference = isXcn ? "${cfg.registry}/xcn/releases:${imageTag}" : (kind == 'image' ? "${cfg.registry}/${cfg.imageRepositories[target]}:${imageTag}" : '')
def reservationKey = "${env.JOB_NAME}#${env.BUILD_NUMBER}".toString()
def execute = {
  def finished = false
  while (!finished) {
    lock(label: 'xran-build-slot', quantity: 1) {
      def snapshot = XranCompiler.admit(currentBuild.rawBuild, kind)
      if (snapshot != null) {
        cfg.putAll(snapshot.config)
        offline = isXcn && cfg.xcnOffline == true
        metadata.putAll([settingsVersion: snapshot.settingsVersion, resourceProfile: snapshot.resourceProfile,
            resourceAllocation: snapshot.resourceAllocation, admittedAt: snapshot.admittedAt])
        if (isXcn) metadata.offline = offline
        else metadata.xranServiceSerial = cfg.containsKey('xranServiceSerial') ? cfg.xranServiceSerial : true
        def deadline = (snapshot.admittedAtMillis as long) + (cfg.buildTimeoutMinutes as long) * 60000L
        def remainingSeconds = Math.max(1L, (long)Math.ceil((deadline - System.currentTimeMillis()) / 1000.0d))
        if (deadline <= System.currentTimeMillis()) error('构建入场后总超时已到期')
        timeout(time: remainingSeconds as int, unit: 'SECONDS') {
        def pod = XranCompiler.template(new File('/var/xran/pod-' + kind + '.json').text,
            compilerImage, compilerPolicy, env.BUILD_NUMBER, project, snapshot)
        def yaml = groovy.json.JsonOutput.toJson(pod)
        pod = null
        snapshot = null
        podTemplate(yaml: yaml, idleMinutes: 0, podRetention: never(), showRawYaml: false,
            workspaceVolume: emptyDirWorkspaceVolume(memory: false, sizeLimit: cfg.temporaryStorageGiB.toString() + 'Gi'),
            slaveConnectTimeout: (cfg.agentStartupTimeoutMinutes ?: 15) * 60 as int) {
          try {
            def agentReady = false
            def executionFinished = false
            def startupDeadline = System.currentTimeMillis() + (cfg.agentStartupTimeoutMinutes ?: 15) * 60000L
            parallel('构建': {
              try {
            node(POD_LABEL) {
                timeout(time: (cfg.agentStartupTimeoutMinutes ?: 15) as int, unit: 'MINUTES') {
                    waitUntil(initialRecurrencePeriod: 3000) {
                        def info = XranCompiler.podInfo(cfg.namespace as String, env.BUILD_NUMBER, project)
                        if (info.running && info.imageId) {
                            metadata.builderImageId = info.imageId
                            metadata.builderPod = info.pod
                            agentReady = true
                            return true
                        }
                        if (info.reason) echo "编译容器等待：${info.reason} ${info.message ?: ''}"
                        return false
                    }
                }
                def workspaceStats = {
                    return XranStorage.parseJson(sh(returnStdout: true, script:
                        '''python3 -c 'import os,shutil,json; s=shutil.disk_usage("."); print(json.dumps({"dev":os.stat(".").st_dev,"total":s.total,"free":s.free}))' ''').trim())
                }
                def outcome = 'SUCCESS'
                def failure = null
                def environment = [
                    "XRAN_GIT_URL=${cfg.gitUrl}", "XRAN_REF_TYPE=${sourceType}", "XRAN_REF=${ref}",
                    "XRAN_PROJECT_ID=${project}", "XRAN_GIT_CREDENTIALS_ID=${cfg.gitCredentialsId ?: ''}",
                    "XRAN_GIT_CACHE_ENABLED=${cfg.gitCacheEnabled != false}",
                    'XRAN_GIT_CACHE_ROOT=/var/xran-git-cache',
                    "XRAN_GIT_MINIMUM_FREE_GIB=${cfg.minimumFreeGiB}",
                    "XRAN_GIT_MINIMUM_FREE_PERCENT=${cfg.minimumFreePercent}",
                    // Retain the adapter protocol accepted by existing compiler image tags.
                    "XRAN_KIND=${isXcn ? 'open5gs' : kind}", "XRAN_TARGET=${target}", "XRAN_IMAGE_TAG=${imageTag}",
                    "XRAN_REGISTRY=${cfg.registry}", "IMAGE_REGISTRY=${cfg.registry}",
                    "XRAN_IMAGE_REFERENCE=${reference}", "XRAN_SERVICES=${groovy.json.JsonOutput.toJson(cfg.services)}",
                    "XRAN_CHART_VERSION=${chartVersion}", "XRAN_OFFLINE=${offline}",
                    "XRAN_PROJECT_SPEC=${groovy.json.JsonOutput.toJson(projectSpec)}",
                    "XRAN_RUNTIME_SCRIPTS_SHA256=${cfg.runtimeScriptsSha256}",
                    "XRAN_SERVICE_SERIAL=${cfg.containsKey('xranServiceSerial') ? cfg.xranServiceSerial : true}",
                    "BUILD_MEMORY=${cfg.innerBuildMemoryGiB ?: 3}g", "BUILD_JOBS=${cfg.buildJobs ?: 2}",
                    "XRAN_BUILD_DELAY_SECONDS=${cfg.demoBuildDelaySeconds ?: 0}",
                    'TZ=Asia/Shanghai', 'MAKEFLAGS=-j4', 'CMAKE_BUILD_PARALLEL_LEVEL=4',
                    'DOCKER_HOST=unix:///var/run/xran/docker.sock',
                    'GIT_TERMINAL_PROMPT=0', 'GIT_CONFIG_NOSYSTEM=1',
                    'GIT_SSH_COMMAND=ssh -o BatchMode=yes -o StrictHostKeyChecking=yes'
                ]
                withEnv(environment + (projectSpec.env ?: [:]).collect { key, value -> key + '=' + value }) {
                    container('builder') {
                        try {
                            stage('检查编译环境') {
                                echo "编译镜像=${compilerImage}；拉取策略=${compilerPolicy}；实际镜像=${metadata.builderImageId}"
                                sh '''set -eu
                                    for tool in python3 git gcc g++ cmake pkg-config; do
                                        command -v "$tool" >/dev/null || { echo "编译镜像缺少工具：$tool" >&2; exit 1; }
                                    done
                                    test -r /opt/xran-platform/run-build.py || { echo '缺少挂载的平台运行脚本，请更新代码并重新部署' >&2; exit 1; }
                                    python3 /opt/xran-platform/run-build.py snapshot
                                    python3 .xran-platform/run-build.py capabilities > platform-capabilities.json
                                    python3 -c 'import json; c=json.load(open("platform-capabilities.json")); assert all(c.get(k)==1 for k in ("xranServiceCompatibility", "xranServiceArtifacts", "xranImageArchiveFallback", "projectRecipes")), "平台运行脚本版本不兼容，请更新代码并重新部署"'
                                '''
                                if (!isXcn && !genericProject) sh 'command -v pkgconf >/dev/null'
                                if (needsDocker) sh 'command -v docker >/dev/null && test -r /opt/xran/base-images.tar'
                                if (isXcn) sh 'command -v helm >/dev/null && python3 -c "import yaml" && test -r /opt/xran/xcn-bases/images.tar'
                            }
                            def gitSpaceRequirements = [:]
                            stage('磁盘检查') {
                                def storage = XranStorage.reserve(cfg, reservationKey, env.JOB_NAME, env.BUILD_NUMBER as int, workspaceStats())
                                gitSpaceRequirements = storage.spaceRequirements ?: [:]
                                echo groovy.json.JsonOutput.toJson(storage)
                            }
                            stage('检出指定版本') {
                                def checkoutCommand = {
                                    withEnv(["XRAN_CHERRY_PICKS=${picks}",
                                             "XRAN_GIT_SPACE_REQUIREMENTS=${groovy.json.JsonOutput.toJson(gitSpaceRequirements)}"]) {
                                        sh 'python3 .xran-platform/git_checkout.py'
                                    }
                                }
                                if (cfg.gitCredentialsId) {
                                    if (cfg.gitUrl.startsWith('http')) {
                                        withCredentials([gitUsernamePassword(credentialsId: cfg.gitCredentialsId, gitToolName: 'Default')]) { checkoutCommand() }
                                    } else {
                                        sshagent(credentials: [cfg.gitCredentialsId]) { checkoutCommand() }
                                    }
                                } else checkoutCommand()
                                def checkout = XranStorage.parseJson(readFile('checkout.json'))
                                if (picks && !checkout.cherryPicks) error('检出脚本未返回 Cherry Pick 记录，请更新运行脚本')
                                metadata.putAll(checkout)
                                echo groovy.json.JsonOutput.toJson(XranStorage.sweep(cfg))
                                currentBuild.displayName = "#${env.BUILD_NUMBER} ${target} ${checkout.commit.take(9)}"
                                currentBuild.description = "${metadata.startedAt} | ${metadata.userId} | ${sourceType}:${ref} | commit=${checkout.commit} | compiler=${compilerImage} (${compilerPolicy})"
                                if (picks) currentBuild.description += " | base=${checkout.baseCommit} | picks=${picks}"
                                if (isXcn) currentBuild.description += " | chart=${chartVersion} app=${imageTag} offline=${offline}"
                            }
                            stage('编译与打包') {
                                if (needsDocker && cfg.registryCredentialsId) {
                                    withCredentials([usernamePassword(credentialsId: cfg.registryCredentialsId,
                                        usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_PASSWORD')]) {
                                        sh '''set +x
                                            for i in $(seq 1 120); do docker info >/dev/null 2>&1 && break; sleep 1; done
                                            printf '%s' "$REGISTRY_PASSWORD" | docker login "$XRAN_REGISTRY" --username "$REGISTRY_USER" --password-stdin
                                            python3 .xran-platform/run-build.py build
                                        '''
                                    }
                                } else sh 'python3 .xran-platform/run-build.py build'
                            }
                        } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException interrupted) {
                            outcome = 'ABORTED'
                            failure = interrupted
                        } catch (Exception error) {
                            outcome = 'FAILURE'
                            failure = error
                        } finally {
                            stage('归档与构建信息') {
                                metadata.result = outcome
                                metadata.durationMillis = System.currentTimeMillis() - started
                                if (picks && !metadata.cherryPicks) {
                                    echo 'Cherry Pick 检出未完成，跳过产物归集'
                                } else withEnv(["XRAN_BUILD_METADATA=${groovy.json.JsonOutput.toJson(metadata)}"]) {
                                    def status = sh(returnStatus: true, script: 'python3 .xran-platform/run-build.py collect')
                                    if (status != 0 && outcome == 'SUCCESS') {
                                        outcome = 'FAILURE'
                                        failure = new RuntimeException('产物完整性或数量校验失败')
                                    }
                                }
                                if ((!picks || metadata.cherryPicks) && fileExists('collection.json')) {
                                    def collection = XranStorage.parseJson(readFile('collection.json'))
                                    if (collection.warnings) {
                                        echo collection.warnings.join('；')
                                        currentBuild.description = (currentBuild.description ?: '') + ' | ' + collection.warnings.join('；')
                                    }
                                    echo groovy.json.JsonOutput.toJson(XranStorage.reserve(cfg, reservationKey,
                                        env.JOB_NAME, env.BUILD_NUMBER as int, workspaceStats(), collection.bytes as long))
                                    archiveArtifacts(artifacts: 'publish/*', allowEmptyArchive: false, fingerprint: false)
                                    // 回收大包后仍可查阅的小型构建元数据。
                                    new File(currentBuild.rawBuild.rootDir, 'xran-metadata.json').text = readFile('publish/metadata.json')
                                }
                            }
                            XranStorage.release(reservationKey)
                        }
                        if (failure) {
                            currentBuild.result = outcome
                            throw failure
                        }
                    }
                }
            }
              } finally { executionFinished = true }
            }, '等待编译环境': {
                // The Kubernetes plugin may replace a failed Pod repeatedly. Bound the
                // entire provisioning interval, without limiting compilation after readiness.
                while (!agentReady && !executionFinished) {
                    if (System.currentTimeMillis() >= startupDeadline) {
                        def info = XranCompiler.podInfo(cfg.namespace as String, env.BUILD_NUMBER, project)
                        metadata.builderStartupError = info
                        error("编译 Pod 启动超时：${compilerImage} (${compilerPolicy})；" + groovy.json.JsonOutput.toJson(info))
                    }
                    sleep(time: 3, unit: 'SECONDS')
                }
            }, failFast: true)
          } catch (Exception problem) {
              try {
                  def info = XranCompiler.podInfo(cfg.namespace as String, env.BUILD_NUMBER, project)
                  echo "编译镜像 ${compilerImage} (${compilerPolicy}) 的 Pod 状态：" + groovy.json.JsonOutput.toJson(info)
              } catch (Exception diagnostic) { echo '无法取得 Pod 诊断：' + diagnostic.message }
              throw problem
          }
        }
        } // admitted timeout
        finished = true
      }
    } // release native slot before waiting after a concurrency reduction
    if (!finished) sleep(time: 3, unit: 'SECONDS')
  }
}
timestamps {
        try {
            if (needsDocker) {
                def digest = java.security.MessageDigest.getInstance('SHA-256').digest(reference.getBytes('UTF-8')).encodeHex().toString()
                lock(resource: 'xran-image-' + digest) { execute() }
            } else execute()
        } catch (org.jenkinsci.plugins.workflow.steps.FlowInterruptedException interrupted) {
            currentBuild.result = 'ABORTED'
            throw interrupted
        } catch (Exception failed) {
            currentBuild.result = 'FAILURE'
            throw failed
        } finally {
            XranStorage.release(reservationKey)
            XranCompiler.release(reservationKey)
            def record = new File(currentBuild.rawBuild.rootDir, 'xran-metadata.json')
            if (!record.exists()) {
                metadata.result = currentBuild.currentResult
                metadata.durationMillis = System.currentTimeMillis() - started
                record.text = groovy.json.JsonOutput.toJson(metadata)
            }
        }
}
