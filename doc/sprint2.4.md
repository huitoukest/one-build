# Sprint 2.4：独立闭环补齐（已实现并完成测试/验收）

> 状态：**已实现并完成自动化与浏览器验收**（2026-12-29；含 v1.12 用户决定调整：撤销功能取消、用户管理顶层 tab、清理默认口径调整；待用户确认 push；未 push）。
> 依据：`doc/需求文档.md` v1.12、`doc/sprint2.md`、`.code/state/20261228-sprint2.4/design.md`（§13 为 v1.12 变更）、`.code/state/20261228-sprint2.4/prototype-review.md`。
> 依赖：Sprint 2.3 已交付能力。

## 1. 迭代目标

补齐无需 Jenkins/外部平台的独立 CI/CD 闭环：部署后可用性确认、强制取消与审计、自动清理与保留、分支列表体验优化，并为后续权限体系预留归属字段。v1.12 按用户决定移除撤销功能，将用户管理独立为顶层管理员 tab，并调整分支清理默认口径。

## 2. 功能点

### 2.1 部署后验证步骤（用户自定义步骤 · 可选配，HTTP 简单探针）

- 部署后验证不再作为项目级独立配置，而是**用户自定义步骤的一种可选模式**：新增/编辑用户步骤（类别 3 自定义 / 4 结束前）时选择“普通脚本步骤（原 SCRIPT）”或“部署后验证步骤（预置 HTTP 探针）”；类别 1 预处理与 3 个内置 AUTO 不变。
- 验证步骤配置：探测地址（仅 http/https）、固定 GET、期望状态码与期望固定内容、开始前延迟 x 秒、总超时（默认 60 秒）、重试间隔、单次请求超时；**支持自定义请求头 Key/Value（可增删；值在日志/接口脱敏，敏感值加密存储）**。
- 执行：作为普通计划步骤计入统一 `step_index`、`step_total`、`step_current` 与 `task_step`/`task_log`；延迟结束后在总超时内按间隔循环 GET，直到返回期望状态码+固定内容 → 步骤 SUCCESS；最终非期望数据 → 步骤/任务 FAILED，无有效响应或超时 → 步骤/任务 TIMEOUT（`failed_stage=VERIFY`，`failed_step_index`=该步骤）；失败后剩余步骤 `SKIPPED`。整体超时优先于非期望数据判定。
- 单步测试：验证步骤执行单次探测并返回摘要，不产生任务；复杂验证（SCRIPT 验证、复杂判定/SpEL、`REVERIFY` 等）归入 Sprint 3.x。
- 任务运行详情改为**响应式步骤方框网格**：每行 4–8 个方框（1920 宽 = 8 列、1440 6 列、1280 4 列），按 0 基 `step_index` 从左到右、从上到下换行；验证步骤是网格中的普通方框（带“验证”标签），不再有独立验证大卡片。

### 2.2 撤销（v1.12 已取消并移除）

- 用户决定取消撤销功能：其效果与「项目页来源分支选入中移除对应分支后重新部署 / 触发」重复，且撤销不会更新环境选入。
- 已移除任务详情/项目页撤销入口、撤销弹窗、`POST /api/merge-tasks/{id}/undo`、`UNDO` 审计动作、`undoOfTaskId` 视图字段与相关测试；`merge_task.undo_of_task_id` 保留为数据库预留列（兼容既有库，不映射不使用）。
- 调整合并来源统一在项目页来源分支选入中移除对应分支后重新「部署 / 触发」。

### 2.3 强制取消、审计/用户管理顶层 tab 与口令升级

- 管理员可强制取消任意非终态任务，需二次确认并记录原因、操作人、时间；立即释放项目锁；`TaskStateGuard` 行锁保证编排器不覆盖强制取消终态。
- **审计日志与用户管理均为顶层管理员 tab（8 主 tab：项目/任务/步骤/环境/凭证/审计日志/用户管理/个人设置）**：管理员（2.4 为 ADMIN）可见并可进入管理；普通用户不显示该 tab，直接访问页面重定向项目页、接口 403。审计日志从个人设置迁出，用户管理从个人设置面板迁出为独立 `users.html`；个人设置页仅保留个人管理。
- 审计日志写入与查询页面，覆盖配置变更、强制取消、清理、验证步骤、单步测试、用户（创建/重置密码/启用禁用）等操作；详情脱敏截断，不记录口令/私钥/令牌/请求头明文。
- 口令哈希算法升级为 bcrypt（Spring Security 自带）并兼容既有 `md5+salt` 记录（登录后兼容迁移，升级写库失败不阻断登录）。

### 2.4 清理机制与保留

- 默认仅清理自动合并分支（`auto_merge/` 前缀：包含正则缺省为空时由 `one-build.merge.branch-prefix` 派生；包含/排除正则可配，排除优先）。
- 默认 30 日内无提交或合并/使用记录即超期：默认判定基准 `LAST_COMMIT_OR_LAST_USED`（最后提交时间与合并/使用记录取较晚者；缺少 `auto_branch` 记录时按提交时间判定）；另支持 `LAST_COMMIT` / `LAST_USED` / `CREATED_AT`。
- 默认保留最近 **20** 个（0 关闭）；默认触发事件 **`DAILY`**（每日 3 点定时，`dailyCron=0 0 3 * * *`）；另支持 `DEPLOY_BEFORE` / `DEPLOY_AFTER` / `TASK_SUCCESS` / `MANUAL`。
- 保护规则：基准分支、当前目标分支、运行中任务引用分支、非自动前缀分支、白名单/排除正则；支持 dry-run 预览（只读，远程不 fetch）；删除失败只告警不阻塞部署；清理写审计日志。
- 任务与日志 180 天保留清理同步落地。

### 2.5 分支列表缓存 B 方案

- 远程项目分支列表后端缓存，首次访问拉取后缓存；支持手动刷新；项目编辑/合并推送/任务成功/清理等场景失效缓存。
- 刷新失败保留旧缓存并提示；`FILE_PATH` 直接读取本地 refs。

### 2.6 权限与归属预留

- 新表与新资源预留 `owner_id` / `created_by` 及权限过滤点，为 Sprint 2.7 多级管理员与数据归属做准备。

## 3. 验收要点

- 部署后验证步骤：新增/编辑自定义步骤可选择验证模式；延迟后开始、间隔重试、期望数据成功、非期望数据 FAILED/超时 TIMEOUT、自定义 Header 发送与脱敏、取消/日志/失败剩余步骤 SKIPPED。
- 任务详情步骤方框网格：每行 4–8 个（1920 宽 8 列）按 step_index 从左到右、从上到下换行；验证步骤作为普通步骤框展示并计入计数。
- 强制取消、审计查询（顶层 tab 权限与脱敏）、用户管理顶层 tab（管理员可管理、普通用户隐藏/重定向/403）、口令兼容升级通过。
- 撤销已取消：无任务/项目撤销入口与接口，`UNDO` 审计动作与前端弹窗移除。
- 清理：默认仅自动合并分支、30 日内无提交或合并记录、保留最近 20、每日 3 点定时；正则与预置事件/判定基准生效、保护规则防误删、dry-run 不删除、失败不阻塞部署、任务/日志保留清理。
- 分支缓存：命中不重复拉取、手动刷新更新、失效场景正确；原型中的「原型说明（非界面元素）」规则块不进入实际界面；`mvn test` 全量回归通过。

## 4. 不在本迭代

- 撤销（v1.12 用户决定取消，不实现）、SCRIPT 验证、复杂 HTTP 判定/SpEL、`REVERIFY`、HTTP/JENKINS 步骤、回调协议、远程 SSH 部署、`${secret.NAME}`、多级管理员完整实现（归 Sprint 3.x / 2.7）。

## 5. 实现落点

- **Schema v4 与迁移**：`schema.sql` 新增 `branch_cleanup_policy`、6 张表幂等补 `owner_id`、`idx_cleanup_policy_project`；`DatabaseInitializer` 按 v3→v4 递进迁移、校验 v4 结构后记录版本，可双跑幂等。`merge_task.undo_of_task_id` 为既有预留列保留（不映射）。
- **后端**：
  - `verify/`：`VerificationService`（配置校验、敏感 Header `CryptoService` 加密/回显脱敏、编辑留空保留旧值、单步测试）、`HttpProbeClient`（JDK HttpClient 禁重定向、最多 64KB、UTF-8、`SecretScrubber` 精确擦除敏感请求头原值）、`VerificationConfig`/`ProbeAttempt`。
  - `trigger/TriggerService`：步骤新增 `mode`（`SCRIPT`/`VERIFY_HTTP`）与 `verify` 请求；验证步骤存 `config_json`、`step_type` 仍为 `SCRIPT`；单步测试验证步骤走单次探测；步骤/配置复制、审计与归属。
  - `task/TaskOrchestrator`：验证步骤纳入统一计划/`task_step`/`task_log`；延迟+总超时内循环探测，成功/FAILED/TIMEOUT/取消语义与 `failed_stage=VERIFY`、整体超时优先；`failed_step_index` 指向该步骤、后续 `SKIPPED`；部署前/结束清理钩子、分支缓存失效、终态锁释放顺序与强制取消防覆盖（`TaskStateGuard`）。
  - `task/TaskService` + `TaskController`：`POST /api/tasks/{id}/force-cancel`；任务视图补 `forceCancelled`/`verifyAttempts`/`lastVerifyStatus`/`lastVerifyMessage`；步骤视图补 `mode`/`verify`/`lastStatusCode`；撤销接口/方法/视图字段已移除。
  - `audit/`：`AuditLog`/`AuditLogRepository`/`AuditService`（脱敏、截断 4000、异常不阻断）/`AuditController`；审计埋点覆盖项目/环境/凭证/配置/步骤/单步测试/用户/强制取消/清理/保留（不再产生 `UNDO`）。
  - `cleanup/`：`BranchCleanupPolicyService`（默认+项目覆盖、正则/范围/枚举校验、`effectiveIncludeRegex`）、`BranchCleanupService`（dry-run、系统锁实际清理、保护规则、保留最近 N、失败隔离、审计/缓存失效；`LAST_COMMIT_OR_LAST_USED` 无记录按提交时间）、`BranchCleanupScheduler`（DAILY 走系统锁）、`TaskRetentionService`/`RetentionCleaner`（终态任务与日志/步骤保留清理）、`BranchCleanupController`；`CleanupDefaults`/`AppProperties`/`application.yml` 默认 30 天 / `LAST_COMMIT_OR_LAST_USED` / `DAILY`（3 点）/ 20 / 自动合并前缀。
  - `git/`：`BranchCacheService`（远程内存缓存无 TTL、手动刷新失败保留旧缓存、失效）、`GitService` 全 refs/HEAD/远程与本地分支删除方法及只读 `listAllRefsReadOnly`。
  - `auth/`：`OneBuildPasswordEncoder`（bcrypt 新写入，兼容 `$2*` 与 `md5$salt$hash`）；`AuthController` 登录成功后旧 hash 惰性升级；`UserService` bcrypt；`SecurityConfig` 新端点、`audit.html`/`users.html` 规则。
  - `common/OwnerService`：当前登录用户 `app_user.id` 写入归属；`project/environment/credential/trigger_config/trigger_step/branch_cleanup_policy` 增加 `ownerId`。
- **前端**：
  - 全部 8 个业务页顶栏 8 主 tab（项目/任务/步骤/环境/凭证/审计日志/用户管理/个人设置）；审计日志与用户管理仅管理员 `data-admin-only`；`common.js` 审计/用户管理页守卫、`BADGE_MAP` 扩展。
  - 新增 `audit.html`/`js/audit.js`/`css/audit.css` 与 `users.html`/`js/users.js`/`css/users.css`；`settings.html` 移除审计面板与用户管理面板、口令说明改 bcrypt；`settings.js` 仅保留个人设置逻辑。
  - `steps.js`：步骤模式切换、验证表单、自定义 Header Key/Value/敏感标记增删、单步测试结果、验证步骤标签/摘要。
  - `tasks.js` / `tasks.css`：步骤方框网格 `.tk-step-grid`（1920 8 列/1440 6 列/1280 4 列）、验证/内置标签、失败/跳过样式、强制取消弹窗、摘要字段；撤销按钮/弹窗/来源行已移除。
  - `projects.js` / `projects.css` / `index.html`：`···` 维护菜单（清理策略/刷新/复制，无撤销/验证配置）、清理策略/预览/立即清理弹窗（默认值 30 天/20/最近提交或合并记录/每日定时）、分支手动刷新接口与缓存提示、部署日志阶段网格、`VERIFYING`/`VERIFY` 文案兼容。
  - 原型「原型说明（非界面元素）」规则块不渲染到实际界面；无 CDN/无新构建链。

## 6. 验收矩阵（design §8 AC-1..AC-20 + v1.12 增补）

| AC | 验收结果与证据 |
|---|---|
| AC-1 验证配置校验/默认值 | `VerificationStepIntegrationTest.addVerifyStepValidatesEncryptsMasksAndSingleTestSendsHeaders`（URL/GET/状态码/Header 校验、加密存储、回显脱敏、编辑留空保留、非法 method/受限头/类别 1 400）；`VerificationService` 默认值来自 `AppProperties.Verify` |
| AC-2 延迟/间隔循环/期望成功 | `VerificationStepIntegrationTest.verifyStepRetriesThenSucceedsAndCountsAsUnifiedStep`（失败 2 次后第 3 次成功，HTTP 200 + 内容包含匹配）；延迟参数在 `TaskOrchestrator.runVerificationStep` 分段 sleep 实现，E2E 验证 0 延迟快速路径 |
| AC-3 非期望 FAILED / 无响应 TIMEOUT / 脱敏 / 取消超时 | `VerificationStepIntegrationTest.verifyStepNonMatchingFailsAndSkipsRemaining`、`verifyStepNoResponseTimesOut`、`verifySecretHeaderEchoedInResponseIsScrubbedFromLogsAndTestResult`；响应/错误摘要经 `SecretScrubber` 精确擦除敏感 Header 原值 + `Masking` 与截断；日志/任务错误/单步测试摘要均不含 Header 值；整体超时优先于非期望数据判定 |
| AC-4 验证计入统一计划/不另起卡片/MERGE 不验证 | 同上两例断言 `stepTotal=3`、验证步骤 `verify=true`、`failedStepIndex` 与步骤一致、后续 `SKIPPED`；`MERGE` 仍走 AUTO 管线（既有 `UnifiedStepPipelineIntegrationTest`） |
| AC-5 单步测试 | `VerificationStepIntegrationTest.addVerifyStep...`（测试接口单次探测、携带 Header、不新增任务） |
| AC-6/7/8 撤销（v1.12 已取消） | 撤销接口/服务/入口/弹窗/`undoOfTaskId`/`UNDO` 审计与撤销测试已移除；`FrontendContractTest.sprint24FrontendContract` 断言 `tkUndoBtn`/`openUndoModal`/`undoOfTaskId`/`UNDO`/`.ob-undo-`/「撤销最近成功来源」均不存在；`doc/需求文档.md` §4.9 记录取消原因 |
| AC-9/10 强制取消/锁/审计/竞态/权限 | `TaskForceCancelIntegrationTest.forceCancelReleasesLockWritesAuditAndRejectsTerminal`（CANCELLED+forceCancelled+原因+锁释放+审计；终态/空原因 400）、`staleOrchestratorSaveCannotOverwriteForceCancelledTerminal`（`TaskStateGuard` 行锁/强制终态保护，旧编排器对象保存被抑制且不覆盖库）；`TaskOrchestrator`/`AutoStepExecutor` 保存均经 `TaskStateGuard.saveUnlessForced`；`normalUserCannotForceCancel` 403 |
| AC-11 审计写入/查询/权限/脱敏 | `AuditLogIntegrationTest`（脱敏、过滤分页、时间解析、普通用户 403、未登录 401、截断与 page size）；`Sprint24OwnershipAuditIntegrationTest`（CREATE/UPDATE 埋点、凭证不含 secret、普通用户 403）；浏览器 E2E 审计页加载/无原型说明块/无 UNDO 筛选/普通用户隐藏+重定向 |
| AC-12 bcrypt/旧 md5 惰性升级 | `OneBuildPasswordEncoderTest`；更新后的 `AuthPasswordIntegrationTest`、`UserManagementIntegrationTest`（新写入 `$2`、旧 md5 登录升级）；全量测试通过 |
| AC-13 清理默认/规则/时间基准 | `Sprint24CleanupIntegrationTest`（默认 30 天 / `LAST_COMMIT_OR_LAST_USED` / `DAILY`（每日 3 点）/ `keepLatestCount=20` / `^\Qauto_merge/\E.*`；无记录按提交时间 `lastCommitOrLastUsedWithoutRecordFallsBackToCommitTime`；`LAST_COMMIT` vs `LAST_USED`、包含/排除正则、保留最近 N、dry-run/实际删除）；`CleanupPolicyTest`（默认断言）、`BranchCleanupServiceTest`（`lastCommitOrLastUsedFallsBackToCommitTimeWithoutRecord` 等） |
| AC-14 保护规则/dry-run 只读 | `Sprint24CleanupIntegrationTest.dryRunReportsExpiryExcludeAndKeepLatestWithoutDeleting`（base/HEAD/当前/运行中/正则/keepLatest 不误删，dry-run 不改 Git/锁）；`BranchCleanupServiceTest.excludeRegexAndHeadAndRunningTaskAreProtected` 等；dry-run 走 `GitService.listAllRefsReadOnly`（远程不 fetch，仅读已有 bare refs），实际清理才 fetch |
| AC-15 清理失败隔离/审计/缓存失效 | `BranchCleanupServiceTest.actualRunDeletesMarksRecordAndInvalidatesCacheWithFailureIsolation`（单分支失败不影响其他分支、`auto_branch.deleted`、缓存失效、审计）；`Sprint24CleanupIntegrationTest` 真实 Git 删除与 `CLEANUP/BRANCH` 审计、系统锁释放 |
| AC-16 清理触发事件/DEPLOY_BEFORE/AFTER/TASK_SUCCESS/DAILY/MANUAL 去重 | `BranchCleanupServiceTest.taskHooksReuseLockProtectCurrentBranchAndDeduplicateEvents`、`BranchCleanupScheduler` 默认 `DAILY` 走 `run` 系统锁；`TaskOrchestrator` 在终态可见前持任务锁执行结束清理；`Sprint24CleanupIntegrationTest` 手动与忙碌 409 |
| AC-17 任务/日志保留清理 | `TaskRetentionServiceTest`（只删超期终态、级联日志/步骤、失败隔离、days≤0 关闭）；`Sprint24CleanupIntegrationTest` Spring 集成真实删除与 `CLEANUP/TASK` 审计 |
| AC-18 分支列表缓存 | `BranchCacheServiceTest`（首次缓存、刷新、失败保留旧缓存、失效、FILE_PATH 直读）；`ProjectService` 接入刷新接口/失效点；E2E 验证项目页手动刷新调用 `/branches/refresh` 并成功 |
| AC-19 归属字段预留 | `Sprint24OwnershipAuditIntegrationTest`（项目/环境/凭证/配置/步骤/复制/清理策略 ownerId=admin id、更新不改、视图返回、OwnerService null 规则）；2.4 不做过滤 |
| AC-20 迁移/全量回归/前端契约/文档/隐私 | Schema 测试 `SchemaIdempotencyTest`/`SchemaMigrationTest`/`LegacySchemaBootTest` 通过；全量 275 tests 通过；`FrontendContractTest` 19 tests 通过；浏览器 E2E 31 PASS；文档同步与隐私扫描见 §7 |
| AC-21 用户管理顶层 tab（v1.12） | `FrontendContractTest.simpleUserManagementFrontendContract`（8 页面/8 tab、`users.html`/`users.js` 契约、`settings.html` 不再含用户管理、普通用户隐藏/重定向守卫）；`UserManagementIntegrationTest`（接口/权限）；E2E 管理员进入用户管理页、UI 添加普通用户、tab 激活态、普通用户隐藏+直接访问重定向 |
| AC-22 清理默认口径（v1.12） | `CleanupPolicyTest.defaultsFollowExpectedContract`、`Sprint24CleanupIntegrationTest`（默认 API/dry-run/无记录按提交时间）、`BranchCleanupServiceTest.lastCommitOrLastUsedFallsBackToCommitTimeWithoutRecord`、E2E 清理策略 API 与弹窗默认值断言（30/20/最近提交或合并记录/DAILY/3 点/仅自动合并） |

## 7. 验证记录（2026-12-29）

- 全量后端测试（JDK17；本机 `java` 默认 PATH 为 1.8，需前置 JDK17 使 `SshAuthInjectionTest` fake-ssh 使用同一 JVM）：

```bash
export PATH="/d/soft/jdk17/bin:$PATH"
mvn -q clean test
```

结果：**EXIT 0，275 tests / 0 failures / 0 errors / 0 skipped**（55 个测试类；含既有回归与 Sprint 2.4 新增 `VerificationStepIntegrationTest` 5、`TaskForceCancelIntegrationTest` 3（原 TaskUndoForceCancel 移除撤销用例后重命名）、`AuditLogIntegrationTest` 5、`OneBuildPasswordEncoderTest`、`Sprint24CleanupIntegrationTest` 8、`Sprint24OwnershipAuditIntegrationTest` 2、`BranchCacheServiceTest`/`CleanupPolicyTest`/`BranchCleanupServiceTest`/`TaskRetentionServiceTest` 及 Schema/前端契约更新）。

- 打包：`mvn -q -DskipTests package` → EXIT 0（`target/one-build-1.0.0-SNAPSHOT.jar`）。
- 浏览器 E2E（headless Chromium + Playwright，独立临时数据目录与工作空间，端口 18085，`ONE_BUILD_HOME=.code/tmp/s24-e2e-home`）：`node .code/tmp/sprint24-smoke.mjs` → **31 PASS / 0 FAIL**，console/page error=0：
  - 8 主 tab、管理员可见审计日志与用户管理 tab；普通用户不显示审计/用户管理 tab，直接访问 `audit.html`/`users.html` 重定向到 `index.html#/projects`；
  - 管理员进入用户管理顶层页、UI 添加普通用户、tab 激活态；
  - 步骤页验证模式表单 + 自定义敏感 Header 保存、回显脱敏 `••••`、列表验证标签、触发任务发送 Header 且验证成功 `lastVerifyStatus=SUCCESS`；
  - 任务详情步骤方框网格 3 卡、验证标签、1920 宽 8 列/1440 6 列/1280 4 列、1280 无横向溢出、无撤销入口；
  - 项目 `···` 维护菜单（清理策略/刷新/复制，无撤销/验证配置）、清理策略 API 与弹窗默认值（30 天/保留 20/LAST_COMMIT_OR_LAST_USED/DAILY/3 点/仅自动合并）、手动刷新调用 `/branches/refresh`；
  - 审计页加载数据、无「原型说明（非界面元素）」块、无横向溢出、无 UNDO 筛选。
  - 截图：`.code/tmp/s24-shots/{task-grid-1920.png,audit-1920.png,users-1920.png}`（本地验证证据，不入库）。
- 隐私/发布扫描：`git diff --check` 通过；新增公开文件扫描见最终交付检查（无个人路径/邮箱/私钥/令牌/内部 IP；测试夹具使用 `127.0.0.1`/`example.com` 或临时目录）。
- 独立验收审查（只读）发现项闭环：敏感 Header 值被响应回显泄露（`SecretScrubber` 精确擦除 + 新增回归测试）、强制取消与编排器保存竞态（`TaskStateGuard` 行锁保护 + 回归测试）、验证整体超时优先、需求文档旧 verify-config/REVERIFY 端点清理、远程清理 dry-run 不 fetch（`listAllRefsReadOnly`）、旧 md5 惰性升级写库失败不阻断登录；其余 Low/设计边界见 §8。
- v1.12 用户决定调整验证：撤销功能代码/入口/测试/E2E 移除并由 `FrontendContractTest` `absent` 契约守护；用户管理顶层 tab（`users.html`/`users.js`/`users.css`、8 主 tab、守卫、权限、E2E）；清理默认口径调整（30 天 / `LAST_COMMIT_OR_LAST_USED` 无记录按提交时间 / 保留 20 / `DAILY` 每日 3 点 / 仅自动合并前缀）通过单测、集成测试与 E2E 默认值断言。

## 8. 遗留与边界

- 验证增强（SCRIPT 验证、复杂 HTTP 判定/SpEL、`REVERIFY`）、HTTP/JENKINS 步骤、回调协议、远程 SSH 部署、`${secret.NAME}`、外部通知、自定义脚本触发、Git 分支创建/删除事件归 Sprint 3.x / 2.5~2.7（见 `doc/sprint3.md` 等）。
- 撤销功能已取消（v1.12）：`merge_task.undo_of_task_id` 列保留为数据库预留不映射；Pencil 原型文件保留评审历史，撤销入口与用户管理面板在原型中的旧画法不再作为实现依据（详见 `design.md` §13 与 `prototype-review.md` §6）。
- 超管/普通管理员两级与用户管理入口：2.4 仅 `ADMIN`/`USER`（管理员由 yml 播种；用户管理页仅管理普通用户），无 `SUPER_ADMIN` 添加/管理普通管理员入口与角色分配；该入口、多级权限与 `owner_id` 归属过滤明确归 Sprint 2.7（记录见 `doc/sprint2.7.md` §2.1 与 `doc/需求文档.md` §4.13）。
- 清理策略当前未做“已合并状态”判定基准（支持四类时间基准：最后提交/最近使用/较晚/创建时间）；默认候选范围为自动合并前缀（包含/排除正则可配）；默认触发事件为 `DAILY`（每日 3 点），如需部署后清理可在项目清理策略中勾选 `DEPLOY_AFTER` 等。
- 项目级验证配置表 `project_verify_config` 仍保留在 Schema v4 中作为预留（2.4 不再有项目级验证配置入口/接口，不删除旧表）。
- 浏览器 E2E 使用本地 `.code/tmp/sprint24-smoke.mjs` 一次性脚本作为验收证据（未纳入仓库/`test-support`）；`test-support` 旧版 `run-e2e.mjs` 针对 Sprint 1 旧界面，不作为本轮 2.4 口径。
- 本机系统 PATH 的 `java` 为 1.8 时，`SshAuthInjectionTest` 的 fake-ssh 需要前置 JDK17 PATH；Maven 本身使用 JDK17。
- 已知低风险/设计边界（不影响验收）：验证 Header 敏感/非敏感互切且值留空为边界提示；强杀/异常场景后缓存以任务结束失效与手动刷新为准。
