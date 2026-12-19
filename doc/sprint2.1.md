# Sprint 2.1 实施计划：远程 Git 接入（HTTPS + SSH）+ 初始化钩子 INIT

> 状态：本轮实施范围（唯一口径）。依赖 Sprint1 验收通过、W0.5（Pencil 原型 + PRD）与 W1 文档评审通过。
> 依据：`需求文档.md` v1.5、`req.md`（REQ-1..10）、`design.md`、`sprint2.md`（总览）。
> 边界：2.1 = 远程 Git `GIT_HTTP`/`GIT_SSH` 全链路 + INIT；回调协议 / 状态跟踪增量 / 回调驱动步骤属 2.2（`doc/sprint2.2.md`），不在本轮。
> 后续注记（20261219-unified-steps）：2.1 的「初始化钩子 INIT」单一 SCRIPT 钩子已升级为统一步骤模型的**类型 1 预处理步骤**（可多个、统一 CRUD/0 基序号），旧 `/init` API/表/`step_index=-1` 已移除并迁移；本文历史内容保留，现行口径见 `doc/需求文档.md` v1.7、`doc/sprint2.3.md`。

## 1. 迭代目标

在 Sprint1 本地 Git + 本地脚本闭环基础上，把远程 Git 仓库类型从“预留”转为可用，并新增初始化钩子 INIT：

1. `project.repo_type ∈ {GIT_HTTP, GIT_SSH}` 真正可用：凭证注入、保存/编辑连通性校验、凭证真实测试、分支读取、合并临时副本、持久工作空间、普通推送全链路；HTTPS 覆盖 `TOKEN`/`USERNAME_PASSWORD`，SSH 覆盖 `SSH_KEY`。
2. 远程操作安全：临时认证材料唯一命名/最小权限/异常路径清理，日志/异常/任务错误/接口响应全链路脱敏，跨平台（Windows/Linux）兼容。
3. 新增 INIT：挂「项目 + 环境」触发配置的单一 SCRIPT 钩子，TRIGGER 任务在系统自动合并与全部业务步骤之前执行，具备超时/取消/失败中止/日志/时间线/启动恢复语义。
4. 前端、接口、DB、配置、文档同步；保持 Sprint1 现有测试与行为不回归；每个功能校验通过后允许本地 commit（不 push）。

## 2. 闭环演示

接入远程仓库（HTTPS Token / 账号密码 / SSH Key）→ 项目保存/编辑时 `git ls-remote` 连通性校验（失败不落库、原因脱敏）→ 凭证测试连接真实远程 → 拉取远端分支列表 → 选分支合并到目标分支并普通推送（非 force）→ （若配置）先执行 INIT（写标记文件 / 从远程拉取初始化数据到 `OB_INIT_DIR`）→ 准备持久工作空间 → 按环境执行有序步骤 → 成功/失败。

INIT 分支：INIT 失败/超时/取消 → 任务对应终态（`failed_stage=INIT`），不合并、不推送、不执行业务步骤；INIT 成功后再进入合并，合并冲突则 `CONFLICT`（证明 INIT 先于合并）。

## 3. 功能范围（需求映射）

| 模块 | 内容 | 需求章节 / REQ |
|------|------|---------|
| 远程 Git 凭证注入 | `GIT_HTTP`：`GIT_ASKPASS` + 临时凭据文件 + 禁用 credential helper + `GIT_TERMINAL_PROMPT=0`；`GIT_SSH`：`GIT_SSH_COMMAND` + 临时私钥 600 + known_hosts（`accept-new`/`strict`）；临时目录 `<home>/tmp/git-auth-<uuid>` 并发隔离、`finally`/异常/取消清理、秘密集合精确擦除；`FILE_PATH` 行为不变（不解密凭证） | 4.1/4.7.6，REQ-2 |
| 项目地址与校验 | 地址格式约束（HTTP 仅 http/https 且禁内嵌凭据，SSH 仅 ssh:// 或 SCP 风格且禁本地路径）；凭证兼容（SSH 必绑 SSH_KEY、HTTP 可空或 TOKEN/USERNAME_PASSWORD、TOKEN 默认 oauth2）；`POST/PUT /api/projects` 远程真实校验、失败 400 不落库；`POST /api/projects/validate` 扩展 `repoType`/`credentialId`（缺省 FILE_PATH） | 4.3，REQ-3 |
| 分支/合并/推送/工作空间 | bare `<home>/repos/<projectId>.git` 与 for-each-ref 口径不变；全链路认证；普通 `git push origin <target>`（禁止 `--force`/`-f`）；`push-option` 非空追加 `-o <value>`（默认 `""` 不擅改）；冲突检测/中止/不推送中间结果不变；`clean -fd` 不加 `-x`；取消/超时透传 deadline 并杀进程；失败分类脱敏 | 4.4/4.5，REQ-4 |
| 凭证测试连接 | `POST /api/credentials/{id}/test` 可选 body `{repoUrl, repoType}`；有远程引用项目（id 升序取首个未删除）执行 `git ls-remote`，无上下文回退本地校验；成功/失败回写 `last_tested_at`/`last_test_result`（脱敏/截断 255）；凭证不存在 404、类型不匹配明确失败、`message` 返回不抛 5xx | 4.2，REQ-5 |
| 初始化钩子 INIT | 表 `trigger_init_hook`（trigger_config_id 唯一、DDL 幂等）；三接口 `GET/PUT/DELETE /api/trigger-configs/{id}/init` + `GET /api/trigger-configs` 附 `init`；字段 enabled/name/command/shell/workdir/env/timeoutSeconds；仅 TRIGGER、先于合并/工作空间/全部步骤；独立目录 `<home>/init/<projectId>/<environmentId>/` + `OB_INIT_DIR`；退出码 0/非 0（无轮询）；`INITIALIZING/INIT`、`failed_stage=INIT`、`task_step(step_index=-1, step_type=INIT)`、`task_log(step_index=-1, step=INIT)`；超时/取消/失败中止/日志/时间线/启动恢复；复制/删除/回收站/彻底清理；不计入业务步骤总数 | 4.7.9/5.15，REQ-6/7 |
| 前端与文档 | 项目表单远程类型启用去“预留”、凭证页真实测试结果、步骤页 INIT 配置区、任务/日志页 INIT 时间线与 `stepIndex=-1` 过滤、深链 `#/logs/{taskId}?step=-1`；无 CDN/构建链；`FrontendContractTest` 机检；PRD/Sprint/README 文档同步 | 4.14/6/7/10，REQ-1/8 |
| 安全与回归 | `SecretScrubber` 精确擦除 + `Masking`；临时私钥 600、known_hosts 默认 accept-new、不提供跳过校验开关；不新增 Maven 依赖；现有测试不回归、仅更新受新契约影响的用例；本地 commit 不 push | 8/9/11/12，REQ-9/10 |

## 4. 关键设计要点

- Git 实现继续用 git CLI（`ProcessBuilder`），不引入 JGit/SSH 库；HTTPS 用 askpass 不把 token 放 URL/命令行；SSH 用 `GIT_SSH_COMMAND` + 临时私钥 600 + known_hosts 会话副本 + 合并锁。
- `GitCommandRunner` 新增 `taskId + cancelCheck + deadlineMillis + extraEnv` overload，旧重载保持兼容；认证 env 覆盖基础 env，不记录 env/命令中的秘密。
- 状态机：`PENDING → INITIALIZING(INIT) → MERGING → [PUSHING] → PREPARING → EXECUTING → SUCCESS`；未配置/停用 INIT 时流程与旧版完全一致。
- INIT 复用 `ScriptExecutor.runOnce` + OS shell；`workdir` 经 `PathGuard` 限在 INIT 目录；`OB_INIT_DIR` 始终注入（业务步骤可用 `test -f` 判断）；INIT 自定义 env 最后覆盖。
- `step_total`/`step_current` 仅统计业务步骤（自动合并计 1 步），INIT 不计入；为 2.2 兼容保留业务步骤 0 基序号。
- 临时材料生命周期绑定一次逻辑操作（单次 ls-remote / 整个 merge / 整个 workspace prepare / 单次凭证测试），`try-with-resources` 保证 `close()` 清理。

## 5. 不在本迭代（2.1 不做）

- 回调协议 `POST /api/callback`、回调令牌/幂等/终态不可覆盖、回调驱动 SCRIPT 模式、JENKINS/HTTP 步骤（2.2 / Sprint3）。
- 任务/步骤状态跟踪 2.2 增量（`callback_total_steps/current_step` 的真实回调推进）。
- `${secret.NAME}` 步骤/INIT 密钥引用（顺延 Sprint3）；新 Maven 依赖；改 `push-option` 默认值/强制 `[skip ci]`；代理/自定义 CA/跳过 TLS 校验。
- 真实公网 Git / SSH 服务器自动化验证（自动化用本地 smart-HTTP / fake-ssh 夹具；真实远端为人工门控可选验证）；修改原原型 `doc/pencil/on-build.epgz`（仅改副本 `on-build-sprint2.1.epgz`）。
- Sprint3/4 能力（部署后验证、撤销、强制取消+审计、清理、用户管理、SVN）见 `doc/sprint3.md`、`doc/sprint4.md`。

## 6. 验收映射（映射 `需求文档.md §10.9` / `req.md`）

- REQ-1：2.1/2.2 拆分与文档同步；`FrontendContractTest.documentConstraintsSynchronized` 通过。
- REQ-2/9：HTTPS/SSH 凭证注入与临时材料清理、脱敏、无新依赖（本地 smart-HTTP 夹具 + 单测）。
- REQ-3/5：项目保存/编辑远程校验、validate 扩展、凭证测试真实远程 + 本地回退、错误不落库、类型不兼容。
- REQ-4：分支/合并/普通推送（非 force）/工作空间全链路认证、失败分类、取消/超时中断、`push-option` 含 `-o`。
- REQ-6/7：INIT CRUD/校验/copy/delete/purge、执行顺序/失败/超时/取消/冲突/停用、日志/时间线/恢复、`step_index=-1`、不计入步骤总数。
- REQ-8：前端页面/URL/展示与静态契约（远程类型启用、INIT 配置区、`INITIALIZING`、`step=-1`、无 CDN/构建链）。
- REQ-10：`mvn test` 全绿（退出码 0、0 failures/errors）、既有测试不回归、每功能校验通过后本地 commit（不 push、repo-local noreply 身份）。

## 7. 前置与风险

- 前置：Sprint1 框架可复用；W0.5 原型 + PRD 评审通过（评审前不得进入 W2/W3 编码）；W2 与 W3 共享 `AppProperties`、`application.yml`、`projects.js`，串行执行不并行。
- 风险：Windows `GIT_ASKPASS`/`GIT_SSH_COMMAND` 路径/引号/ACL 差异；Git/OpenSSH 版本差异（`GIT_CONFIG_COUNT`/`accept-new`）；认证秘密泄露；临时目录残留；INIT 与合并/工作空间顺序与目录污染；INIT 超时/取消残留子进程与锁。缓解与回滚见 `需求文档.md §12`、`design.md §15`。
