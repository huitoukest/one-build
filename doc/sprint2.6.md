# Sprint 2.6：SVN 全链路与 SVN 触发事件（需求已对齐并实现）

> 状态：**需求已对齐（2026-12-30，用户确认），已实现并通过验收（2026-12-30）**；原型、实现与验证记录见 §5–§7。
> 依据：`doc/需求文档.md` v1.17、`doc/sprint2.md`、`doc/开发规范.md`、`doc/sprint4.md`（历史草案）。
> 依赖：Sprint 2.5 统一触发规则与多级令牌；Sprint 2.4 归属预留；Sprint 2.3 任务/项目锁与统一步骤模型。

## 1. 迭代目标

在 Git 之外支持 SVN 仓库接入与完整合并/提交/部署闭环，并复用统一触发规则、多级令牌、清理、步骤、任务与锁体系。

## 2. 功能点（已确认口径）

### 2.1 RepoProvider 抽象

- 抽象 Git/SVN 共用仓库能力：连通性校验、基准/来源/目标存在性与元数据、分支/路径列表、目标命名、合并/落盘/提交、工作空间（工作副本）准备、单步测试根、目录树、清理枚举/删除。
- 项目、合并、工作空间、任务编排、步骤测试、清理、目录树、前端契约按 `RepoType` 分派 provider；Git（`FILE_PATH`/`GIT_HTTP`/`GIT_SSH`）接口、状态机、字段语义、文案与测试行为不变。
- 沿用 CLI 模式（不新增 Java SVN 依赖；如需新增依赖先确认）；SVN CLI 版本要求 ≥1.10（`--password-from-stdin`），建议 1.14+。

### 2.2 SVN 项目接入与凭证

- `RepoType` 新增 `SVN`；支持地址：`svn://`、`svn+ssh://`、`http://`、`https://`、`file://`（`file://` 亦用于本地夹具）；URL 禁止内嵌凭据（拒绝 `://user:pass@`）。
- 凭证复用现有体系与加密/脱敏：
  - 匿名（凭证可空）；
  - `USERNAME_PASSWORD`：用于 `svn://`、`http(s)://`（用户名必填）；
  - `SSH_KEY`：用于 `svn+ssh://`（必须绑定 SSH_KEY，沿用私钥规范化/临时 600/known_hosts/脱敏）；
  - `TOKEN` 不适用于 SVN（明确错误提示）；`svn+ssh://` 不支持密码交互认证。
- 保存/编辑/校验/SVN 凭证测试执行真实连通性校验（带凭证 `svn info`/`svn list` 等），失败返回 400 + 脱敏分类原因且不落库；凭证测试结果回写最近测试时间/结果；SVN 项目变更地址/基准路径/凭证时重新校验；忙碌时禁止修改仓库/基准路径/凭证（409 PROJECT_BUSY）。
- 基准路径（复用 `base_branch` 存储）默认 `/trunk`，须为仓库中存在的目录；项目元数据（最后提交时间/提交人）由 SVN 查询。
- `autoPush` 对 SVN **不适用**（始终提交目标路径）：前端禁用并提示；接口兼容字段但按开启语义处理；不纳入 `AUTO_PUSH_REMOTE` 计划。
- 服务端需安装 `svn` CLI：启动时检测缺失则记录 WARN 提示（不阻断 Git 功能）；SVN 相关操作返回明确错误（非 5xx）；使用手册/配置说明标注前置要求与版本要求。
- 凭证安全注入：`--username` + `--password-from-stdin`（Subversion ≥1.10）、`--non-interactive`、`--no-auth-cache`、独立临时 `--config-dir`；`svn+ssh` 通过 `SVN_SSH` 复用 SSH 临时私钥/known_hosts/脱敏；密码/私钥/令牌不得出现在命令行参数、日志、错误、任务输出或接口响应；临时材料用后清理。
- 启动/测试夹具：本地 SVN 夹具可在 `../test-support/{svn项目文件夹}` 建立（仅本地测试，不提交、不复制进仓库）。

### 2.3 SVN 分支/路径浏览与选择

- 路径统一规范为仓库根相对路径并带前导 `/`（如 `/trunk`、`/branches/a1`、`/branches/auto_merge/a1_a2_<hash>`）；禁止空、`..`、控制字符、末尾 `/`；规范化去重与 ASCII 升序排序。
- 项目页提供 SVN 路径浏览：支持从仓库根浏览 `/trunk`、`/branches`、`/tags` 及子目录；列表展示名称、类型（目录）、最后提交修订号/提交人/时间；分页（默认 20）、排序（默认最后提交时间新→旧，支持名称升/降序）、选择与上限（来源路径上限沿用 `one-build.merge.max-branches=20`）。
- 基准路径单选（须存在；默认 `/trunk`，可修改）；来源路径多选（须存在、不得等于基准路径、不超过上限）；已选来源展示可移除 chips；按「项目 + 环境」恢复上次选入（所有人共享）；最近成功来源以灰色 chip 展示，不自动选入；缓存与手动刷新沿用分支列表 B 方案（SVN 路径列表缓存，项目变更/任务结束/清理后失效，`FILE_PATH` 不适用）。
- 目标路径命名：非空来源时 `<branches-root>/<merge.branch-prefix><slug>_<suffix>`，默认 `/branches/auto_merge/<slug>_<6位哈希>`；`<branches-root>` 由 `one-build.svn.branches-root` 配置（默认 `/branches`）；`slug` 取来源路径末段以 `_` 连接并清洗非法字符；`suffix` 按既有 base+来源规范化哈希规则生成（碰撞延长 6→8→10，长度上限校验）；空来源时目标路径=基准路径；目标路径在项目页展示/可复制；来源/基准变化时目标路径随之变化。
- 项目表单/详情文案对 SVN 显示「基准路径 / 来源路径 / 目标路径」，Git 保持「分支」文案；路径展示统一为带前导 `/`。

### 2.4 SVN 合并、冲突与提交

- 空来源：目标路径=基准路径，不合并/不提交，直接准备基准路径工作副本并执行步骤。
- 非空来源（用户确认与 Git 对齐，前缀保留）：
  1. 目标路径不存在时，以基准路径当前修订执行 `svn copy` 创建目标路径并提交（提交信息含任务与目标路径，不含凭据）；已存在则复用，不删除重建、不覆盖历史。
  2. 在一次性临时工作副本 `<home>/tmp/svn-merge-<taskId>-<nano>` 中执行合并（结束/失败/冲突/取消均清理）。先 `svn merge` 同步基准路径新提交（已最新/已合并按 mergeinfo 跳过），再按来源路径 ASCII 升序逐个 `svn merge --accept postpone` 自动合并。
  3. 冲突检测：`svn merge --accept postpone` 冲突时退出码可能为 0，**必须解析 `svn status --xml`**（内容冲突 `item="conflicted"`、属性冲突、树冲突等）判定；记录冲突来源路径（基准路径或来源路径）与冲突文件/树冲突路径；随后 `svn revert -R` 回退本次未提交合并且不调用 `svn resolve`，不提交冲突标记或未解决内容。
  4. 前缀保留：每个来源路径合并无冲突后即提交到目标路径（提交信息 `one-build: merge <source> into <target> (task <taskId>)`），记录提交后目标修订号；冲突来源不提交，目标路径保留此前已提交的基准同步/来源前缀与已创建的目标路径副本（基准状态）。冲突前提交/落盘失败仅告警，不改变 `CONFLICT` 终态（同 Git 语义）。
  5. 重试：复用目标路径与 `svn:mergeinfo`，已合入修订自动跳过；人工在目标路径解决冲突并提交后，工具重试识别 mergeinfo 并继续剩余来源；不 force、不覆盖远端他人提交；过时/分叉提交失败给出脱敏原因与重试提示。
- 不 force：严禁 `--force`；合并不得使用 `--ignore-ancestry`（保留合并跟踪）；不自动解决冲突；`svn commit` 失败（服务端 hook 拒绝、无权限、过期等）保留现场并返回脱敏原因。
- 任务记录：目标路径（`auto_branch` 存目标路径）、基准/来源路径（`base_branch`/`source_branches`）、基准/目标修订号、冲突来源路径、冲突文件/树冲突路径与提交信息；不记录凭据。
- 内置步骤映射：SVN 的 AUTO1=检查/连通性/获取基准与来源修订；AUTO2=合并、冲突处理、提交 + 准备持久工作副本；AUTO3 不纳入计划（日志说明 `SVN` 无独立远端推送步骤，已随合并提交）；`TRIGGER` 成功 `SUCCESS`、纯 `MERGE` 成功 `MERGED`；提交阶段 stage=`PUSH`、失败阶段 `PUSH`，合并/准备失败 `MERGE`/`PREPARE`，`failed_step_index` 为 AUTO2 统一序号。
- 处理指引：冲突区/任务详情提供基于实际目标路径与冲突来源路径的 SVN 处理命令（`svn checkout` 目标路径 → `svn merge <source>` → 人工解决 → `svn resolve --accept working <file>` → `svn commit`），提示完成后回工具重试；`doc/需求文档.md` 附录 B 增补 SVN 模板。

### 2.5 SVN 工作空间与步骤复用

- 持久工作副本：目录仍为 `<workspaceRoot>/<projectId>_<cleanName20>`（默认根/Windows 盘解析/目录名清洗/改名/purge 规则同远程 Git）。
- 准备规则（每次 TRIGGER 的 AUTO2 准备子阶段；`MERGE` 纯合并任务不准备）：
  1. 首次/工作副本不存在：清理残留并 `svn checkout <目标路径URL>@<目标修订或 HEAD> <workspace>`；
  2. 已有工作副本：`svn cleanup` → `svn revert -R .` → 目标路径变化时 `svn switch --ignore-ancestry --accept postpone <目标路径URL>` → `svn update --accept postpone -r <目标修订>`；
  3. 以 `svn status --xml --no-ignore` 解析并删除未版本控制项（`unversioned`），保留 ignored（`ignored`）与 `.svn`；之后可再 `svn cleanup`；
  4. 目标修订解析：空来源=基准路径最新/基准修订；非空来源=合并提交后的目标路径最新修订；失败明确报错不输出凭据。
- 失败/超时/取消保留现场，下次触发准备重新执行上述重置；非触发操作（目录树/单步测试/项目编辑/路径浏览）不重置持久工作副本。
- 目录树：根为持久工作副本路径（SVN 同 `<workspaceRoot>/<projectId>_<cleanName20>`）；跳过 `.svn` 与 `.git`；未初始化返回 `available=false` 与原因；防越界/单层上限等复用。
- 单步测试：类型 1 仍在初始化目录执行；类型 3/4 对 SVN 项目在 `<home>/tmp/test-<id>-<nano>` 临时 checkout 基准路径执行一次并 `finally` 删除，不触碰持久工作副本；内置步骤仍返回 400；测试需项目锁空闲。
- 步骤/变量复用：预处理类型 1、自定义类型 3、结束前类型 4、验证步骤、超时、取消、项目锁、日志、回收/恢复/彻底清理、初始化目录均复用现有框架；SVN 变量：
  - `OB_BASE_BRANCH`=基准路径、`OB_AUTO_BRANCH`=目标路径、`OB_SOURCE_BRANCHES`=来源路径集合（逗号分隔）；
  - `OB_COMMIT_SHA`=目标修订号（字符串）、`OB_BASE_REVISION`=基准修订号、`OB_TARGET_REVISION`=目标修订号；`OB_WORKSPACE`=持久工作副本根；
  - 触发任务额外注入 `OB_TRIGGER_REVISION`（事件修订号）与 `OB_TRIGGER_CHANGED_PATHS`（变更路径 JSON 数组字符串），`OB_TRIGGER_EVENT=SVN_COMMIT`，其余 `OB_TRIGGER_*` 同 2.5。
- 回收/彻底清理/改名/URL 或类型变更：清理持久工作副本与 `{projectId}_*` 遗留目录、初始化目录；无 bare 缓存；**绝不删除 SVN 仓库内容**。

### 2.6 SVN 触发事件与清理联动

- 新事件类型 `SVN_COMMIT`（单选，新增）：
  - 复用 2.5 触发规则收口：环境必选；项目与来源路径集合至少选一个；事件类型与过滤参数确定；条件 AND；唯一条件 `(环境, 项目, 归一化来源路径集合, SVN_COMMIT, 路径过滤 pathFilter)`；Git 规则既有唯一条件键保持兼容。
  - 规则来源集合复用 `source_branches` 存路径（规范化升序去重，最多 20，绑定项目时不得包含基准路径）；`pathFilter` 为 `*`/`?` 通配，匹配仓库根相对变更路径：来源路径集合非空时 `pathFilter` 可空（空=按来源路径前缀匹配）；来源路径集合为空时 `pathFilter` 必填。
  - `SVN_COMMIT` 仅匹配 SVN 项目；Git 事件（PUSH/TAG/MR_MERGED）不匹配 SVN 项目；规则可绑定 SVN 项目，或未绑定项目时按来源路径集合/路径过滤匹配 SVN 项目的提交。
  - 匹配：忽略自动目标路径前缀下的变更路径（`<branches-root>/<merge.branch-prefix>`，防止自动合并/清理自触发）；存在变更路径同时满足来源路径条件（为空或等于/位于某来源路径之下）与 pathFilter（为空或通配命中）即命中；命中后按规则目标环境/来源路径创建 1 条 `TRIGGER` 任务；来源路径为空则本次部署基准路径（不合并）。
- post-commit hook：
  - 端点 `POST /api/webhooks/svn`（provider=`svn`，复用 `/api/webhooks/**` 匿名放行 + CSRF 豁免；URL 不携带令牌）；请求体 `{ "projectId": <可选>, "repository": "<仓库路径或 URL>", "revision": <修订号> }`；服务端优先按 `projectId`、否则按仓库 URL/根匹配已启用 SVN 项目，校验修订号后用项目凭证执行 `svn log --xml -v -r <revision>` 获取提交人/变更路径；参数或修订非法 400 并记历史。
  - 鉴权：`Authorization: Bearer <触发令牌>`，按 2.5 多级令牌（环境 > 项目 > 全局、作用域、过期/吊销、同级轮换）对命中规则目标校验；失败 401/403 并记触发历史 `SIGNATURE_FAILED`/`AUTH_FAILED`，不建任务不重试；令牌明文不进 URL/日志/历史/错误。
  - 服务端/使用手册提供 `hooks/post-commit` 模板：取 `$1` 仓库路径、`$2` 修订号，`curl --max-time 10` POST JSON 至 `/api/webhooks/svn`，头 `Authorization: Bearer <令牌占位>`；令牌由管理员填入脚本，不写入文档示例明文；模板失败不阻塞/不回滚提交（`|| true`）；脚本权限建议 700；Windows SVN 服务端提供等价批处理/可执行脚本说明。
  - 去重：`webhook_delivery` 唯一键 `(provider=svn, deliveryId="<projectId>:<revision>")`；重复投递记触发历史 `DEDUP_SKIPPED`，返回已接受，不重复建任务；hook 与轮询共用去重键。
- 修订轮询兜底：全局调度器按配置 `one-build.svn.poll.enabled`（默认 `true`）与 `one-build.svn.poll.interval-seconds`（默认 60）轮询启用且未删除的 SVN 项目；首次轮询建立基线（当前 HEAD，不回放历史）；之后发现新修订按修订号升序逐条处理（每轮上限 `max-revisions-per-cycle` 默认 50，超出下轮续）；每项目持久化最后已处理修订；轮询为内部兜底不要求外部令牌，复用同一规则匹配/任务创建/去重/历史/忙碌跳过；任何项目轮询失败仅日志/告警，不影响其他项目与 Git。
- 触发历史与事件参数：`eventType=SVN_COMMIT`，`source=WEBHOOK`（hook）/`SVN_POLL`（轮询）/`MANUAL`；事件摘要含 revision、提交人、变更路径摘要；`deliveryId=<projectId>:<revision>`；结果枚举复用（`TASK_CREATED`/`BUSY_SKIPPED`/`UNMATCHED`/`DEDUP_SKIPPED`/`AUTH_FAILED`/`SIGNATURE_FAILED`/`ERROR`）；任务记录 `trigger_event_type=SVN_COMMIT`、`trigger_revision`、`trigger_changed_paths`、`trigger_actor` 及既有触发字段；步骤注入 `OB_TRIGGER_REVISION`/`OB_TRIGGER_CHANGED_PATHS` 等。
- 清理联动：SVN 自动目标路径纳入现有 `branch_cleanup_policy` 与保护规则（默认包含范围由 `<branches-root>/<merge.branch-prefix>` 派生，默认 `/branches/auto_merge/`）；列表/最后提交时间经 SVN 查询，删除经 `svn delete <目标路径URL> -m ...` 提交（无 force、带认证/脱敏）；保护基准路径、当前/运行中任务目标路径、`auto_branch` 最近使用、保留最近 N；dry-run 只读；审计 `CLEANUP/BRANCH`；Git 清理不变。

### 2.7 数据库与界面适配

- Schema v6：`schema.sql` 幂等追加 + `DatabaseInitializer` 升 6 并校验（双跑幂等、旧库可升级）；新增 SVN 所需字段/索引（详细字段在设计中固化：任务基准/目标修订号与触发修订/变更路径、触发规则 `path_filter`、SVN 轮询基线/元数据等）；新表/新对外主键若新增沿用雪花 ID 规范；既有字段/Git 语义不变；`auto_branch` 复用存路径。
- 界面仍保持 **9 主 tab**（不新增 tab）：项目表单地址类型新增 `SVN`、基准路径/来源路径/目标路径文案与路径浏览器（trunk/branches/tags 浏览/分页/排序/多选/上限/已选 chips）；`autoPush` 对 SVN 禁用并提示不适用；项目详情显示路径/当前目标路径/最近任务/冲突区与 SVN 处理命令；步骤详情目录树跳过 `.svn`；任务页显示路径/修订号/冲突来源与冲突文件/事件修订号与变更路径；触发页规则新增 `SVN_COMMIT`（来源路径多选/路径过滤）、历史展示修订号/变更路径、Webhook 接入子页增加 SVN post-commit hook 模板与轮询说明（令牌「复制为」可选增加 SVN hook 示例）；清理策略/预览适配 SVN 路径。
- 前端约束不变：本地 Bootstrap 5.3、无 CDN/构建链、无外部 https 外链；1280×720–3840×2160 无横向溢出、弹窗 ≤90% 视口、console error=0。
- 原型：`doc/pencil/on-build-sprint2.6.epgz` 由 `on-build-sprint2.5.epgz` 复制并修改并已保存到磁盘（原 2.5 的 95 个包内条目增至 103 个，新增 4 个页面与缩略图）；新增 `00.4-Sprint2.6功能与页面规划`、`01.15-弹窗-SVN路径浏览与选择`、`02.5-任务详情-SVN合并冲突`、`09.9-弹窗-新增触发规则（SVN提交事件）`，并同步更新 `00.1`、`01.1`、`01.2`、`09`、`09.1`、`09.3`、`09.7`、`01.13`、`03.1`；已逐页预览通过，原型说明块不进入实际界面。

## 3. 验收要点

- 本地 SVN 夹具（`../test-support/{svn项目文件夹}`，`file://`/`svnserve`；需 `svn`/`svnadmin`/`svnserve`/`svnlook` CLI）完成：SVN 项目校验/创建/编辑、凭证类型匹配与脱敏、路径浏览/分页/排序/选择/上限/缓存刷新、目标路径生成与稳定哈希。
- 合并成功：目标路径创建副本、基准同步、来源按序合并并逐来源提交；目标内容正确、含 `svn:mergeinfo`；纯 MERGE 任务 `MERGED`；空来源部署基准路径；autoPush 不适用。
- 冲突：`CONFLICT`、`failed_stage=MERGE`、`failed_step_index`=AUTO2 序号、记录冲突来源路径与冲突文件；`svn revert` 回退未提交合并且**不提交冲突标记/冲突内容**；目标路径保留冲突前已提交前缀；冲突处理指引命令可复制；人工解决并提交后重试成功；不 force。
- 工作空间：首次 checkout、后续 cleanup/revert/switch/update、未版本控制项删除、ignored 保留、失败保留现场、下次触发重置、单步测试临时目录清理、目录树跳过 `.svn`、变量注入、锁/日志/取消/超时/回收/彻底清理均符合口径；Git 工作空间不回归。
- 触发事件：post-commit hook 模板可回调 `/api/webhooks/svn`，Bearer 令牌按环境/项目/全局层级与作用域/过期/吊销校验；命中规则创建任务、未命中/鉴权失败/重复/忙碌记历史；修订轮询基线不回放、新提交逐条处理、hook 与轮询去重、自动目标路径提交自触发被忽略；`pathFilter` 与来源路径匹配、事件修订号/变更路径进入任务与 `OB_TRIGGER_*`；清理策略列出/删除/保护/dry-run/审计正确。
- 安全：SVN 密码不出现在命令行参数/日志/错误/任务输出/接口响应/缓存，使用 `--password-from-stdin` + `--no-auth-cache` + 临时 config-dir；SSH 私钥临时 600 用后清理；令牌不落 URL/日志/历史；所有错误脱敏。
- Git 全量回归：现有 312 tests 全绿 + 新增 SVN 用例；`FrontendContractTest` 更新后通过（9 tab 不变）；Git 浏览器 E2E 冒烟不回归。
- 未覆盖/未验证项明确标出，不按通过计。

## 4. 不在本迭代

- Git 分支创建/删除事件、SVN 高级钩子管理（多钩子/管理界面）、外部 CI 触发（归 Sprint 3.x 或远期）。
- HTTP/JENKINS 步骤、回调协议/状态跟踪、`${secret.NAME}`、远程 SSH 部署、外部通知、自定义脚本触发（Sprint 3.x）。
- SVN 冲突自动解决、强制推送/`--force`、个人级令牌、新增主 tab。
- 不新增第三方依赖（如需新增先确认）。

## 5. 环境与前置（已落实）

- Subversion CLI 1.14.5 已可在 PATH 使用（`svn`/`svnadmin`/`svnserve`/`svnlook` 等，来源：本机 TortoiseSVN 1.14.9 缓存的 command line client tools 组件）；`--password-from-stdin` 可用。
- 本地 SVN 测试夹具：Java 集成测试使用 JUnit 临时目录内 `svnadmin create` + `file://` 仓库（离线、无需服务，不提交/不复制进仓库）；浏览器 E2E 使用 `.code/tmp/` 下本地临时仓库（已忽略目录，仅本地）。
- 已核实：`svn merge --accept postpone` 冲突时退出码可能为 0 → 必须解析 `svn status --xml`；`svn revert -R` 可回退冲突；仅 `svn:mergeinfo` 属性变化时回退并跳过，不产生空提交。

## 6. 详细设计与实现（2026-12-30）

### 6.1 后端结构与契约

- **RepoProvider 抽象**（`com.onebuild.repo`）：`RepoProvider` 定义校验、分支/路径列表、目标存在性/清理、检查、合并/提交、工作空间/工作副本准备、独立推送步骤、目标命名、修订解析与路径浏览；`GitRepoProvider`/`SvnRepoProvider`/`RepoProviderRegistry` 按 `RepoType` 分派，Git 既有调用路径行为保持不变。
- **SVN 核心**（`com.onebuild.svn`）：`SvnPaths`（路径规范化/URL 拼接/自动目标前缀）、`SvnAuthProvider`+`SvnAuthSession`（匿名/USERNAME_PASSWORD/SSH_KEY，临时 config-dir 与 SSH 临时材料，`--password-from-stdin`/`--no-auth-cache`）、`SvnCommandRunner`（超时/取消/脱敏/独立环境）、`SvnService`（连通性、路径浏览、修订读取、合并/冲突/逐来源提交、工作副本准备、清理/单步测试检出）、`SvnErrorMapper`（错误分类与脱敏）、`SvnRevision`/`SvnChangedPath`/`SvnPathEntry`。
- **数据与迁移**（Schema v6）：`schema.sql` 幂等追加 `trigger_rule.path_filter`、`project.svn_last_revision`、`merge_task.trigger_revision`/`trigger_changed_paths`/`base_revision`/`target_revision`/`conflict_source`/`conflict_files` 与 `idx_task_trigger_revision`；`DatabaseInitializer` 升版本 6 并校验列/索引，旧库可升级、双跑幂等、失败回滚。
- **合并口径**：目标路径 `/branches/auto_merge/<slug>_<hash>`（`one-build.svn.branches-root` 可配）；一次性临时工作副本内先同步基准再按来源 ASCII 升序 `svn merge --accept postpone`，每个来源无冲突即提交保留前缀；冲突必须解析 `svn status --xml`（含内容/属性/树冲突，兼容 merge 退出码 0），`svn revert -R` 回退且不提交冲突内容/标记，记录冲突来源路径、冲突文件与基准/目标修订；仅 `svn:mergeinfo` 变化的来源视为已合入并跳过；全程无 `--force`、合并无 `--ignore-ancestry`。
- **工作空间/单步测试/目录树**：持久工作副本复用 `<workspaceRoot>/<projectId>_<cleanName20>`；准备时 `cleanup`→`revert -R`→按需 `switch --ignore-ancestry`→`update -r <目标修订>`→`status --xml --no-ignore` 删除未版本控制项并保留 ignored/`.svn`；单步测试临时 checkout 基准路径并在 finally 清理；目录树跳过 `.svn`/`.git`；变量注入 `OB_BASE_REVISION`/`OB_TARGET_REVISION`/`OB_TRIGGER_REVISION`/`OB_TRIGGER_CHANGED_PATHS`（SVN 的 `OB_COMMIT_SHA` 为目标修订号）。
- **SVN 触发**（`com.onebuild.webhook`、`com.onebuild.triggerrule`）：`POST /api/webhooks/svn` 使用 Bearer 令牌（复用多级令牌校验与作用域层级）、按项目凭证执行 `svn log --xml -v -r` 获取提交人/变更路径；`SVN_COMMIT` 规则复用 2.5 唯一条件并新增 `pathFilter`（`*`/`?` 通配；来源路径为空时必填）；匹配前忽略自动目标路径前缀变更防自触发；`webhook_delivery` 唯一键 `(svn, <projectId>:<revision>)` 供 hook 与 `SvnRevisionPoller` 共用；轮询默认 60 秒、首次建基线不回放、每轮上限 50；触发历史记录修订号/提交人/变更路径，任务记录 `trigger_revision`/`trigger_changed_paths`。
- **清理联动**：`BranchCleanupPolicyService` 按项目类型派生默认包含正则（SVN 为 `^\\Q/branches/auto_merge/\\E.*`），`BranchCleanupService` 通过 `RepoProvider` 列出/删除（`svn delete -m` 提交）、保护基准路径/运行中任务目标等；修正清理策略弹窗事件复选框取值（`data-event` 而非 `value`）与 SVN 策略查询有效正则。

### 6.2 前端与文档

- 9 主 tab 保持不变；`index.html`/`projects.js`/`tasks.js`/`triggers.html`/`triggers.js` 及样式适配 SVN 类型、路径浏览弹窗（trunk/branches/tags 导航、分页/排序/选入 chips）、SVN 冲突区与可复制处理命令、`SVN_COMMIT` 规则动态字段与校验、SVN post-commit hook 模板/端点复制、历史筛选 `SVN_COMMIT`/`SVN_POLL`、清理策略目标路径文案与预览。
- 同步更新 `doc/需求文档.md`（v1.17）、`doc/sprint2.md`、`doc/开发规范.md` §13、`doc/use/功能使用手册_v1.md`、`doc/use/后端启动与配置说明.md`、`README.md` 与 `AGENTS.md`（需求基线 v1.17）。

## 7. 验证记录（2026-12-30）

- **后端全量回归**：`mvn -q clean test`（JDK 17，实际退出码 0）**342 tests / 0 failures / 0 errors / 0 skipped（68 个测试类）**；日志 `.code/state/20261230-sprint2.6/fulltest4.log`，明细 `target/surefire-reports`。其中 `Sprint26SvnFlowIntegrationTest` 10、`SvnCoreIntegrationTest` 6、`SvnAuthSecurityTest` 5、`SvnCleanupIntegrationTest` 3、`SvnPathsAndNamingTest` 2、`TriggerRuleMatcherSvnTest` 2、`SchemaV6Test` 1、`SchemaMigrationTest`/`LegacySchemaBootTest`/`TriggerEnvInjectionTest` 共 5、`FrontendContractTest` 22（9 页面/9 tab 与 SVN 前端/文档契约）。
- **浏览器 E2E（SVN，真实打包 jar + headless Chromium）**：**44 PASS / 0 FAIL**，日志 `.code/state/20261230-sprint2.6/svn-e2e6.log`；覆盖 SVN 项目表单/真实 `svn info` 校验/详情文案、路径浏览器根与 `/branches` 浏览及 a1+a2 选入、合并任务 SUCCESS 与目标内容/`svn:mergeinfo`/修订与步骤变量（`OB_AUTO_BRANCH`/`OB_BASE_REVISION`/`OB_TARGET_REVISION`/`OB_TRIGGER_REVISION`/`OB_TRIGGER_CHANGED_PATHS`）、a1+b1 冲突 CONFLICT 与前缀保留/无冲突标记/处理命令、人工解决提交后 UI 重试成功、`SVN_COMMIT` 规则创建与 pathFilter 必填/可选校验、Webhook 说明与 hook 模板/端点复制、hook 创建任务/重复投递 `DEDUP_SKIPPED`/非法 revision 400、触发历史及筛选选项、清理策略有效正则（`^\Q/branches/auto_merge/\E.*`）/1280×720 弹窗 ≤90% 视口/dry-run 预览扫描与保护原因、1280/1920/3840 无横向溢出、console/page error 0。
- **Git 浏览器冒烟**（同一打包 jar，Playwright/headless Chromium）：**37 PASS / 0 FAIL**，日志 `.code/state/20261230-sprint2.6/git-smoke.log`；9 主 tab、触发规则/历史/令牌/Webhook 说明、普通用户权限、9 页面响应式与 console error 0 不回归。
- **专项与增量测试日志**：`svn-core-test7.log`（真实 `file://` CLI 合并/冲突/重试/清理）、`svn-flow-test6.log`（完整触发/冲突/轮询/数据库）、`svn-unit-test5.log` 与 `targeted-test3.log`（路径命名/规则匹配/凭证安全/清理/Schema v6/FrontendContract）。
- **未覆盖/未验证项（按未验证处理，不按通过计）**：① 真实远端 `svn://`/`http(s)://`/`svn+ssh://` 服务端认证未连接实网/实机验证，仅通过 `SvnAuthSecurityTest` 校验命令行不含密码、密码走 stdin、`--no-auth-cache`/临时 `--config-dir`/`SVN_SSH` 临时私钥与清理，以及 `file://` 真实 CLI 全链路验证；② SVN 服务端实际安装并执行 `hooks/post-commit` 脚本未在测试中落地，仅验证 hook 模板文本、`POST /api/webhooks/svn` 的 MockMvc/HTTP 调用、Bearer 层级/作用域与去重/自触发；③ `repository` URL 匹配项目（不传 `projectId`）分支未专项断言；④ 真实 60 秒轮询调度时序未等待实际时钟，验证为 `SvnRevisionPoller.pollOnce()` 基线/新修订/去重与 hook 共键逻辑及 UI/接口触发完整链路。
