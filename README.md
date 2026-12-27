# X-RAN-CLOUD / X-CN-CLOUD / X-TUE-CLOUD Jenkins 构建平台

使用官方 Jenkins Helm chart 部署 Controller，按需创建 Ubuntu 22.04 编译 Pod。
支持 X-RAN-CLOUD 服务包、镜像、xcn 发布包及 XTUE-CLOUD 服务包，支持分支/tag/commit、实名构建记录和下载，并交付可搬入内网的离线目录。

## 默认行为

| 项目 | 默认值 |
|---|---|
| 构建入口 | Jenkins → X-RAN-CLOUD / X-CN-CLOUD / X-TUE-CLOUD → Build with Parameters |
| 登录 | 个人本地账号，匿名不可查看和下载 |
| 并发 | 全部项目合计最多 6 个；同镜像同标签 / xcn 同 app 版本先等待标签锁，再申请槽位 |
| 每个构建 Pod 总上限 | 4 CPU、8GiB 内存、20GiB 临时存储 |
| 编译镜像 | `192.168.10.35/xnet/xran-compile:latest`，每次构建可填写其他版本 |
| 编译镜像拉取策略 | `Always`，可选 `IfNotPresent` / `Never` |
| 数据 PVC | 独立 local-path，声明 250Gi，Retain，卸载保留 |
| Git 缓存 | 独立 PVC，完整分支/tag 增量更新；所有项目合计预算 20GiB，管理员网页可调 |
| 历史产物 | 不按天数、次数或固定总容量淘汰 |
| 清理 | 空间不足时删除最早完成、未标记保留的产物 |
| 定时磁盘维护 | 每两小时一次；启动时及构建、归档前另检查 |
| 最低余量 | 50GiB 与实际文件系统总容量 10% 中的较大值 |
| 提示 | 管理员首页摘要、构建日志、storage-maintenance 和持久清理审计 |

local-path 的容量声明不是实际配额。20Gi 临时空间不会预先占满；源码、中间文件、Docker 层、
导出 tar 和日志共同计入 Pod 上限，持久化归档另计。六个构建 Pod 总上限为 24 CPU/48GiB/120GiB，
实际调度受节点资源约束。管理员在 **Manage Jenkins → 系统配置 → 构建平台设置** 调整并发、三类 Pod 资源、默认编译环境、超时和磁盘下限，保存后新入场构建立即生效。详情见 [构建平台设置](docs/platform-settings.md)；[config/site.yaml](config/site.yaml) 负责首次默认值及基础设施配置。

Git 缓存的存储、清理、独立工作副本及内网升级见 [Git 本地缓存](docs/git-cache.md)。本功能只需升级 Controller 和部署配置，现有编译镜像可以继续使用。

## 当前环境安装

需要可访问集群的 kubeconfig、Docker、Python 3/PyYAML 和 make。

```bash
sudo apt-get update
sudo apt-get install -y python3 python3-yaml make git curl
cd /home/xiazhangtao/code/jenkensTest
make prepare
make images
make import-images
make deploy
```

首次准备依赖需要联网及可用代理，准备容器默认使用主机网络；实际 SDK Docker 构建始终使用 `--network none`。
下载缓存位于 `.cache/`，运行凭据位于 `.state/`，均不提交 Git。编译源码以校验归档及分片放在 `vendor/compile/`。
业务源码目录可通过 `make images XCN_SOURCE=/路径/ICT_CN` 指定。已有发布任务升级时原地迁移到 `xcn`，保留历史编号和归档。

## 一键制作编译镜像

```bash
make compile-image
make compile-image IMAGE_NAME=192.168.10.35/xnet/xran-compile IMAGE_TAG=26.11.05
make push-compile-image IMAGE_NAME=192.168.10.35/xnet/xran-compile IMAGE_TAG=26.11.05
```

默认镜像为 `192.168.10.35/xnet/xran-compile:latest`。支持 `BUILD_JOBS=4`、
`APT_SOURCES=config/sources.intranet.list` 和 `OFFLINE=1`；推送前按实际仓库执行 `docker login`。
镜像及校验清单导出到 `dist/transfer/03-generated-images/compiler/`。详细依赖、离线重建和镜像兼容要求见 [编译镜像说明](docs/compile-image.md)。

默认入口 `http://10.2.0.119:32080/`，可通过 jenkinsUrl 修改。初始账号为 admin、builder1、builder2，
随机密码保存于 `.state/jenkins/users.json`（0600）。通过 **Manage Jenkins → Users → Create User** 创建正式个人账号，登录后自动获得普通构建权限；
验收账号可在交付后停用。普通账号没有任务配置、脚本控制台和流水线重放权限。
`storage-maintenance` 及首页 CI/清理提示仅管理员可见；普通账号默认可使用三个业务项目，自动磁盘维护照常运行。
管理员可在“构建平台设置”分别限制业务项目为仅管理员可见，取消时恢复原项目授权。

## 使用

以下为 X-RAN-CLOUD。xcn 独立入口、版本日期、管理员离线模式配置、四个产物及资源配置见 [xcn 发布构建](docs/xcn.md)。

1. 填写公共参数 COMPILER_IMAGE，选择 COMPILER_IMAGE_PULL_POLICY；分别默认为上述编译镜像和 Always。
2. 选择 BUILD_KIND=service 或 image。
3. 选择 REF_TYPE=branch/tag/commit，输入 GIT_REF，短 SHA 必须唯一。可在 CHERRY_PICKS 中按顺序追加 Gerrit 补丁集或 Git 提交，留空只构建基线。
4. 服务模式显示 SERVICE_TARGET（单个服务或 services_all）；镜像模式显示 IMAGE_TARGET 和 IMAGE_TAG。all 已取消。
5. 在该次构建的 Artifacts 下载文件，核对 SHA256SUMS 和 metadata.json。

摘要显示构建人、时间、引用、完整 commit 和所选编译镜像；元数据另含实际编译镜像 ID、拉取策略、耗时、产出镜像 ID/推送结果、大小和 SHA256。
镜像已导出但 push 失败时，构建失败且保留有效 tar。下载按构建号隔离，同名包不互相覆盖。
旧版脚本仅生成 Docker 镜像而未出 tar 时，流水线会从本次 Pod 的 DinD 自动导出；完整镜像名和 tag 必须与站点配置一致。
管理员在构建详情点击 **Keep this build forever** 可保护版本。

切换 BUILD_KIND 会立即隐藏无关字段并保留此前输入，Git 和编译镜像参数始终显示。
联动脚本随 Controller 镜像提供，离线可用；API 调用参数保持一致，流水线只读取当前构建类型需要的字段。
构建详情的只读 `Parameters` 页面也按该次 BUILD_KIND 筛选，包括已有历史构建；分支/tag/commit 字段保留显示。

模拟项目位于 ../X-RAN-CLOUD，提供 main、demo/feature、demo-v1.0.0 和历史 commit。
另提供带注释的 demo-v1.0.0-annotated tag。
镜像脚本实际执行编译、build、save、push；演示模式使用独立 Registry 和只读 Git 镜像。
更新模拟源码后重新构建/导入 demo 镜像并重启 xran-demo Deployment，刷新内网模拟 Git。

### 混合选择 Gerrit 补丁集和跨分支提交

所有业务项目（X-RAN-CLOUD 服务和镜像、X-CN-CLOUD 发布、X-TUE-CLOUD 及新增项目）共用可选参数 `CHERRY_PICKS`。留空只构建基线。每个项目可从同一仓库的可读分支中选取已推送的提交，无需为每条提交创建 Gerrit 变更。

| 参数 | 示例 | 含义 |
| --- | --- | --- |
| REF_TYPE | `branch` | 以检出时的分支头为基线。固定版本建议选 `commit` |
| GIT_REF | `main` | 选择 commit 时填基线完整 SHA |
| CHERRY_PICKS | `5215/2 b222222 5217/3` | 先应用变更 5215 的第 2 个补丁集，再应用提交 b222222，最后应用变更 5217 的第 3 个补丁集 |

条目用空格分隔。Gerrit 支持数字变更号/补丁集号和完整引用（如 `refs/changes/45/12345/2`）。
Git SHA 支持 7–40 位十六进制，短 SHA 必须唯一。工作副本已包含远端分支和标签历史，缺少完整 SHA 时会尝试向原仓库单独拉取，能否成功取决于服务端权限。
只应用选中提交的修改，依赖项请放在前面。仅保存在开发者电脑上的提交无法读取。Jenkins 不检查评审状态或目标分支。
只选择可信修改，构建会执行其中的脚本，镜像任务仍会推送，建议使用独立测试标签。

重复选择同一 Gerrit 变更或同一源提交、引用无效、合并提交、已集成、空提交或冲突均会终止构建。冲突时控制台列出文件。
成功后 `metadata.json` 的 `baseCommit` 是基线，`cherryPicks` 逐项记录序号 `order`、类型 `type`、原始输入 `input`、引用 `ref`、源 SHA `sourceCommit` 和本步生成的 SHA `commit`。顶层 `commit` 是实际编译的临时提交。
Jenkins 不向 Git 推送集成结果。复建时选择 `REF_TYPE=commit`，以 `baseCommit` 为基线，按原顺序填写 Gerrit 补丁集引用和 Git 提交的完整 `sourceCommit`，确保这些对象仍可读取。

已有部署请按[升级 Jenkins](docs/formal-build-upgrade.md#升级-jenkins)更新 Controller 和运行脚本，无需新增 Gerrit 插件。

## 验证与迁移

```bash
make test
make transfer-deps
make transfer-code
# 已有内网代码时，仅生成该基线以来的代码补丁：
make transfer-code BASE_COMMIT=内网当前提交
```

搬运统一使用 `dist/transfer/`：`01-dependencies` 是首次或依赖变化时才需要的外部输入，
`02-code` 是日常代码更新，`03-generated-images` 是可选的自建镜像成品。
准备在内网自行制作编译镜像时，无需拷贝成品。先带入依赖清单，用 `make transfer-check TRANSFER_MANIFEST=/路径/MANIFEST.json`
检查已有文件，只拷缺少或变化的包。具体目录、清单和内网重建命令见 [分类搬运](docs/transfer.md)。

`make verify SITE=/路径/验收站点.yaml` 会提交真实构建并测试并发和清理。
完整回归使用 `make verify-release SITE=.state/reliability-site.yaml VERIFY_APT_MIRROR=http://软件源/ubuntu`，
包含独立实例、真实业务编译、故障/恢复和至少 30 分钟持续负载；准备步骤及证据说明见 [可靠性验收](docs/reliability.md)。
磁盘压力测试要求独立验收实例的配置包含 `verificationInstance: true`；日常仅验证功能可执行 `python3 tests/verify.py --quick`。
两项目共享资源的专用验证为 `python3 tests/verify-shared.py --site /路径/验收站点.yaml`，同样只允许独立实例。
`make bundle` 保留为完整快照的兼容命令，包含预编译镜像；日常更新使用分类包，不包含运行密码和 SSH 私钥。
内网两个 Gerrit 地址已提供在 [站点示例](config/site.intranet.yaml)，`ICT_CN` 的外层仓库名不影响 xcn 构建路径。
内网首次部署、可选 SDK 重建及迁移已有历史见 [离线迁移](docs/offline.md)；仅复制 Git 仓库不足以离线启动。

- [离线迁移](docs/offline.md)
- [分类搬运和避免重复拷贝](docs/transfer.md)
- [运维与备份恢复](docs/operations.md)
- [验证结果](docs/validation.md)
- [完整回归与持续构建验收](docs/reliability.md)

X-RAN-CLOUD 使用模拟仓库验收；xcn 使用验收脚本默认的发布开发分支，未改动业务源码或 main。
X-RAN-CLOUD 的真实服务清单、依赖、FROM 镜像和 Registry 路径须按内网项目补充。
业务仓库无需新增 Jenkinsfile，保持原构建脚本接口。

依据：[Jenkins Kubernetes](https://www.jenkins.io/doc/book/installing/kubernetes/)、
[官方 Helm chart](https://github.com/jenkinsci/helm-charts)、
[离线安装](https://www.jenkins.io/doc/book/installing/offline/)、
[local-path 容量说明](https://github.com/rancher/local-path-provisioner#cons)。

XTUE-CLOUD 的两个服务目标、统一项目规则、依赖维护和升级说明见 [XTUE 与项目扩展](docs/xtue.md)。
