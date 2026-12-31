# Sprint 2.7：权限完善（多级管理员与数据归属，需求已对齐）

> 状态：**需求已对齐（2026-12-30，用户确认）；已实现并通过自动化测试（2026-12-30），待独立验收**；原 2.2 收口硬化已移至 `doc/sprint2.8.md`（2.8 的 `sprint27-boundary.mjs` 回归已覆盖 5 分辨率多视口无横向溢出与 console error=0；2.7 独立验收历史状态保留，其权限/归属与多视口回归已由 2.8 收口独立验收复审覆盖（2026-12-31，PASS WITH NOTES，无阻塞项），详见 `doc/sprint2.8.md` §6–§7）。
> 依据：`doc/需求文档.md` v1.18、`doc/sprint2.md`、`doc/开发规范.md` §14。
> 依赖：Sprint 2.4–2.6 新增资源已预留 `owner_id` 字段；Sprint 2.6 已交付（342 tests 全绿）。

## 1. 迭代目标

落地 `SUPER_ADMIN`（超级管理员）/ `ADMIN`（普通管理员）/ `USER`（普通用户）三级角色、唯一超管、用户归属与资源归属隔离；超管全量管理并可分配角色/调整归属；普通管理员仅见/仅管本人数据；普通用户保持既有权限。**2.7 仅做管理员相关内容**。

## 2. 功能点（已确认口径）

### 2.1 角色与账号体系

- 角色仅 `SUPER_ADMIN`（超级管理员）、`ADMIN`（普通管理员）、`USER`（普通用户）；角色即权限，无额外细粒度权限矩阵。
- **唯一超管**：由 `application.yml` 的 `one-build.admin.username` / `password` 启动配置决定；启动时同步 `app_user`（`role=SUPER_ADMIN`、`enabled=true`、bcrypt 口令与配置一致），保证仅一个 `SUPER_ADMIN`；超管不可在界面/接口新增、禁用、降级、删除、重置密码或修改自身密码；超管密码仅来自配置文件，修改配置并重启生效；配置文件权限 `600`，日志/接口不回显口令；「个人设置」页对超管隐藏/禁用改密并提示。
- **超管管理范围**：可创建/管理普通管理员与普通用户——新增 `ADMIN`/`USER`、重置密码、启用/禁用、在 `ADMIN`/`USER` 间调整角色、分配/移交用户归属；不可创建/调整 `SUPER_ADMIN`。
- **普通管理员范围**：可创建/管理归属本人的 `USER` 账号（本人创建或超管分配）：重置密码、启用/禁用；不可创建 `ADMIN`/`SUPER_ADMIN`、不可改角色、不可见/不可管超管、其他普通管理员及其归属用户；普通管理员之间无法互相创建/管理。
- **用户归属**：Schema v7 为 `app_user` 新增 `owner_id BIGINT NOT NULL DEFAULT 0`；普通管理员创建用户时 `owner_id=本人`；超管创建/分配时可指定归属普通管理员，`owner_id=0` 表示归超管/系统（占位值，不使用 NULL）；超管可调整/移交用户归属；普通管理员仅见/仅管 `owner_id=本人` 的用户。
- **密码与会话**：普通管理员/普通用户保留「个人设置」改密（原密码校验、bcrypt、`session_version` 递增、当前会话失效）；重置密码/禁用/改角色/归属变更递增 `session_version`，旧会话立即失效。
- **审计**：用户创建、角色变更、启用/禁用、重置密码、归属分配/移交写审计日志（操作人、目标用户、目标角色、from/to；不记录口令）。
- **接口与前端**：`/api/users/**` 由 `SUPER_ADMIN`/`ADMIN` 按范围访问；超管专属操作（创建/调整 `ADMIN` 角色、分配/移交归属等）服务端强制校验；前端 `data-admin-only` / `data-super-admin-only` 与路由守卫按三级角色区分；普通用户不显示用户管理 tab、页面重定向、接口 403；超管专属控件仅超管可见/可用。
- **旧库迁移**：既有配置管理员（原 `ADMIN`）升级为 `SUPER_ADMIN`；既有 `USER` 保持 `USER`、`owner_id=0`（归超管/系统占位值，不使用 NULL）；启动/迁移双跑幂等。

### 2.2 资源归属与隔离

- **归属范围**：`project`、`environment`、`credential`、`trigger_config`、`trigger_step`、`project_verify_config`、`branch_cleanup_policy`、`trigger_rule`、`trigger_token` 统一按 `owner_id BIGINT NOT NULL DEFAULT 0` 过滤与操作校验（`0`=超管/系统占位值，不使用 NULL）；`app_user` 按 `owner_id` 归属；任务沿用 `created_by`/`created_by_name` 与项目归属。
- **既有数据**：既有 `owner_id` 为 NULL 的回填 `0`、等于原播种管理员 id 的归一为 `0`（`0`=超管/系统占位值），其余保留；`owner_id=0` 的既有/系统数据仅超管可见可管，普通管理员不可见/不可引用。
- **普通管理员**：列表/详情/写接口仅见/仅管 `owner_id=本人` 的资源；不能操作超管或他人资源；不能引用他人/系统凭证或环境；普通管理员间互相隔离。
- **超管**：管理全部数据；可按确认口径移交资源/用户归属；全局触发令牌仅超管可创建；审计日志 `SUPER_ADMIN`/`ADMIN` 均可见全部。
- **任务/触发历史/强制取消/清理**：普通管理员仅见/仅操作本人归属项目与任务（含本人创建的）；普通用户保持既有全局项目查看/部署/任务日志权限，仅可取消自己发起的任务；超管全量。
- **归属移交**：仅超管可执行；目标为启用的 `ADMIN`/`SUPER_ADMIN`（或置空归系统）；项目移交级联其 `trigger_config`/`trigger_step`/`branch_cleanup_policy` 及绑定该项目的 `trigger_rule`，项目引用的凭证/环境若归属原管理员且未被其他普通管理员资源引用则随项目一并过户，否则阻止并提示先处理引用；单独移交凭证/环境前校验跨归属引用，避免产生普通管理员项目引用非本人资源；用户归属移交目标为启用 `ADMIN`（或置空归超管/系统）；写审计（操作人、资源类型/ID、from/to）。
- **前端**：超管可见归属列与移交入口；普通管理员仅展示本人资源；普通用户界面不显示管理入口。

### 2.3 回归、文档与验收（2.7 范围）

- 管理员相关全量 `mvn test` 回归、`FrontendContractTest`、Playwright E2E（三级角色/用户管理/归属隔离/移交/越权/9 tab/响应式/console error=0）。
- Schema v7 幂等迁移（`app_user.owner_id`、配置管理员升 `SUPER_ADMIN`、索引/校验、旧库升级/双跑幂等/失败回滚）、升级迁移/备份说明、`doc/需求文档.md`（v1.18）、`doc/sprint2.7.md`、`doc/开发规范.md` §14、使用手册与 `README.md` 同步、独立验收。
- 原型：`doc/pencil/on-build-sprint2.7.epgz` 从 `doc/pencil/on-build-sprint2.6.epgz` 复制后修改并逐页预览自检。
- 原 2.2 的 2.x 收口硬化（参数化手动触发/触发参数完善、`keep-on-failure-days`、并发/队列策略完善、2.x 全功能闭环走查）移至 Sprint 2.8。

## 3. 验收要点

- 唯一超管（配置管理员）不可在界面/接口新增、禁用、降级、删除、改密；修改配置口令重启后生效；超管可创建/管理普通管理员与普通用户（角色 `ADMIN`/`USER`、重置密码、启用/禁用、调整角色、分配/移交用户归属），超管专属操作受保护，越权被拒绝。
- 普通管理员仅见/仅管归属本人的 `USER`（本人创建或超管分配），不能创建/管理普通管理员或他人用户；用户归属分配/移交生效；角色/禁用/重置/归属变更审计可查；普通用户不显示用户管理 tab、接口 403。
- 普通管理员仅见/仅管 `owner_id=本人` 的资源，不能引用他人/系统凭证或环境，越权请求 404/403；超管全量管理并可移交资源归属（项目移交级联配置/步骤/清理策略/绑定规则），归属变更审计可查；普通用户既有权限不回归。
- Schema v7 旧库升级/双跑幂等/失败回滚通过；管理员相关全量测试、前端契约、Playwright E2E 与独立验收通过；文档与实现一致；未覆盖项明确标出。

## 4. 不在本迭代

- **Sprint 2.8**（原 2.7 §2.2 移入）：参数化手动触发/触发参数完善、`keep-on-failure-days` 保留策略、并发/队列策略完善、2.x 收口硬化全量走查与验收（见 `doc/sprint2.8.md`）。
- Sprint 3.x：HTTP/JENKINS 步骤、回调协议/状态跟踪、验证增强（SCRIPT 验证/复杂判定/`REVERIFY`）、远程 SSH 部署、`${secret.NAME}`、外部通知、自定义脚本触发、Git 分支创建/删除事件。
- 不新增主 tab（保持 9 主 tab）；不新增第三方依赖（如需新增先确认）；不做细粒度权限点矩阵。

## 5. 实现与验证记录（2026-12-30，待独立验收）

- **角色与账号**：`AdminAccountInitializer` 启动按 `one-build.admin.username/password` 同步唯一 `SUPER_ADMIN`（role/enabled/bcrypt 口令/`owner_id=0`，并把历史多余超管降为 `ADMIN`）；`AdminUserDetailsService`/`CurrentUser`/`SecurityConfig` 支持 `ROLE_SUPER_ADMIN` 与 `hasAnyRole("SUPER_ADMIN","ADMIN")`；`AuthController` 禁止超管在页面/接口改密；`UserService`/`UserController` 实现超管管理 `ADMIN`/`USER`、调整角色、启用/禁用、重置密码、用户归属分配/移交，普通管理员仅创建/管理 `owner_id=本人` 的 `USER`，全部写审计；超管专属接口 `/api/users/*/role`、`/api/users/*/owner`、`/api/ownership/**` 由 `SecurityConfig` + 服务端双重守卫。
- **归属与隔离**：`OwnerService`/`CurrentUser` 实现占位值 `0`（超管/系统/无归属，不使用 NULL）；所有 9 类资源实体 `ownerId` 默认 `0L` 且 schema v7 统一 `NOT NULL DEFAULT 0`；`ProjectService`/`EnvironmentService`/`CredentialService`/`TriggerService`/`TriggerRuleService`/`TriggerTokenService`/`TriggerHistoryService`/`TaskService`/`ProjectDeploymentService`/`WorkspaceTreeService`/`BranchCleanupService`/`BranchCleanupPolicyService`/`PersonalEnvService` 按归属过滤与校验；普通管理员不能引用他人/系统凭证或环境、不能创建全局令牌；普通用户既有项目查看/部署/任务日志权限保持。
- **归属移交**：新增 `OwnershipService`/`OwnershipController`（`PUT /api/ownership/transfer`，仅超管）：项目移交级联 `trigger_config`/`trigger_step`/`branch_cleanup_policy`/`project_verify_config` 及绑定 `trigger_rule`，并把归属源管理员且未被其他普通管理员引用的凭证/环境一并过户；单独移交凭证/环境校验跨归属引用（409 `OWNER_REFERENCE_CONFLICT`）；全局令牌仅可归属超管/系统；写 `TRANSFER` 审计。
- **Schema v7**：`schema.sql` 幂等追加 `app_user.owner_id` 与资源归属索引、资源 `owner_id DEFAULT 0 NOT NULL`；`DatabaseInitializer.migrateToV7` 校验结构、NULL/配置超管 id 归一为 `0`、设置 `DEFAULT 0`/`NOT NULL`，版本升 7、双跑幂等、失败回滚。
- **前端**：`common.js` 三级角色判定/`data-super-admin-only`/`OB.openOwnershipTransfer`（按当前归属预选目标）；`users.html/js` 角色选择/超管管理/归属列与分配/移交/创建时指定归属；`settings.html/js` 超管隐藏改密并提示；项目/环境/凭证/触发规则/令牌页面归属展示与超管移交入口；超管专属控件仅超管可见。
- **独立代码评审后加固**：`TaskService.logs` 增加任务归属校验；`TriggerService.listSteps` 先鉴权后补齐内置步骤；`system` 保留用户名拒绝创建且系统上下文按未认证判定；`StepCatalogService` 内置步骤继承配置归属；`AdminAccountInitializer` 同步角色/启用/归属/口令时递增 `session_version`；`OwnershipService` 移交到 `0` 同样校验活跃引用、单独移交规则校验绑定项目/环境、忽略软删除引用、级联审计并记录明细；`TriggerTokenService` 限定环境校验归属；`TriggerHistoryService` 按项目归属过滤（未绑定项目历史按规则归属）；`DatabaseInitializer` v7 归一配置管理员与历史超管 id。
- **Pencil 原型规范化**：`doc/pencil/on-build-sprint2.7.epgz` 从 2.6 复制并更新：`00.5-Sprint2.7权限与归属功能与页面规划`（角色/数据/页面按钮/接口边界矩阵）、`10-用户管理`（重写为 SUPER_ADMIN 视角：角色/归属选择、归属列、调整角色/归属、超管只读）、`10.1-用户管理（普通管理员视角）`（仅归属本人 USER、无角色/归属/移交控件）、`06.1-个人设置（超级管理员）`（隐藏改密+配置口令提示）、`01.16-弹窗-移交归属（超管专属）`（按当前归属预选、级联/409/审计提示）；已逐页导出预览检查无重叠/溢出。
- **自动化验证**：`mvn -q test`（JDK17）退出码 0，**353 tests / 0 failures / 0 errors / 0 skipped（70 个测试类）**，日志 `.code/state/20261230-sprint2.7/fulltest4.log`；关键新增测试：`Sprint27PermissionIntegrationTest`（3 tests：唯一超管配置同步与保护、用户管理范围与用户归属、资源归属隔离/项目移交级联/跨归属引用冲突/任务隔离/审计）、`Sprint27PermissionBoundaryTest`（4 tests：项目/环境/凭证边界、触发配置/步骤/规则/令牌/清理策略边界、任务/日志/强制取消/审计边界、用户管理/超管保护边界，含跨归属引用与 system 保留名）、`SchemaMigrationTest.v7MigrationBackfillsNullAndSuperAdminOwnerToPlaceholderZeroAndIsIdempotent`、`FrontendContractTest`（24 tests，含 `sprint27PermissionFrontendContract` 与 `sprint27PermissionBoundaryFrontendContract` 按钮/接口守卫静态契约）；`node --check` 全部静态 JS 通过；`git diff --check` 通过（仅 LF/CRLF 提示）。
- **浏览器 E2E 边界验证**：本地 `../test-support/e2e/sprint27-boundary.mjs`（headless Chromium，1280×720，独立数据目录/临时 git 夹具）**37 PASS / 0 FAIL**，日志 `.code/state/20261230-sprint2.7/e2e-boundary2.log`；覆盖超管/普通管理员/其他管理员/普通用户四视角：用户管理角色/归属控件、超管只读提示、个人设置超管隐藏改密、项目/环境/凭证/触发规则/令牌归属与移交按钮可见性、普通管理员/其他管理员数据隔离与直接越权接口 403、普通用户 tab 隐藏/页面重定向/接口 403、1280×720 无横向溢出、console error=0（主动探测越权接口产生的预期 403/404 网络日志已排除）。
- **未完成/未验证项（不按通过计）**：① 本迭代原始 E2E 仅覆盖 1280×720 视口；Sprint 2.8 的 `../test-support/e2e/sprint27-boundary.mjs` 回归（37 PASS / 0 FAIL，日志 `.code/state/20261231-sprint2.8/e2e-sprint27-regression2.log`）与 `sprint28-closure.mjs`（39 PASS / 0 FAIL，日志 `.code/state/20261231-sprint2.8/e2e-sprint28-final.log`）已补充覆盖 1920×1080/2560×1440/2048×1080/3840×2160 多视口无横向溢出、console error=0；② 现有 `run-e2e.mjs` 旧场景未更新重跑；③ 独立验收评审尚未执行。
