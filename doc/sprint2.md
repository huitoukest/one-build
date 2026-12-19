# Sprint 2 总览：2.1 远程 Git 接入 + INIT（本轮） / 2.2 回调与状态跟踪 + 部署时自动分支清理（顺延）

> 状态：v1.5 拆分定稿。依赖 Sprint1 完成并验收通过。
> 依据：`需求文档.md` v1.5、`req.md`、`design.md`。
> 拆分口径（唯一）：**2.1（本轮）= 远程 Git `GIT_HTTP`/`GIT_SSH` 全链路 + 初始化钩子 INIT；2.2（顺延）= 回调协议 / 任务与步骤状态跟踪增量 / 回调驱动步骤 / 部署时自动分支清理**（每次部署检查 30 日（可配置）内无提交的自动生成 `auto_xxx` 分支并自动删除，本次仅记录需求）。2.1 与 2.2 范围互斥、验收不重叠。

## 1. 迭代目标与拆分

在 Sprint1 本地 Git + 本地脚本闭环基础上：

- **2.1（本轮实施）**：支持远程 Git 仓库接入（`GIT_HTTP` http/https + TOKEN/USERNAME_PASSWORD，`GIT_SSH` + SSH_KEY），打通凭证注入、保存/编辑连通性校验、分支读取、合并临时副本、持久工作空间、普通推送全链路；新增初始化钩子 INIT（TRIGGER 任务先于自动合并与全部业务步骤执行）。
- **2.2（顺延，不在本轮编码）**：`POST /api/callback` 回调协议、任务/步骤状态跟踪增量、回调驱动步骤（SCRIPT「执行后等待回调」、为 JENKINS 复用）、部署时自动分支清理（每次部署检查 30 日（可配置）内无提交的自动生成 `auto_xxx` 分支并自动删除，本次仅记录需求）。范围与验收迁移至 `doc/sprint2.2.md`。

| 子迭代 | 范围（唯一口径） | 文档 | 实施波次 |
|---|---|---|---|
| **2.1（本轮）** | 远程 Git（HTTPS/SSH）凭证注入 / 拉取 / 分支 / 合并 / 推送 / 凭证真实测试 / 脱敏 / known_hosts / 临时材料清理 + 初始化钩子 INIT | `doc/sprint2.1.md` | W1（文档）+ W2（远程 Git）+ W3（INIT） |
| **2.2（顺延）** | 回调协议 / 状态跟踪增量 / 回调驱动步骤 / 部署时自动分支清理（含原 `sprint2.md` 这部分内容） | `doc/sprint2.2.md` | 后续 2.2 轮次（依赖 2.1 完成） |

## 2. 闭环演示

### 2.1（本轮）

接入远程仓库（HTTPS Token / 账号密码 / SSH Key）→ 保存/编辑时 `git ls-remote` 连通性校验 → 拉取远端分支 → 选分支合并推送（普通 push、非 force）→ （若配置）先执行 INIT 初始化环境 → 准备持久工作空间 → 按环境执行有序步骤 → 成功/失败；INIT 失败/超时/取消则终止，不合并、不推送、不执行步骤。

### 2.2（顺延）

触发一个「回调驱动」步骤（脚本或外部系统上报）→ 通过 `POST /api/callback` 上报 `RUNNING/SUCCESS/FAILED` → 任务与步骤状态、`externalId`、增量日志实时推进 → 成功或失败。每次部署另检查本工具自动生成的 `auto_xxx` 分支，30 日（可配置）内无提交则自动删除。详见 `doc/sprint2.2.md`。

## 3. 功能范围（需求映射）

### 2.1（本轮，需求映射）

| 模块 | 内容 | 需求章节 / REQ |
|------|------|---------|
| 远程 Git | `GIT_HTTP`/`GIT_SSH` 启用（不再“预留”）、地址格式约束（禁内嵌凭据）、凭证注入（`GIT_ASKPASS` / `GIT_SSH_COMMAND`）、临时私钥 600/清理、known_hosts、脱敏 | 4.1/4.5，REQ-2/9 |
| 项目与凭证 | 保存/编辑真实 `ls-remote` 校验、凭证测试连接真实远程、凭证兼容（TOKEN 默认 oauth2 / SSH_KEY 必绑） | 4.2/4.3，REQ-3/5 |
| 分支/合并/推送/工作空间 | 全链路认证、冲突不推送中间结果、普通 push（非 force）、`push-option` 现有配置 | 4.4/4.5，REQ-4 |
| 初始化钩子 INIT | 项目+环境单一 SCRIPT 钩子、仅 TRIGGER、先于合并与全部步骤、独立目录 + `OB_INIT_DIR`、0/非 0、超时/取消/失败中止、日志/时间线、生命周期 | 4.7.9，REQ-6/7 |
| 前端/接口/配置/测试 | 页面文案与深链、INIT 配置区、接口扩展、git/init 配置键、`FrontendContractTest` 机检 | 4.14/6/7/10，REQ-1/8/10 |

### 2.2（顺延，原 `sprint2.md` 内容迁入 `doc/sprint2.2.md`）

| 模块 | 内容 | 需求章节 |
|------|------|---------|
| 回调协议（2.2） | `POST /api/callback`、一次性令牌常量时间比较、`stepIndex` 校验、`status` 枚举、`resultCode` 映射、`detailUrl` 校验、消息追加、终态不可覆盖、进度只前进 | 4.8，REQ（2.2） |
| 状态跟踪（2.2） | `task_step` 运行态、`callback_total_steps/current_step`、`external_id`、双时间线、增量日志 `afterId` 的 2.2 增量 | 4.12/5.10/5.11 |
| 回调驱动步骤（2.2） | SCRIPT「执行后等待回调」模式，注入 `callbackUrl/callbackToken/taskId/stepIndex`；为 JENKINS 复用 | 4.7.3/4.8 |
| 自动分支清理（2.2 新增需求记录） | 每次部署时检查本工具自动生成的目标分支 `auto_xxx`（默认前缀 `auto_merge/`，以 `one-build.merge.branch-prefix` 为准）是否在 30 日（可配置，默认 30）内有提交，无提交则自动删除；不处理非本工具生成分支；本次仅记录需求 | 4.11（补充；与定时清理关系待 2.2 设计确认） |

## 4. 关键设计要点

- 2.1 凭证注入：git 进程环境注入 `GIT_ASKPASS`（HTTP）或 `GIT_SSH_COMMAND` + 临时私钥（权限 600、用后删除，SSH known_hosts 默认 `accept-new`）；临时材料每次唯一命名、异常/取消路径清理、全链路脱敏。
- 2.1 INIT：挂「项目 + 环境」`trigger_config` 的单一 SCRIPT 钩子；仅 TRIGGER 任务、先于自动合并与全部步骤；退出码 0 成功/非 0 立即失败（无轮询）；独立目录 `<home>/init/<projectId>/<environmentId>/` 与 `OB_INIT_DIR`；`task_step(step_index=-1, step_type=INIT)`、`task_log(step_index=-1, step=INIT)`；`INITIALIZING/INIT`、`failed_stage=INIT`；不计入业务步骤总数（为 2.2 兼容保留 0 基业务步骤序号）。
- 2.2 回调令牌：任务创建时生成一次性随机令牌，仅下发对应 JENKINS/回调步骤；比较用 `MessageDigest.isEqual`（见 `doc/sprint2.2.md`）。
- 2.2 幂等：同一 `stepIndex` 的进度只前进不回退；终态任务回调只追加日志（见 `doc/sprint2.2.md`）。

## 5. 不在本迭代

- **2.1 不做（写入 gaps/后续迭代）**：回调协议、回调令牌、回调幂等/终态不可覆盖；回调驱动 SCRIPT 模式、JENKINS/HTTP 步骤（2.2/Sprint3）；任务/步骤状态跟踪 2.2 增量；`${secret.NAME}` 密钥引用（Sprint3）；新 Maven 依赖；改 `push-option` 默认值/强制 `[skip ci]`；代理/自定义 CA/跳过 TLS 校验；真实公网/SSH 服务器自动化验证；修改原原型 `doc/pencil/on-build.epgz`。
- **2.2 不在本轮 2.1 编码**：回调通道与状态跟踪增量、部署时自动分支清理（见 `doc/sprint2.2.md`）。
- Sprint3/Sprint4 范围见 `doc/sprint3.md`、`doc/sprint4.md`（HTTP/JENKINS 步骤、部署后验证、撤销、清理、用户/审计、SVN 等）。

## 6. 验收（对应需求 10.x / `req.md`）

- 2.1 验收以 `doc/需求文档.md §10.9`（REQ-1..10 映射）与 `doc/sprint2.1.md` 为准：远程 HTTPS/SSH 接入与凭证测试、分支/合并/推送/工作空间全链路、INIT 顺序/失败/超时/取消/时间线、`FrontendContractTest` 通过。
- 2.2 验收（`doc/sprint2.md` 原条目）迁移至 `doc/sprint2.2.md`，不在本轮 2.1 范围：10.5#26（回调推进步骤与日志，最后一步成功→成功）、10.3#16（JENKINS 回调驱动）、回调幂等/终态不可覆盖/令牌校验 401/403。
- 远程 Git 拉取/合并/推送相关条目按 2.1 新契约执行（10.2 远程仓库场景），不再写“预留/顺延”。

## 7. 前置与风险

- 前置：Sprint1 的任务/状态机/日志/项目锁/步骤执行框架可复用；W0.5（Pencil 原型 + PRD）与 W1 文档评审通过后才允许进入 W2/W3 编码。
- 风险：SSH known_hosts 与私钥权限跨平台差异；远程失败分类与脱敏；INIT 与合并/工作空间顺序、超时/取消残留进程；2.2 回调乱序/重复与 `callback-base-url` 内网可达性（2.2 阶段）。
