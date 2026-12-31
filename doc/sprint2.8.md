# Sprint 2.8：2.x 收口硬化（需求已对齐并实现）

> 状态：**需求已对齐（2026-12-31，用户确认，含当日追加的并发/队列策略与环境仅管理员可见/可部署需求）；已实现并通过自动化测试与浏览器 E2E、独立验收复审通过（2026-12-31，PASS WITH NOTES，无阻塞项）**（初轮 1 项 P1 与若干 P2 已修复并通过最终回归）。
> 依据：`doc/需求文档.md` v1.19、`doc/sprint2.md`、`doc/sprint2.7.md`、`doc/开发规范.md` §16。
> 依赖：Sprint 2.3 统一步骤模型与项目锁、Sprint 2.4 清理/保留与审计、Sprint 2.5 触发规则/令牌/Webhook/开放 API、Sprint 2.6 SVN 全链路、Sprint 2.7 三级角色与资源归属（Schema v7）。

## 1. 迭代目标

完成 2.x 独立闭环的参数化触发、失败工作空间保留清理、项目级互斥与按项目 FIFO 队列、环境可见性收口及 2.4–2.7 联动回归：统一手动/自动触发参数校验与脱敏，落地 `keep-on-failure-days` 定时清理，按用户确认口径实现入口级互斥与排队，补齐 `environment.admin_only` 仅管理员可见/可部署（Schema v8），并修复 2.x 收口审计发现的问题、同步文档与原型。

## 2. 功能点（已确认口径）

### 2.1 参数化手动触发/触发参数

- `POST /api/trigger-tasks` 新增可选 `params`（JSON 对象，规范化原文上限 8192 字符；数组/非对象/非法 JSON/超长返回 400）；手动任务 `triggerSource=MANUAL`、`triggerActor=当前用户`。
- `merge_task.trigger_params` 存规范化 JSON 对象原文并注入步骤环境变量 `OB_TRIGGER_PARAMS`；任务视图/列表 API `triggerParams` 返回递归脱敏 JSON **字符串**（敏感键 `password`/`passwd`/`pwd`/`secret`/`token`/`api-key`/`access-key`/`private-key`/`authorization`/`credential` 的值统一替换 `******`）；`Masking` 增强 JSON 敏感键脱敏，日志/审计/触发历史摘要不泄露原文。
- Webhook generic/开放 API/SVN 触发参数统一校验：开放 API/Webhook 非法 `params` 400 并记触发历史 `ERROR`；SVN `params` 统一规范化。
- 项目页部署区新增 `#pjParamsToggle/#pjParamsPanel/#pjTriggerParams/#pjParamsError/#pjParamsClear` 折叠面板：默认隐藏、不阻断一键部署；非法 JSON 阻止提交并提示；切换项目清空；任务详情展示触发者、脱敏触发参数与排队位置。

### 2.2 `keep-on-failure-days` 失败工作空间保留清理

- 配置 `one-build.workspace.keep-on-failure-days` 默认 `3`（天），`0`（或 ≤0）关闭/永久保留；`one-build.workspace.cleanup-cron` 默认 `0 0 4 * * *`，调度时区 `one-build.scheduler.timezone`。
- `WorkspaceRetentionService` + `WorkspaceRetentionCleaner` 每日定时清理：仅 `FAILED/TIMEOUT/CONFLICT`（`CANCELLED`/`INTERRUPTED`/`SUCCESS`/`MERGED` 不清理）且为项目最近一条任务、完成时间超期、项目未删除且不忙碌。
- 仅清理远程 Git/SVN 当前持久工作空间 `<workspaceRoot>/<projectId>_<cleanName20>`；`FILE_PATH` 源目录永不删除；路径保护/符号链接防护、缺失目录幂等、逐项目失败隔离。
- 写应用日志与 `system/CLEANUP/WORKSPACE` 审计（仅记录目录名，不写完整绝对路径）。

### 2.3 并发/队列策略（用户 2026-12-31 确认）

> 用户确认原文口径：**项目级互斥；入口=项目+环境（不含分支；纯 MERGE 环境视为空）；同入口已有活跃任务（QUEUED/运行中）→409 `PROJECT_BUSY`（int code 4001，message「项目正在部署，请勿重复触发」；事件/自动触发记 `BUSY_SKIPPED`）；不同入口→按项目 FIFO 队列 `QUEUED`（任务状态新增 QUEUED 排队中）；手动/自动（Webhook/开放 API/Cron/SVN/规则立即执行）与 MERGE 统一；队列上限 `one-build.task.project-queue-limit` 默认 20，超限 409 `PROJECT_QUEUE_FULL`（int code 4014）；排队任务可取消（`CANCELLED`「已取消（排队中）」不影响运行任务）与强制取消（FORCE_CANCEL 审计）；同入口去重；重启恢复非 QUEUED 非终态转 INTERRUPTED，QUEUED 保留并由 `resumeQueuedTasks()` 恢复调度；定时重试 `queue-retry-millis` 默认 2000；线程池配置 `one-build.task.core-pool-size=2`/`max-pool-size=8`/`queue-capacity=200`，线程池拒绝回退 QUEUED 并释放锁；`ProjectService.availability` 返回 busy/taskId/operator/startedAt/environmentId/status/queuedCount/queued[]；项目页 QUEUED 进度/`#pjQueueInfo` 队列展示，任务页 QUEUED 徽标/排队位置；RESULT_GROUPS.RUNNING 含 QUEUED。**

### 2.4 环境仅管理员可见/可部署（2026-12-31 追加需求）

- `environment.admin_only BOOLEAN NOT NULL DEFAULT FALSE`（Schema v8 幂等迁移；`DatabaseInitializer` v8 校验/回填/默认值/NOT NULL/版本 8；`schema.sql` 建表与 `ALTER IF NOT EXISTS`）。
- 环境 API 请求/响应含 `adminOnly`（create 缺省 false，update null 保留现值）；环境管理页表单 `#evAdminOnly` 复选框 + 列表「仅管理员」徽标；项目页管理员 chip 追加「（仅管理员）」，普通用户界面由后端过滤隐藏。
- 权限：`SUPER_ADMIN`/系统全量可见可管；`ADMIN` 维持 2.7 仅本人归属环境（含本人归属 `adminOnly`）；`USER` 不可见/不可部署 `adminOnly` 环境：`deploy-environments` 过滤、`deployment-context` 当前环境指针回退可见环境、`selection`/`last-success`/`operators`/`current-environment` 写操作 403、手动触发 403「仅管理员可部署该环境」、任务列表过滤其任务、任务详情/日志/取消 403。
- 独立验收初轮 P1 修复：`ProjectService.availability()` 与 `view(project).queuedCount` 按 `canAccessTaskEnvironment` 过滤当前用户不可见环境的活跃/排队任务与占用明细；USER 不获取 `adminOnly` 环境的 `taskId`/`operator`/`environmentId`/`environmentName`/`status`/`queued[]`（`Sprint28AdminOnlyEnvironmentIntegrationTest.availabilityAndProjectViewHideAdminOnlyQueueAndRunningTasks` 等 4 tests、E2E 39 PASS 覆盖）。
- 管理员配置的自动化规则/Webhook/开放 API/SVN 等系统上下文（未登录/system）仍允许执行；普通用户对公共环境既有权限保持。

### 2.5 2.x 收口回归与验收

- 2.8 收口审计修复：P1-1 普通管理员禁止未绑定项目触发规则（403）且历史未绑定规则匹配按归属过滤；P1-2 项目/环境移交同步作用域触发令牌归属并审计、`transferToken` 校验作用域归属、`effectiveTokens` 过滤跨归属令牌；P1-3 SVN hook 仅连续修订推进 `svn_last_revision` 且重复投递不推进（避免漏修订）；P1-4 SVN changedPath 含 `,`/`?` 等合法字符时匹配使用宽松比较不 400/不卡轮询（用户输入路径仍严格校验）；P2-5 Webhook 已解析项目后的 auto_merge/未知事件/UNMATCHED 早退分支先完成平台验签/令牌校验，失败 401/403 + `SIGNATURE_FAILED`；P2-6 `TriggerScheduler` reload 先查询成功再替换旧调度，查询异常保留旧调度；P2-7 归属引用检查系统 `owner=0` 引用也按跨归属冲突处理；P2-9 验证响应摘要截断 500 字符。
- 测试临时目录固定项目 `.code/tmp/surefire`：新增 `.mvn/jvm.config`（`-Djava.io.tmpdir=.code/tmp/surefire`）+ `pom.xml` surefire `<argLine>-Djava.io.tmpdir=${project.basedir}/.code/tmp/surefire</argLine>`，在项目根直接 `mvn -q clean test`（Windows cmd 自动读取 `.mvn/jvm.config`，无需 `MAVEN_OPTS`），测试临时文件落在项目 `.code/tmp/surefire`，不写系统临时目录、避免 surefirebooter jar 被安全软件告警。
- 全量 `mvn test`、前端静态契约 `FrontendContractTest`、全部 JS `node --check`、浏览器 E2E（收口新场景 + 2.7 边界回归 + 5 分辨率）、文档与原型同步、独立验收。

## 3. 验收要点

- 按 `doc/需求文档.md` §10.14（映射 REQ-1..5）与 §12 验收：参数化手动触发/参数注入与脱敏、`keep-on-failure-days` 定时清理、并发/队列策略、环境 `adminOnly` 可见性与权限、2.8 收口审计修复、2.x 全功能闭环走查、文档与实现一致、全量测试与 E2E 通过；独立验收复审通过（2026-12-31，PASS WITH NOTES，无阻塞项）。
- 自动化与 E2E 证据见 §6；未覆盖项见 §7（不按通过计）。

## 4. 不在本迭代

- Sprint 3.x：HTTP/JENKINS 步骤、回调协议/状态跟踪/回调驱动步骤、验证增强（SCRIPT 验证/复杂判定/`REVERIFY`）、远程 SSH 部署、`${secret.NAME}`、外部通知、自定义脚本触发（返回 `true` 才触发构建）、Git 分支创建/删除事件。
- 不新增主 tab（保持 9 主 tab）；不新增第三方依赖（如需新增先确认）；不做细粒度权限点矩阵。

## 5. 详细设计摘要

### 5.1 Schema v8 与数据模型

- `environment.admin_only BOOLEAN DEFAULT FALSE NOT NULL`：`schema.sql` 建表列 + `ALTER TABLE environment ADD COLUMN IF NOT EXISTS admin_only BOOLEAN DEFAULT FALSE NOT NULL`；`DatabaseInitializer.migrateToV8` 校验列、NULL 回填 `false`、设 `DEFAULT FALSE`/`NOT NULL`、写 `schema_version=8`，双跑幂等、失败回滚不置版本。
- `merge_task.trigger_params CLOB`：存规范化 JSON 对象原文（≤8192 字符），用于 `OB_TRIGGER_PARAMS` 注入；视图/列表 `triggerParams` 为递归脱敏 JSON 字符串。
- 任务状态新增 `QUEUED`（`status VARCHAR(16)` 既有列）；`ACTIVE_STATUSES` 含 `QUEUED`，`RUNNING_STATUSES` 不含 `QUEUED`，`RESULT_GROUPS.RUNNING` 含 `QUEUED`。

### 5.2 队列状态机与接口

```text
同入口活跃任务（QUEUED / 运行中）──► 409 PROJECT_BUSY (4001) 「项目正在部署，请勿重复触发」
                                    └─ 事件/自动触发记 BUSY_SKIPPED
不同入口且项目忙碌 ──► QUEUED（FIFO，上限 project-queue-limit=20；超限 409 PROJECT_QUEUE_FULL / 4014）
                          ├─ 取消/强制取消 → CANCELLED「已取消（排队中）」（不影响运行任务）
                          └─ 当前任务终态释放锁 → TaskTerminalEvent / dispatchNext / retryQueued(2000ms) → PENDING
线程池拒绝 ──► 回退 QUEUED 并释放该任务项目锁
启动恢复 ──► 非 QUEUED 非终态 → INTERRUPTED 并清锁；QUEUED 保留并由 resumeQueuedTasks() 恢复调度
```

- `TaskQueueService.submit/tryDispatch/dispatchNext/retryQueued/resumeQueuedTasks/queuePosition`：按项目内存 monitor 串行化，`merge_task` + `project_lock` 为权威数据；入口=项目+环境（纯 `MERGE` 环境视为空）。
- `GET /api/projects/{id}/availability` 返回 `busy/taskId/operator/startedAt/environmentId/status/queuedCount/queued[]`（`queued[]` 每项含 `taskId/environmentId/environmentName/createdByName/createdAt/status/queuePosition`）。
- `POST /api/tasks/{id}/cancel`、`POST /api/tasks/{id}/force-cancel` 支持 `QUEUED`；任务详情/列表含 `queuePosition` 与脱敏 `triggerParams`。

### 5.3 触发参数校验与递归脱敏

- `TriggerParamsService.normalize`：`null`/空白 → `null`；JSON 对象（`Map`/`JsonNode`/合法 JSON 对象字符串）→ 紧凑 JSON 原文；数组/标量/非法 JSON/超 8192 字符 → 400。
- `TriggerParamsService.maskedView`：递归遍历对象/数组，命中敏感键片段（大小写不敏感、忽略 `-`/`_`）即把整值替换为 `******`，返回 JSON 字符串；解析失败回退 `Masking.mask`。`Masking` 同步增强 JSON 敏感键脱敏，保证日志/审计/触发历史摘要不泄露原文。

### 5.4 失败工作空间清理规则

- `WorkspaceRetentionCleaner` 按 `cleanup-cron`（默认 `0 0 4 * * *`，时区 `one-build.scheduler.timezone`）调用 `WorkspaceRetentionService.cleanExpired()`。
- 清理条件（全部满足）：`keepOnFailureDays > 0`；远程 Git/SVN 项目且未删除、无 `project_lock` 且无活跃任务；最近一条任务状态 ∈ `{FAILED, TIMEOUT, CONFLICT}` 且完成时间早于 `now - days`；目标为当前持久工作空间 `<workspaceRoot>/<projectId>_<cleanName20>`。
- 防护与审计：路径相等/不越根/符号链接（`NOFOLLOW`）校验，缺失目录幂等，逐项目异常隔离；写应用日志与 `system/CLEANUP/WORKSPACE` 审计（仅目录名、天数、任务 ID、状态与完成时间，不含完整绝对路径）；`FILE_PATH` 源目录永不删除。

### 5.5 `adminOnly` 可见性矩阵

| 上下文 | 公共环境 | `adminOnly` 环境 |
|---|---|---|
| `SUPER_ADMIN` | 可见可管可部署 | 可见可管可部署 |
| `ADMIN` | 仅本人归属可见可管可部署 | 仅本人归属可见可管可部署 |
| `USER` | 可见、可部署、可查看公共环境任务 | 后端过滤隐藏；`deploy-environments` 过滤、指针回退、相关写/触发/详情/日志/取消 403；`availability`/`view.queuedCount` 过滤不可见环境任务与占用明细（不泄露 `taskId`/`operator`/`environmentId`/`environmentName`/`status`/`queued[]`） |
| 未登录/system 自动化上下文 | 允许 | 管理员配置的规则/Webhook/开放 API/SVN 允许执行 |

### 5.6 前端与原型

- 项目页：`#pjParamsToggle/#pjParamsPanel/#pjTriggerParams/#pjParamsError/#pjParamsClear` 折叠参数面板、`QUEUED` 进度与 `#pjQueueInfo` 队列信息、管理员环境 chip「（仅管理员）」。
- 环境管理页：`#evAdminOnly` 复选框、列表「仅管理员」徽标（列数不变）；编辑/启停保留 `adminOnly`。
- 任务页：`QUEUED` 徽标与排队位置、触发者、脱敏触发参数展示；`RESULT_GROUPS.RUNNING` 含 `QUEUED`。
- 原型 `doc/pencil/on-build-sprint2.8.epgz` 从 `on-build-sprint2.7.epgz` 复制生成：新增 00.6 规划页、02.6 排队/参数任务详情页，更新 01-项目/04.2 环境弹窗；通过 XML 结构校验（未在 Pencil GUI 逐页预览）。

## 6. 实现与验证记录（2026-12-31，独立验收复审通过：PASS WITH NOTES，无阻塞项）

- **参数与触发**：`TriggerParamsService`、`Masking` 增强、`POST /api/trigger-tasks` 可选 `params`、`merge_task.trigger_params` 与 `OB_TRIGGER_PARAMS` 注入、任务视图/列表递归脱敏 `triggerParams`；Webhook generic/开放 API/SVN 参数统一校验与历史记录；项目页参数面板与任务详情展示。
- **失败工作空间清理**：`WorkspaceRetentionService` + `WorkspaceRetentionCleaner`，配置 `keep-on-failure-days=3`、`cleanup-cron=0 0 4 * * *`；严格路径保护、失败隔离、日志与 `system/CLEANUP/WORKSPACE` 审计。
- **队列与并发**：`TaskEnums` 新增 `QUEUED`/`ACTIVE_STATUSES`/`RUNNING_STATUSES`，`TaskQueueService`、`ProjectLockService` 原子占用/提升/回退，`TaskTerminalEvent`，`AsyncConfig` 线程池 2/8/200，`StartupRecovery` 保留 `QUEUED` + `resumeQueuedTasks()`，`TaskService`/`ProjectService.availability` 队列信息，`ApiException` 4001 `PROJECT_BUSY`/4014 `PROJECT_QUEUE_FULL`；独立验收 P2 修复 `ProjectLockService.promoteQueued` 移除无锁 RUNNING 孤儿阻塞（与 `TaskQueueService.effectiveActive` 对齐，项目锁为唯一占用依据）；项目页/任务页队列与徽标。
- **环境 `adminOnly` 与 Schema v8**：`Environment.adminOnly`、`EnvironmentAccess`、`EnvironmentController/Service`、`DatabaseInitializer.migrateToV8`、`schema.sql`；项目部署环境/上下文/选入/当前环境/操作人/最近成功/手动触发/任务列表/详情/日志/取消全链路过滤与 403；独立验收初轮 P1 修复 `ProjectService.availability()` 与 `view(project).queuedCount` 按 `canAccessTaskEnvironment` 过滤当前用户不可见环境活跃/排队任务与占用明细，USER 不获取 `adminOnly` 环境 `taskId`/`operator`/`environmentId`/`environmentName`/`status`/`queued[]`（`Sprint28AdminOnlyEnvironmentIntegrationTest.availabilityAndProjectViewHideAdminOnlyQueueAndRunningTasks` 等 4 tests、E2E 39 PASS 覆盖）；`environments.html/js`、`projects.js`、`index.html`、`common.js` 前端适配。
- **2.x 收口审计修复**：P1-1 未绑定项目规则归属过滤与 403、P1-2 移交同步作用域令牌归属与审计/`transferToken`/`effectiveTokens`、P1-3 SVN hook `advanceLastRevision` 在 `current == null` 首次 hook 建立基线且仅连续修订推进、P1-4 SVN changedPath 宽松匹配、P2-5 Webhook 已解析项目后的早退分支先验签（401/403 + `SIGNATURE_FAILED`）、P2-6 `TriggerScheduler` reload 失败保留旧调度、P2-7 系统 `owner=0` 引用冲突检查、P2-9 `HttpProbeClient` 验证响应摘要脱敏并截断 500 字符；`Sprint28AuditFixTest` 7 tests、`Sprint28ClosureFixTest` 2 tests 覆盖独立验收后审计修复。
- **测试临时目录**：`.mvn/jvm.config`（`-Djava.io.tmpdir=.code/tmp/surefire`）+ `pom.xml` surefire `<argLine>-Djava.io.tmpdir=${project.basedir}/.code/tmp/surefire</argLine>`；项目根直接 `mvn -q clean test`（Windows cmd 自动读取 `.mvn/jvm.config`，无需 `MAVEN_OPTS`），测试临时文件落在项目 `.code/tmp/surefire`，不写系统临时目录。
- **自动化验证（最终回归）**：基线 353 tests / 0 failures / 0 errors / 0 skipped（70 测试类，`.code/state/baseline-2.8.log`）；本期分次聚焦运行（用例有重叠：Queue/Params 15 + 旧契约 19、AdminOnly/Schema 31、WorkspaceRetention/AuditFix/SVN/Webhook 等），最终净增 **+43 tests / +7 测试类**（基线 353/70 → 最终 396/77；新增测试类 `TaskQueueServiceTest` 7、`Sprint28QueueAndTriggerParamsIntegrationTest` 6、`Sprint28AdminOnlyEnvironmentIntegrationTest` 4、`SchemaV8Test` 1、`WorkspaceRetentionServiceTest` 10、`Sprint28AuditFixTest` 7、`Sprint28ClosureFixTest` 2，既有测试类新增 6 项）；**最终全量 `mvn -q clean test` 退出码 0，396 tests / 0 failures / 0 errors / 0 skipped（77 个测试类，`FrontendContractTest` 26 tests 通过）**，最终日志 `.code/state/20261231-sprint2.8/fulltest-final4.log`（过程日志 `.code/state/20261231-sprint2.8/fulltest.log` 曾 1 个 `FeedbackApiIntegrationTest.taskFiltersAndOperators` 失败，修复 `operatorsInternal lastSelector` 排序后全绿）；全部 JS `node --check` 通过、`git diff --check` 退出 0（仅 LF/CRLF 提示）。
- **浏览器 E2E（最终证据）**：`../test-support/e2e/sprint28-closure.mjs` **39 PASS / 0 FAIL**（最终日志 `.code/state/20261231-sprint2.8/e2e-sprint28-final.log`，覆盖环境 `adminOnly` UI/API 与 USER `availability`/项目视图不泄露 `adminOnly` 排队任务、手动参数面板与脱敏/注入、队列 FIFO/409/UI 队列信息、5 分辨率 1280×720/1920×1080/2560×1440/2048×1080/3840×2160 无横向溢出、console error=0）；`../test-support/e2e/sprint27-boundary.mjs` 回归 **37 PASS / 0 FAIL**（最终日志 `.code/state/20261231-sprint2.8/e2e-sprint27-regression2.log`）。应用在 `.code/tmp/20261231-sprint2.8/app` 运行、端口 18089（避开外部 demo 18088），已停止。

## 7. 未覆盖/残留项（不按通过计）

- **Webhook 残留口径**：Webhook 参数解析错误仍在平台验签前返回 `400` 并记 `ERROR` 历史（仅解析阶段、不泄露原文）；无法解析项目的未知事件仍按原契约返回 `202 IGNORED`/`UNMATCHED`（不进入平台验签/令牌校验）。已解析项目后的 auto_merge/未知事件/UNMATCHED 早退分支已先完成验签/令牌校验（P2-5）。
- 真实公网 Git 平台 Webhook 投递、真实远端 SVN 服务认证与 post-commit hook 实际安装等既有未覆盖项仍由运维/人工验收补充；自动化测试使用本地夹具。
- `../test-support/e2e/run-e2e.mjs` 为 Sprint 1 旧界面脚本，未更新重跑；本期最终 E2E 证据为 `sprint28-closure.mjs` 39 PASS / 0 FAIL（`.code/state/20261231-sprint2.8/e2e-sprint28-final.log`）与 `sprint27-boundary.mjs` 37 PASS / 0 FAIL（`.code/state/20261231-sprint2.8/e2e-sprint27-regression2.log`）。
- 原型 `doc/pencil/on-build-sprint2.8.epgz` 仅通过 XML 结构校验，未在 Pencil GUI 逐页预览。
- `WorkspaceRetentionService` 的 OS 级符号链接/reparse 防护代码保留，但 Windows 无符号链接权限/安全软件环境下单测仅覆盖越界路径与根下非目录文件，未在自动化测试中创建真实 OS 符号链接/目录联接；后续可在具备权限环境做条件化 `Files.createSymbolicLink` 单测。
- 最终全量 `mvn -q clean test` 已通过（396 tests / 0 failures / 0 errors / 0 skipped，77 个测试类，日志 `.code/state/20261231-sprint2.8/fulltest-final4.log`）；**独立验收复审通过（2026-12-31，PASS WITH NOTES，无阻塞项）**；`git push` 由用户确认并执行。
