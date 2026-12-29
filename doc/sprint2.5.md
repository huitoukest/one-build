# Sprint 2.5：事件触发、Cron 定时构建与多级令牌（功能点）

> 状态：**已实现并完成自动化测试与浏览器冒烟验收**（2026-12-29；待用户确认 push；未 push）。
> 依据：`doc/需求文档.md` v1.16、`doc/sprint2.md`、`doc/开发规范.md` §11、`.code/state/20261229-sprint2.5/design-contract.md`。
> 依赖：Sprint 2.4 权限归属字段预留；Sprint 2.3 任务/项目锁能力。

## 1. 迭代目标

让工具可以从 Git 事件和自定义 Cron 规则自动发起构建任务，并用全局/项目/环境多级令牌管理外部触发凭据。

## 2. 功能点

### 2.1 统一触发规则（逐级收口）

- 触发规则按“**环境必选**；**项目与来源分支集合至少选一个**（可只选项目、只选来源集合或两者都选）；事件类型与过滤参数确定”逐级收口；条件为 AND，最终形成唯一触发条件（口径按用户 2026-12-29 确认，代码/原型均按此实现）。
- 规则主键 `ruleId` **必须使用雪花 ID**（`BIGINT`，非自增、删除后不可复用）；开放 API / JSON 中以字符串传递（避免 JS 超过 2^53 精度丢失）。2.5 新增对外可见主键（`trigger_rule.id`、`trigger_history.id`、`trigger_token.id`）统一使用雪花 ID。
- 雪花 ID 布局（64 位正数）：1 位符号 `0` + 41 位毫秒时间戳（自定义 epoch `2025-01-01T00:00:00Z`）+ 5 位数据中心 + 5 位工作节点 + 12 位序列号；单机默认 datacenter=0/worker=0，可配置 `one-build.id.datacenter-id`/`one-build.id.worker-id`；线程安全、同毫秒序列递增、时钟回拨小幅等待/大幅拒绝，禁止复用；不得对 2.5 新表使用 `IDENTITY`/自增。
- 同一唯一条件不允许重复配置；唯一条件 + 触发参数（事件分支、commit/tag/修订号、事件类型、触发者等）生成一条 `TRIGGER` 构建任务。
- `PUSH` 规则的分支过滤：已填写来源分支集合时 `branchFilter` 可留空（留空时按来源分支集合精确匹配推送分支）；项目与来源分支集合都未填时仍必填 `branchFilter`。
- 事件类型为**单选**：每条规则仅绑定 1 个事件类型（`PUSH` / `TAG` / `MR_MERGED` / `CRON`），不支持一条规则组合多个事件类型。
- 规则支持新增、编辑、启停、删除、触发历史（命中任务/忙碌跳过/未匹配/验签失败）与任务触发来源展示。
- 任务注入 `OB_TRIGGER_*` 触发变量；项目忙碌时默认跳过并记录历史（可评估后续排队策略）。
- 规则、触发历史与任务记录预留归属字段，供 Sprint 2.7 权限体系使用。

### 2.2 Git Webhook 事件触发

- 接收 GitHub / GitLab / Gitee / 通用 Git HTTP Webhook。
- 支持事件：`push`、`tag`、MR/PR merged；支持分支/标签过滤。
- **统一接入端点**：`POST /api/webhooks/{provider}`（`github` / `gitlab` / `gitee` / `generic`）；**Webhook URL 不携带 token 查询参数**（避免凭据进入 URL/日志/代理）。
- **鉴权/验签（按平台能力，2026-12-29 核实）**：
  - **GitHub**：不支持自定义 `Authorization` 请求头；在 Webhook `Secret` 字段填入令牌值，服务端验证 `X-Hub-Signature-256`（`sha256=<hex>`，HMAC-SHA256 原始请求体，常量时间比较）。
  - **GitLab**：在 `Secret token` 字段填入令牌值，服务端验证 `X-Gitlab-Token`（常量时间比较）；GitLab ≥ 17.0 支持自定义 Webhook 请求头（最多 20 个），可改用 `Authorization: Bearer <token>`；推荐 Secret token 兼容旧版本。
  - **Gitee**：密码模式 `X-Gitee-Token` 常量时间比较令牌值；或签名模式 `X-Gitee-Timestamp` + `X-Gitee-Token`（`URLEncoded(Base64(HMAC-SHA256(secret=token, message=timestamp+"\n"+secret)))`，时间戳误差窗口 ±1 小时）；不支持自定义 `Authorization` 头。
  - **Gitea（可选/通用扩展）**：≥1.19 支持自定义 `Authorization` 头（可填 `Bearer <token>`），并支持独立 HMAC `X-Gitea-Signature`（HMAC-SHA256 请求体 hex 无前缀）；可复用通用接入或后续扩展 provider。
  - **通用 HTTP**：`Authorization: Bearer <token>` 经典 Bearer 模式（必需）；归一化 JSON（含 project/environment/event/ref/commit/actor/deliveryId 等）。
  - 补充：Bitbucket Cloud 支持 Secret HMAC-SHA256 `X-Hub-Signature: sha256=<hex>`（本期未纳入 provider 列表，如需可扩展）。
- 支持 secret/HMAC 验签、deliveryId 去重、快速响应后异步创建任务；验签失败返回 401/403 并记触发历史（`SIGNATURE_FAILED`），不创建任务不重试。
- 忽略 `auto_merge/` 等工具自动生成分支的自触发，避免循环触发；分支创建/删除事件不在本迭代，归 Sprint 3.x。
- **研究依据（2026-12-29 核实）**：
  - GitHub：`https://docs.github.com/en/webhooks/using-webhooks/validating-webhook-deliveries`（Secret → `X-Hub-Signature-256` HMAC-SHA256；无自定义 Authorization 头）。
  - GitLab：`https://docs.gitlab.com/user/project/integrations/webhooks/`（`X-Gitlab-Token` secret token；GitLab 17.0 起支持 custom webhook headers，最多 20 个）。
  - Gitee：`https://help.gitee.com/webhook/how-to-verify-webhook-keys` 与 `https://help.gitee.com/webhook/gitee-webhook-push-data-format`（`X-Gitee-Token` 密码/签名模式、`X-Gitee-Timestamp`）。
  - Gitea：`https://docs.gitea.com/usage/repository/webhooks/`（自定义 Authorization Header 独立于 Secret；`X-Gitea-Signature` HMAC-SHA256）。
  - Bitbucket Cloud：`https://support.atlassian.com/bitbucket-cloud/docs/manage-webhooks`（Secret → `X-Hub-Signature` HMAC-SHA256；可选扩展）。

### 2.3 自定义 Cron 定时构建

- 提供常用 Cron 表达式预置生成器（如每分钟/每5分钟/每15分钟/每小时/每日指定时间/工作日/每周/每月等）+ 手动输入表达式 + 合法性校验 + 下次执行时间预览。
- 不处理时区，按服务端默认时区执行。
- 支持启停、立即执行、触发历史、启动时重新注册调度；与事件触发共用统一触发规则与唯一条件收口。
- 前端本地实现（不引入 CDN/构建链），后端用 Spring 自带 Cron 支持校验与计算，不新增依赖。

### 2.4 多级令牌

- 支持**全局 / 项目 / 环境**三级令牌，解析优先级为环境 > 项目 > 全局（最具体优先）；项目令牌可选限定环境（不选=全部环境，选了=指定环境；未覆盖环境回退全局）。
- 令牌定位为**入站令牌**：本系统签发给外部调用方使用（Git 平台 Webhook / 外部系统调用本系统开放触发 API），用于验签或身份鉴权；与「凭证」页的工具访问外部 Git 的出站凭证相互独立，统一在顶层「触发 → 令牌管理」维护，不在凭证/环境/项目页重复入口。
- 不做个人级令牌；仅管理员配置与管理，按可信管理员简化管理流程。
- **令牌格式（固定）**：`Authorization: Bearer <token>` 经典 HTTP Bearer 模式；令牌 = 类型前缀 + 15 位随机字符串，总长 19 字符。
  - 类型前缀（固定小写 3 字母 + 下划线）：`glo_` = 全局（GLOBAL）、`pro_` = 项目（PROJECT）、`env_` = 环境（ENVIRONMENT）；前缀由作用域决定且不可更改重命名。
  - 随机部分：15 位，字符集 `[A-Za-z0-9]`（区分大小写字母与数字），使用 `SecureRandom` 生成，且必须同时包含至少 1 个大写字母、1 个小写字母、1 个数字；正则：`^(glo|pro|env)_(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9])[A-Za-z0-9]{15}$`（总长 19）。
  - 示例：`env_A7kQ9mZ2xP4tL8n`、`pro_K9mP3vW7yR2sT5q`、`glo_aB3dE5fG7hJ9kLm`。
- **存储与查看**：数据库保存令牌 `token_hash`（SHA-256，唯一，用于查找/常量时间校验）与 `token_cipher`（AES-GCM 可逆密文，用于查看接口与 Git 平台 Secret/HMAC 验签），不保存明文；列表默认掩码显示 `前缀 + 15 个 *`（不显示随机位）；管理员可点击「查看」多次查看/复制完整明文（仅 ADMIN 接口，内部管理员使用，无额外确认/二次校验；响应 `Cache-Control: no-store`）；创建成功响应返回明文；日志、错误、审计详情、触发历史、任务变量均不得出现明文令牌。
- 支持设置过期时间（可空=永不过期）、删除/吊销；过期或吊销立即失效；列表仅展示前缀。
- **项目令牌可选限定环境**：`PROJECT` 作用域令牌可多选 `environmentIds`：不选表示该项目全部环境可用；选了后仅所选环境可用（其它环境回退下一优先级全局令牌）。仅 `PROJECT` 支持；`GLOBAL`/`ENVIRONMENT` 传环境列表 400。
- **「复制为」快捷**：令牌列表提供「复制为」弹窗，一键复制 GitHub / GitLab / Gitee / Gitea / 通用 HTTP Webhook 与开放 API 的 curl 命令（含对应鉴权头/签名，Linux 换行 `\n` + `\` 续行）；由仅 ADMIN 的 `GET /api/trigger-tokens/{id}/snippets` 生成，令牌值不进入 URL/日志/审计。
- **令牌值等值搜索**：令牌管理列表支持粘贴完整令牌值精确查询（区分大小写、完整 19 位，不支持模糊/通配/部分前缀）；服务端 SHA-256 后与 `token_hash` 等值匹配，不匹配/格式不合法返回空列表（200）；搜索值不走 URL 查询串、不写访问日志/审计/错误；与作用域/状态/名称关键字筛选 AND 组合。
- **生效优先级语义**：给定规则目标（项目 + 环境），先解析该目标的有效令牌层级——若环境存在有效（启用、未过期、未吊销）环境令牌则仅接受环境令牌；否则若项目存在有效项目令牌则仅接受项目令牌；否则接受全局有效令牌；同级允许存在多个有效令牌用于轮换（任一匹配即通过）；均无有效令牌返回 401；更高优先级层级存在有效令牌时，低优先级令牌对该目标不再生效（403/401）。
- 全局令牌由超管管理；项目/环境令牌由对应管理员按归属管理（归属规则在 Sprint 2.7 完善；2.5 统一 ADMIN 管理）。
- 令牌作用域覆盖规则目标：环境令牌仅匹配该环境、项目令牌仅匹配该项目、全局令牌不限；作用域不符/过期/吊销返回 401/403。

### 2.5 开放触发 API（本期纳入，形成令牌闭环）

- 端点：`POST /api/open/trigger`；鉴权请求头**仅 `Authorization: Bearer <token>`**（经典 Bearer 模式；不接受其他自定义鉴权头；令牌格式见 §2.4，前缀 `glo_`/`pro_`/`env_` 必须与作用域一致）。
- 请求体：`{ "ruleId": "1842000000000000012", "branch": "...", "tag": "...", "commit": "...", "actor": "...", "params": { ... } }`；`ruleId` 必填且为雪花 ID **字符串**（服务端同时拒绝非数字/越界/不存在的 ID），其余为触发参数（可空），注入 `OB_TRIGGER_*`。
- 处理闭环：解析 `Authorization: Bearer` 令牌（格式/哈希匹配 + 过期/吊销检查）→ 按规则目标（项目+环境）校验是否命中最高优先级有效令牌层级与作用域 → 读取启用规则（唯一条件）→ 创建 1 条 `TRIGGER` 任务（来源 `OPEN_API`）→ 触发历史与任务来源展示；不直传任意来源分支绕过规则。
- 响应：成功 `202` 返回 `{historyId:"...", status:"TASK_CREATED", taskId:..., ruleId:"...", source:"OPEN_API"}`（2.5 新增雪花 ID 一律字符串）；项目忙碌 `409`（历史 `BUSY_SKIPPED`，不排队）；令牌缺失/格式非法/无效 `401`、过期/吊销/作用域或生效层级不符 `403`、规则不存在 `404`、参数错误 `400`；鉴权失败与未匹配同样记触发历史。
- 与 Webhook / Cron 共用同一触发规则、唯一条件、任务执行链、触发历史与 `OB_TRIGGER_*` 注入；令牌明文不写日志/错误/审计详情。

## 3. 验收要点

- 触发规则必选收口、唯一条件防重、唯一条件+参数生成任务、忙碌跳过记录、`OB_TRIGGER_*` 注入。
- Webhook：push/tag/MR merged 命中、验签失败拒绝、去重、自动分支忽略、异步创建任务、非匹配事件记录。
- Cron：预置生成器/手输/校验/下次时间、启停/立即执行/历史、重启后调度恢复。
- 多级令牌：三级作用域与优先级、过期与删除生效、无个人级、日志不泄露。
- 开放触发 API 闭环：Bearer 令牌鉴权（401/403 越权/过期/吊销/层级不符）→ 按雪花 ruleId（字符串）命中唯一规则 → 创建 TRIGGER 任务（202）/忙碌跳过（409）→ 触发历史（OPEN_API）与任务触发来源；不绕过规则直建任意来源分支的分支任务。
- 令牌值等值搜索：粘贴完整 token 精确命中（区分大小写/不模糊）；非法/不匹配返回空列表；查询值不写 URL/日志；与其它筛选 AND 组合。
- 令牌格式/存储：`glo_/pro_/env_` 前缀 + 15 位大小写字母数字混合随机串（总长 19，至少含三类字符）；列表默认掩码为 `前缀 + 15 个 *`，点击「查看」可多次查看/复制明文（仅 ADMIN、无额外确认）；创建成功响应返回明文；日志/错误/审计无明文。
- 雪花 ID：2.5 新增对外主键（trigger_rule/trigger_history/trigger_token）为雪花 BIGINT，非自增、删除不复用；JSON 字符串传递；生成器单测覆盖唯一性/并发/时钟回拨。
- Git 平台 Webhook 鉴权：GitHub Secret→X-Hub-Signature-256；GitLab Secret token→X-Gitlab-Token（≥17 可用 Authorization: Bearer）；Gitee 密码/签名 X-Gitee-Token；通用 HTTP 使用 Authorization: Bearer；URL 不携带 token 参数。
- 项目令牌限定环境（不选=全部环境可用，选了=仅指定环境可用；未覆盖环境回退全局）、PUSH 分支过滤可选（来源分支集合非空时可留空）、令牌「复制为」各平台/开放 API 的 Linux 换行 curl、模态弹窗日期输入不溢出与全局表单/弹窗细节优化。

## 4. 不在本迭代

- 分支创建/删除事件、自定义脚本触发（归 Sprint 3.x）；SVN 触发事件（与 Sprint 2.6 同步落地）。

## 5. 原型（2026-12-29，已设计并实现）

- 文件：`doc/pencil/on-build-sprint2.5.epgz`（由上一迭代 `doc/pencil/on-build-sprint2.1.epgz` 复制并重命名后修改；每个迭代独立文件，每个大版本最多保留最近 5 个 Pencil 文件）。
- 页面：`00.3-Sprint2.5功能与页面规划`、`09-触发规则`、`09.1-弹窗-新增触发规则（Webhook 事件）`、`09.2-弹窗-Cron定时规则`、`09.3-触发历史`、`09.4-令牌管理`、`09.5-弹窗-新增令牌`、`09.6-弹窗-令牌明文（可多次查看）`、`09.7-Webhook接入`、`09.8-开放触发API`、`10-用户管理`。
- 全局调整：`doc/pencil/on-build-sprint2.5.epgz` 中全量页面顶栏更新为 9 主 tab（项目 / 任务 / 步骤 / 环境 / 凭证 / 触发 / 审计日志 / 用户管理 / 个人设置）；任务详情（02.2/02.4）摘要新增「触发来源 / 触发变量」行并移除已取消的「撤销来源」入口；删除 `01.14-弹窗-撤销来源分支`；新增顶层用户管理原型页与 Webhook/令牌/触发历史/开放触发 API 原型。
- 原型规则口径：环境必选；项目与来源分支集合至少选一个（可同时选择）；事件类型与过滤参数确定；唯一条件按（环境 + 项目 + 归一化来源集合 + 事件类型 + 过滤参数）归一化判重。

## 6. 实现与验证（2026-12-29）

### 6.1 实现范围

- **数据库**：`schema.sql` 末尾 schema v5 幂等 DDL（`trigger_token` / `trigger_rule` / `trigger_history` / `webhook_delivery`，主键 `BIGINT` 非自增；`merge_task` 追加 `trigger_rule_id` / `trigger_rule_name` / `trigger_source` / `trigger_event_type` / `trigger_branch` / `trigger_tag` / `trigger_commit_sha` / `trigger_actor` / `trigger_mr_id` / `trigger_delivery_id` / `trigger_params`）；`DatabaseInitializer` 按 v3 → v4 → v5 递进校验并记录 `schema_version=5`，双跑幂等。
- **雪花 ID**：`common/SnowflakeIdGenerator`（epoch `2025-01-01T00:00:00Z`，41+5+5+12，线程安全、时钟回拨保护）；配置键 `one-build.id.datacenter-id` / `one-build.id.worker-id`；`ruleId` / `trigger_history.id` / `trigger_token.id` 对外一律字符串。
- **后端模块**：
  - `com.onebuild.token`：固定格式 `glo_/pro_/env_` + 15 位随机串、SHA-256 唯一哈希 + AES-GCM 密文、列表掩码、管理员多次查看明文（`Cache-Control: no-store`）、`POST /api/trigger-tokens/search` 精确等值搜索（body 传值、SHA-256 匹配、不落审计/日志）、吊销/删除、`Authorization: Bearer` 认证、环境 > 项目 > 全局三级优先级与同级轮换。
  - `com.onebuild.triggerrule`：规则 CRUD 与收口校验（环境必选、项目与来源分支至少一项、事件类型单选、过滤参数/CRON 校验、来源规范化、唯一条件 409）、Cron 预览与 `TriggerScheduler` 调度（启停/更新重建、generation 防重复）、立即执行、触发历史查询与统一执行编排（`PROJECT_BUSY` → `BUSY_SKIPPED`）。
  - `com.onebuild.webhook`：`POST /api/webhooks/{provider}`（GitHub `X-Hub-Signature-256` HMAC、GitLab `X-Gitlab-Token`/Bearer、Gitee `X-Gitee-Token` 密码/签名 ±1h、Gitea `X-Gitea-Signature`/Bearer、通用 HTTP Bearer）、`deliveryId` 去重、`auto_merge/` 忽略、push/tag/MR merged 归一化、验签失败 401/403 记 `SIGNATURE_FAILED`、忙碌 409 记 `BUSY_SKIPPED`；`POST /api/open/trigger`（Bearer + 雪花 `ruleId` 字符串，202/400/401/403/404/409 状态矩阵、规则过滤/来源集合约束、失败与未匹配记历史）。
  - **任务集成**：`TriggerTaskContext`、`MergeTask.trigger*`、`TaskService.createTriggerTaskFromRule`、`TaskOrchestrator` 注入 `OB_TRIGGER_*`、`SecurityConfig` 放行与 ADMIN/CSRF 规则。
- **前端**：9 主 tab（新增仅管理员可见的第 9 主 tab「触发」）；`triggers.html` / `js/triggers.js` / `css/triggers.css` 含触发规则（动态事件筛选、Cron 预置与下次时间预览、唯一条件 409 提示）、触发历史、令牌管理（POST body 精确搜索、掩码、多次查看/复制、新增/吊销/删除）、Webhook 接入、开放 API 说明五个子页；任务详情摘要展示触发来源；审计对象类型补 `TRIGGER_RULE` / `TOKEN`；`FrontendContractTest` 扩展为 9 页 / 9 tab 并新增 2.5 静态契约。
- **文档**：`doc/需求文档.md` v1.16、`doc/开发规范.md` §11/§12、`README.md`、`doc/use/功能使用手册_v1.md` 同步。

### 6.2 验证记录

- `mvn clean test`（JDK17，最终全量回归）：**312 tests / 0 failures / 0 errors / 0 skipped（61 个测试类）**，日志 `.code/state/20261229-sprint2.5/fulltest.log`；新增用例覆盖雪花生成器（唯一/并发/布局/时钟回拨）、令牌格式/掩码/多次查看/精确搜索/过期吊销/三级优先级、触发规则必选收口/唯一条件/CRON 预览/立即执行/忙碌跳过/历史、Webhook 各平台验签与去重/auto_merge 忽略/忙碌 409、开放 API 202/400/401/403/404/409、Cron 调度触发与停用、`OB_TRIGGER_*` 注入，以及 schema v5 幂等/旧库升级结构断言；体验优化追加项目令牌限定环境（生效/回落/非法 400）、令牌 snippets（六平台键、Linux 续行、GitHub/Gitea 签名、仅 ADMIN）、PUSH 无 branchFilter 按来源分支匹配（Webhook/开放 API）与 UI 细节契约用例。
- `mvn -q -Dtest=FrontendContractTest test`：9 页面 / 9 tab、triggers 静态契约、任务触发来源字段、文档措辞约束与 UX 细节契约通过（21 tests）。
- 浏览器冒烟（本地 `../test-support/e2e` Playwright + headless Chromium，真实启动打包 jar）：体验优化后 **37 PASS / 0 FAIL**，日志 `.code/state/20261229-sprint2.5/e2e-ux-smoke.log`（此前 2.5 基线冒烟 24 PASS 亦通过）；覆盖 9 主 tab、规则 UI 新增与 PUSH 分支过滤可选校验、Cron 预览、立即执行/任务触发来源、触发历史、项目令牌限定环境多选与文本日期格式校验、掩码/两次查看/精确 POST 搜索、复制为 curl 六平台弹窗与剪贴板 Linux 换行内容（GitHub/Gitea 签名、开放 API ruleId）、Webhook/开放 API 说明、星号同行与单选组对齐、1280x720 弹窗 ≤90% 视口、1920/1280 无横向溢出、普通用户隐藏与重定向、console/page error=0。
- 未覆盖项：真实公网 Git 平台 Webhook 投递（使用本地 MockMvc 签名/事件夹具离线验证）；上述未覆盖按未验证处理，不按通过计。


## 7. 体验优化（2026-12-29）

- **日期输入**：令牌过期时间避免原生 `datetime-local` 弹层溢出模态卡片/视口，统一为受约束的输入与格式提示/校验（后端接受 `yyyy-MM-dd HH:mm:ss` 或 `yyyy-MM-ddTHH:mm`），1280x720 与 1920x1080 下无溢出。
- **项目令牌限定环境**：新增令牌弹窗在作用域为 `PROJECT` 时可多选限定环境（不选=该项目全部环境可用；选了=仅所选环境可用；`GLOBAL`/`ENVIRONMENT` 不显示且不提交）；后端 `trigger_token.environment_ids`、视图 `environmentIds`、`scopeLabel` 同步；生效判定：环境令牌 > 覆盖目标环境的项目令牌 > 全局（未覆盖环境回退全局）。
- **PUSH 分支过滤可选**：已填写来源分支集合时 `branchFilter` 可留空（按来源分支集合精确匹配推送分支）；项目与来源分支集合均为空时仍必填；前端标签/提示/校验与后端一致。
- **「复制为」快捷弹窗**：令牌列表每行新增「复制为」，弹窗提供 GitHub / GitLab / Gitee / Gitea / 通用 HTTP / 开放 API 六个按钮，点击直接复制对应平台 curl 命令（Linux 换行 `\n` + `\` 续行，含鉴权头/签名/示例负载）；后端仅 ADMIN `GET /api/trigger-tokens/{id}/snippets?origin=...`，令牌值不进入 URL/日志/审计，响应 `Cache-Control: no-store`。
- **全局 UI 细节**：必填红星与标签同行不换行、单选/复选组对齐与间距、表单网格/提示/按钮基线、弹窗 ≤90% 视口且内容区滚动、表格/筛选/操作列在 1280/1920 无横向溢出；UI 检查教训固化至 `doc/开发规范.md` §12。
