# Sprint 2.3 实施与验收结果（v1.7 已实现，本地提交待 push）：统一步骤模型 + 工作空间规则 + autoPush

> 状态：20261219-unified-steps 本轮迭代（v1.7 已实现并本地提交，待 push）。波次 W0.5 文档/原型 → W1+W2 后端 → W3 前端 → W4 浏览器 E2E 均已完成；依赖 Sprint 2.1 验收通过、W0.5 文档评审通过。
> 依据：`需求文档.md` v1.7、`.code/state/20261219-unified-steps/{req.md,design.md}`（REQ-1..12 / AC-1..26 / A-1..A-14 已裁定）、`sprint2.md`（总览）、`sprint2.2.md`（顺延项加注）。
> 与 2.1/2.2 关系：2.1 = 远程 Git + INIT（INIT 在本轮升级为类型 1 预处理步骤）；2.2（回调/状态跟踪/回调驱动步骤/部署时自动分支清理）仍顺延，其 `stepIndex` 语义按本轮统一模型调整（见 `doc/sprint2.2.md` 注记）。本轮不含 2.2 实现。

## 1. 迭代目标

在 Sprint 2.1 本地 + 远程 Git 闭环基础上，把「初始化钩子 + 隐藏的合并/准备/推送阶段 + 业务步骤」重做为**单一统一步骤模型**，并落地工作空间规则与项目级自动推送开关：

1. 所有步骤统一为 `trigger_step` 单一数据源，`stepCategory ∈ {1,2,3,4}`（预处理/自动处理/自定义/结束前）、`sortValue ∈ [0,1000]`、阶段优先 + 同类别排序值升序、统一 0 基 `step_index` 重算。
2. 恰 3 个系统内置自动处理 `AUTO_CHECK_OR_PULL`/`AUTO_MERGE_LOCAL`/`AUTO_PUSH_REMOTE`（默认 10/20/30），系统托管、仅可调排序值且 AUTO1≤AUTO2≤AUTO3。
3. INIT 升级为类型 1 预处理步骤（可多个、统一 CRUD/表单/排序/校验/计数/日志/变量），保留独立初始化目录与 `OB_INIT_DIR`；新增类型 4 结束前步骤（仅成功路径）。
4. 合并与推送拆分：AUTO2 本地合并 + 本地落盘 + 准备工作空间，AUTO3 才远端普通推送（无提前 `pushCreate`、无 force）；项目级 `autoPush` 开关（默认开、仅远程生效）映射 AUTO3 有效启用。
5. 工作空间规则：FILE_PATH 直连 + 触发前切换目标分支 + `reset --hard`/`clean -fd`（保留 ignored、丢弃未提交/未跟踪）；远程默认根 `/home/one-build`（可配）、目录名固定 `{projectId}_{cleanName20}`、改名/清理/防误删/旧目录不迁移。
6. Schema 升 `schema_version=3` 并提供幂等迁移；PRD/README/Sprint/前端契约测试/原型同步；破坏性变更清单落地。

## 2. 闭环演示

配置一个「项目 + 环境」：添加 2 个类型 1 预处理步骤（写标记文件）→ 系统内置 AUTO1 检查/拉取（远程 clone + fetch）→ AUTO2 合并基准 + 来源分支并落本地目标引用 + 准备工作空间（`FILE_PATH` 切目标分支 + reset --hard + clean -fd；远程 `<root>/<id>_<cleanName20>`）→ AUTO3 按 `autoPush` 条件推送远端目标分支 → 类型 3 自定义步骤（SpEL 读取前序输出、`OB_STEP_i_*`）→ 类型 4 结束前步骤 → （未实现验证则跳过）成功 `SUCCESS`。全流程的步骤数/进度/时间线/日志深链均按统一 0 基序号展示；关闭 `autoPush` 重复演示：远端无目标分支、目标仅存本地 bare `refs/one-build/targets/<target>`，非空来源且本地缓存存在时准备从本地缓存无认证取目标（该解析与开关无关，开启时同样优先 AUTO2 刚写入的本地缓存），仍完成步骤/日志。

## 3. 功能范围（需求映射）

| 模块 | 内容 | 需求 / 设计 |
|------|------|------|
| 统一步骤模型与排序 | 4 类型 `stepCategory`；`sortValue` `[0,1000]` 整数、缺省/默认 0、同值 id 升序、UI 建议同类别最大+1；`(category,sortValue,id)` 阶段优先；重算 0 基 `step_index`；统一 CRUD/校验 | REQ-1，design §2/§3 |
| 预处理步骤（类型 1） | 原 INIT 升级，可多个；独立初始化目录 + `OB_INIT_DIR`；默认超时 600；失败 `failed_stage=INIT` + 统一 `failed_step_index`；旧表/API/UI 移除与迁移 | REQ-2/REQ-9，design §2.4/§4.7.9 |
| 内置自动处理（类型 2） | `AUTO_CHECK_OR_PULL`(10)/`AUTO_MERGE_LOCAL`(20)/`AUTO_PUSH_REMOTE`(30)；`ensureBuiltins` 幂等、不可变、仅调排序值约束；有效启用（AUTO3↔autoPush） | REQ-3，design §2.3/§4 |
| 自定义（类型 3）/ 结束前（类型 4） | 类型 3 行为保持；类型 4 在类型 3 全部成功后、验证前执行，前序失败/冲突/超时/取消则 `SKIPPED` | REQ-4，design §5 |
| 统一管线 / 状态机 / 任务类型 | 类型 1→2→3→4 统一循环；状态-阶段映射表；TRIGGER `SUCCESS`、MERGE 纯合并走 AUTO 步骤 `MERGED`、REVERIFY 未实现；取消/超时/恢复/锁 | REQ-5，design §5 |
| 日志 / 变量 / 计数统一 | `task_step`/`task_log` 统一 `step_index`；`OB_STEP_i_*`/`#{steps[i]}` 0 基（含预处理/内置，破坏性）；`step_total/current`、`failed_step_index`；`OB_WORKSPACE` 分类型 | REQ-6，design §6 |
| autoPush ↔ AUTO3 | `project.auto_push` 默认 TRUE；开关 API/busy 409/仅远程；seed 与缓存 `refs/one-build/targets/<target>`；本地缓存无认证 fetch；切换规则 | REQ-7，design §4.4/§8.2 |
| 工作空间规则 | FILE_PATH 直连 + A-1 + HEAD detach；远程 `<root>/<id>_<cleanName20>`、根/清洗/改名/清理/防误删/旧目录不迁移/Windows/发布例外；接入 AUTO1/AUTO2 | REQ-8，design §7 |
| Schema / API / 迁移 | `schema_version=3`、幂等 ALTER、旧 INIT→类型 1 迁移、`ensureBuiltins`/重算单一启动顺序；移除 `/init`/`/steps/order`；步骤/项目/任务 API 新字段 | REQ-9，design §2/§8 |
| 前端 / 文档 / 测试 | 步骤页统一列表与弹窗、项目页 autoPush、任务/日志页统一时间线；PRD v1.7/README/本 Sprint；`FrontendContractTest` 受控改写；测试隔离不写默认根 | REQ-10/11/12，design §9/§10/§11 |

## 4. 关键设计要点

- **4 类型 + 阶段优先**：执行顺序 `(stepCategory ASC, sortValue ASC, id ASC)`；跨类别不可越阶段；步骤 CRUD 路径按 `stepIndex` 定位，任何变更重算 0 基连续序号。
- **排序值口径**：闭区间 `[0,1000]` 整数；缺省/服务端默认 0；同值 id 升序；UI 新建建议值同类别最大+1（无则 0，仅前端便利）；越界/非整数 400。
- **3 个内置自动步骤**：系统托管随配置自动预置，恰 3 个；不可增删改类型/动作/名称/命令/启停，仅可调排序值且 AUTO1≤AUTO2≤AUTO3；AUTO1/AUTO2 恒启用，AUTO3 有效启用=`isRemote && autoPush!=false && 来源非空`。
- **INIT→类型 1**：可多个、统一 CRUD/表单/排序/校验；保留独立初始化目录 `<home>/<init.dir>/<projectId>/<environmentId>` 与 `OB_INIT_DIR`；在自动步骤前执行；旧 `trigger_init_hook` 表/`/init` API/INIT 卡片移除，旧数据迁移为类型 1。
- **autoPush ↔ AUTO3**：单一控制源 `project.auto_push`（默认开、仅远程、`FILE_PATH` 不适用、busy 409、切换不清理目录/缓存/远端）；关闭时目标仅存本地 bare 缓存、准备无认证从本地取；开启时 AUTO3 普通 push（无 force）。
- **合并与推送拆分**：AUTO2 本地合并 + 本地落盘（远程写 bare 本地目标引用、不推远端；FILE_PATH 本地 push + HEAD detach 保护）+ 准备；AUTO3 条件远端推送；**移除合并前提前 `pushCreate`**，冲突/失败远端不动。
- **工作空间**：FILE_PATH 直连 + 触发前 checkout/reset --hard/clean -fd（保留 ignored）；远程默认 `/home/one-build` 根可配、目录名 `{id}_{cleanName20}`（`Character.getType` 清洗、≤20 码点、空回退 project）、改名 best-effort、清理 `{id}_*` 防误删源路径、旧 `<home>/workspace/` 不迁移；测试隔离不写默认根。
- **破坏性与迁移**：移除 `/init`/`/steps/order`/`-1`/INIT 计数特例；`#{steps[i]}`/`OB_STEP_i` 索引语义变化（破坏性，需迁移提示）；`git.workspace-dir` 移除；`schema_version=3` 幂等迁移（旧 INIT→类型 1、旧步骤补类别）；`/home/one-build` 产品默认发布例外；GitHub 仅外部测试夹具。

## 5. 不在本迭代

- HTTP / JENKINS 步骤实现（模型保留枚举、用户仅 SCRIPT、内置仅 3 个 AUTO，Sprint 3）；部署后验证实现。
- 回调协议 / 状态跟踪增量 / 回调驱动步骤 / 部署时自动分支清理（Sprint 2.2 顺延；其 `stepIndex` 按统一模型调整，见 `doc/sprint2.2.md`）。
- 类型 4 失败也执行（finally）/ 清理模式（仅成功路径，A-6）。
- 内置自动步骤增删/改动作、关闭 AUTO1/AUTO2；项目目录名自定义；`keep-on-failure-days` 实现；旧 `<home>/workspace/` 自动迁移删除。
- 并行/DAG/从失败步骤续跑；`${secret.NAME}` 密钥引用（Sprint 3）；linked worktree / 锁键统一重构。
- 新增第三方依赖；提交 `test-support`/凭据；自动 push 本仓库或外部仓库（发布 push 由用户执行；本轮实现已按门禁本地 commit，未 push）。

## 6. 验收映射（`req.md §3` AC-1..AC-26）

| AC | 验收要点 |
|----|------|
| AC-1 | `trigger_step` 新列 + `task_step` 新列 + `project.auto_push` + `schema_version=3` + 幂等迁移双跑 |
| AC-2 | 排序公式、重算 0 基、阶段严格 1→2→3→4 |
| AC-3 | `sortValue` 边界 0/1000 合法、-1/1001/非整数 400、缺省 0、同值 id 升序 |
| AC-4 | 用户 CRUD 类型 1/3/4；类型 2/改内置/删内置 400；内置恰 3 |
| AC-5 | 每配置恰 3 内置（键/名/10/20/30）、`ensureBuiltins` 幂等、排序值可调且顺序约束 |
| AC-6 | 类型 1 多步骤、独立目录 + `OB_INIT_DIR`、默认超时 600、purge 清理 INIT 目录 |
| AC-7 | 类型 1 在类型 2 前、失败/超时/取消语义、不合并/不推送/不准备、剩余 SKIPPED |
| AC-8 | AUTO1 `FILE_PATH` 校验 / 远程 clone+fetch，失败序号与后续 SKIPPED、无泄露 |
| AC-9 | AUTO2 合并顺序/冲突/不推远端、本地缓存写入、FILE_PATH HEAD detach 与连续触发 |
| AC-10 | AUTO2 准备 FILE_PATH/远程 checkout/reset/clean（-fd 无 -x）、失败保留、下次重置 |
| AC-11 | AUTO3 条件普通 push、无提前 pushCreate/无 force、成功清缓存、失败语义与脱敏 |
| AC-12 | autoPush=false 远端不动、仅本地缓存、AUTO3 不计划、本地无认证 fetch、fetch --prune 不清缓存 |
| AC-13 | autoPush 开关 create/update/视图/校验/busy 409、切换不清理、FILE_PATH 不适用 |
| AC-14 | 类型 3 行为保持、类型 4 成功路径/前序失败 SKIPPED/自身失败终止、计数/日志/变量 |
| AC-15 | 状态/阶段映射无矛盾、TRIGGER SUCCESS/MERGE MERGED、REVERIFY 未实现、启动恢复 |
| AC-16 | `task_step`/`task_log` 统一 0 基、无 -1、计数推进、`failed_step_index` 非空 |
| AC-17 | 变量统一 0 基（含预处理/内置）、预算/脱敏、`OB_WORKSPACE` 分类型、`OB_AUTO_BRANCH` 不变 |
| AC-18 | 命名/根配置/清洗算法全向量/示例/长度口径/Windows |
| AC-19 | FILE_PATH 直连/连续触发/HEAD detach/非 bare 报错/源路径不删 |
| AC-20 | 远程准备/目录树/改名/purge/旧目录/`git.workspace-dir` 移除/`keep-on-failure-days` 不宣称生效 |
| AC-21 | 旧 INIT 移除与迁移、`/steps/order` 移除、copy/purge 生命周期 |
| AC-22 | 单步测试分类型（类型 1 initDir、3/4 按类型、内置 400）、锁空闲、不受 autoPush 影响 |
| AC-23 | 前端静态契约：无 INIT 卡片/无 -1/内置 3 行/pjFAutoPush/保留守卫/Bootstrap 3 处 |
| AC-24 | 文档/原型同步与排序值口径齐全、`documentConstraintsSynchronized` 通过 |
| AC-25 | 测试隔离不写默认根、离线可跑、无新增依赖、隐私/发布扫描与 repo-local 身份、不 push |
| AC-26 | E2E 本地夹具全流程 + 可选 GitHub 外部夹具（匿名读/autoPush=false、写需凭据不落盘） |

## 7. 前置与风险

- 前置（均已满足）：Sprint 2.1 验收通过；W0.5 文档（PRD v1.7/README/本 Sprint）评审通过；W1 编码前 H2 DDL 与 FILE_PATH HEAD detach spike 门禁通过（design §11.5，结论见 §8.2）。
- 风险：旧 `FrontendContractTest`/集成测试大量受控改写（INIT/-1/重排/合并直推），不删除测试文件；`#{steps[i]}` 索引语义破坏性需迁移提示与脚本作者同步；幂等 ALTER/唯一索引 NULL 行为需 H2 spike 实测；FILE_PATH 破坏性准备需界面/文档明确告知；`autoPush` 关闭远端无目标分支属预期、避免误判；Windows 盘符根落盘需测试隔离覆盖；GitHub 外部夹具无凭据写操作红线；`/home/one-build` 发布扫描例外登记。
- 收尾：各功能校验通过后已由主流程按门禁本地 commit（后端 `062fe8a`、前端 `d855769`；不 push，身份 repo-local `huitoukest <huitoukest@users.noreply.github.com>`）；独立验收由 reviewer 执行，本文记录实现与验收结果、不替代独立验收。

## 8. 实现与验收结果（W0.5 → W1–W4 已完成）

### 8.1 波次与交付

| 波次 | 实现范围 | 结果 |
|------|---|---|
| W0.5 | PRD v1.7、README、本 Sprint 计划与原型复核 | 完成并评审通过，作为冻结口径 |
| W1+W2 后端 | 统一步骤模型 / `trigger_step` 单一数据源、4 类别 + 排序值 `[0,1000]` + 0 基 `step_index`、`schema_version=3` 幂等迁移（旧 INIT→类型 1、旧步骤补类别、内置 3 步补齐）、统一执行管线/状态机、AUTO1-3、工作空间（FILE_PATH 直连 + HEAD detach、远程 `<root>/<id>_<cleanName20>`）、`autoPush` 开关与本地 bare 缓存 | 本地 commit `062fe8a`；全量 `mvn test` **195 tests / 0 failures / 0 errors / 0 skipped** |
| W3 前端 | 步骤页统一列表/类别筛选/内置行/新增弹窗与规则区、项目页 `pjFAutoPush`、任务页统一时间线、日志统一 `stepIndex`；受控改写 `FrontendContractTest`（删旧 INIT/-1 守卫、增新契约、保留 Bootstrap 5.3 约束） | 本地 commit `d855769`；`FrontendContractTest` 14 tests / 0F / 0E；全量仍 195 tests / 0F / 0E |
| W4 浏览器 E2E | 真实后端 + 前端上的 headless Chromium + Playwright 走查（项目表单、步骤页、FILE_PATH 部署/时间线/日志/API、连续触发、远程可达性、5 分辨率） | **74 PASS / 0 FAIL / 2 SKIP**；console error=0、page error=0；仓库源码/文档零改动 |

### 8.2 前置 spike 结论（W1，design §11.5）

- **Git HEAD detach（通过）**：`git version 2.56.1.windows.2` 下 `git update-ref --no-deref HEAD <sha>` 可用，操作前后工作树文件 SHA256 与索引 `write-tree` 不变（detach 后 `symbolic-ref` 为空、恢复后回到 `refs/heads/master`）。`MergeService.landFilePath` 采用该命令，失败回退 `git checkout --detach <sha>`。
- **H2 DDL 方言与并发事务语义（通过）**：H2 `2.2.224 (2023-09-17)` 支持 `CREATE TABLE IF NOT EXISTS`、`ALTER TABLE ... ADD COLUMN IF NOT EXISTS ... NOT NULL DEFAULT`、`CHECK (sort_value BETWEEN 0 AND 1000)`、`CHECK (step_category IN (1,2,3,4))`、唯一索引含 NULL、`DROP TABLE IF NOT EXISTS` 与 schema 双跑幂等；并发唯一键冲突后「捕获 `DataIntegrityViolationException` → 新事务重读」可提交且结果恰 3 内置行。`StepCatalogService.ensureBuiltins` 以 `TransactionTemplate(PROPAGATION_REQUIRES_NEW)` 落地，无需 `DatabaseMetaData` 降级。

### 8.3 浏览器 E2E 要点

- 74 PASS / 0 FAIL / 2 SKIP；5 分辨率（720p / 1080p / 1440p / 2K / 4K）× 项目 / 步骤 / 任务页与表单控件均无横向溢出、无控件重叠，console error=0、page error=0。
- 统一步骤：无 INIT 卡，请求中无 `/init` 与 `/steps/order`；3 内置行排序值 10/20/30、0 基序号 0/1/2；AUTO3 显示「由项目自动推送开关控制」；类别筛选、排序值边界校验、单步测试均通过。
- FILE_PATH 部署：任务终态 SUCCESS，`stepIndex=[0..5]` 连续、类别序列 `[1,1,2,2,3,4]`、无 AUTO3 纳入计划；时间线 / 日志过滤 / 源路径直连与连续两次触发通过。
- GitHub `hello-world`：匿名只读 `git ls-remote https://github.com/huitoukest/hello-world HEAD` 成功（间歇性 20s 超时后重试成功）；远程写 `autoPush=false` 触发场景 **SKIP**（无写凭据、不写外部仓库边界），由 `AutoPushIntegrationTest` 集成测试覆盖；未向任何文件 / 日志 / 输出写入凭据。

### 8.4 已知与遗留

- `AUTO_PUSH_REMOTE`（AUTO3）seed 的 V1–V10 精确分叉向量未逐向量在 E2E 复现，由后端集成测试覆盖。
- 全新项目 / 环境在尚无 `trigger_config` 时步骤页不显示 3 内置行；首次新增用户步骤自动创建配置后由 `ensureBuiltins` 补齐（E2E 按该真实行为在配置创建后断言）。
- E2E 期间一次调试的外部目录写入副作用（工作空间外既有开发目录，进程已停止、既有文件未删除）另由 manager 记录 / 裁决是否清理。
- 旧 `<home>/workspace/` 不再写入、不自动迁移 / 删除，需运维确认后人工清理。
- `/home/one-build` 为产品默认工作空间根（非个人信息），发布扫描命中按此例外登记；默认管理员口令 `admin123` 与开发主密钥仅本地开发使用，部署前必须修改。

### 8.5 验收口径

AC-1..AC-26 逐项映射见 §6 与 `doc/需求文档.md` §10.11；本节为实现与测试结果的汇总，最终通过与否由独立 reviewer 判定。

## 9. 20261220 追加实现（v1.8：自测修复 + 简单用户管理）

### 9.1 范围

| 项 | 实现 |
|---|---|
| SSH 私钥格式修复 | 新增 `SshKeyNormalizer`：写入临时私钥文件与凭证加密存储前去除 UTF-8 BOM、统一 LF 行尾、去除首尾空白并补齐单个末尾换行；支持被空格折叠的单行 PEM、字面量 `\n` 换行、引号/代码块包裹，按 64 列重排 OpenSSH/PEM 正文并拒绝公钥/PPK；凭证表单 SSH_KEY 值旁新增 `?` 帮助按钮展示标准格式示例与常见转换说明；单测覆盖缺末尾换行/BOM/CRLF/单行折叠/转义换行/非私钥拒绝。 |
| 目标分支无变化跳过推送 | `MergeService` 在 AUTO2 已 fetch 的临时克隆中记录远端 `origin/<target>` 提交到 bare 的 `refs/one-build/remote-targets/<target>`；AUTO3 推送前若本地目标缓存提交与之相同，则不发起远端 `git push`，清理本地缓存与比对引用并记录「跳过推送」摘要/日志；有变化（含来源新提交）正常普通 push。 |
| 简单用户管理 | 新增 `/api/users`（GET 列表、POST 创建普通用户、PUT `/{id}` 启用/禁用、PUT `/{id}/password` 重置密码，仅 ADMIN）；`UserService` 校验用户名唯一与密码 ≥8 位；密码编码改为 `Md5SaltPasswordEncoder`（`md5$salt$hash` 随机盐，不存储/不回显明文；兼容校验既有 bcrypt 行）；个人设置页新增管理员用户管理面板（添加/重置密码弹窗/启用禁用，列表不含密码）。 |
| 普通用户最小权限 | 后端 `SecurityConfig` 对用户管理、凭证/环境/步骤配置、纯合并任务、项目配置写接口/回收站/目录树强制 ADMIN；普通用户保留项目读取、选入/切换当前环境、部署/触发、任务/日志查看与取消自己任务；前端隐藏步骤/环境/凭证导航及项目配置按钮，配置页访问重定向项目页；任务取消按钮按发起人/管理员显示。 |
| 加载体验 + A 方案 | 全局统一加载态（`OB.loading` / `OB.tableLoading` + 顶部细进度条，覆盖项目/任务/步骤/环境/凭证/设置及弹窗）；项目页 `selectProject` 先渲染 `deployment-context` 得到的来源分支选入/目标分支/上下文，再异步加载分支列表（分支区统一加载态）与环境/操作人；B 方案（后端分支缓存/手动刷新）明确顺延下一迭代。 |
| 合并冲突优化 | 冲突时仅 `--abort` 冲突分支的合并，保留此前按序已合入前缀：远程写本地 bare 缓存，`autoPush` 开启时普通 push 到远端目标（无 force、保留 `push-option`），`autoPush=false` 仅本地缓存；`FILE_PATH` 写回源仓库目标分支（HEAD detach 保护）；任务记录 `conflict_branch`（旧任务可由 `error_msg` 兼容解析）与冲突前 `auto_commit_sha`，`error_msg` 变为 `合并冲突: 冲突分支 <branch> 文件: ...`；项目冲突区（刷新后由 `deployment-context.lastTask` 恢复）、任务列表/任务详情展示冲突分支与基于实际分支的处理命令；同目标重试复用已合入前缀；`/api/tasks` 任务视图与项目部署上下文返回 `conflictBranch`。 |

### 9.2 验证记录

- 目标测试：`SshKeyNormalizerTest`、`GitAuthProviderTest`、`CredentialServiceTest`、`Md5SaltPasswordEncoderTest`、`UserManagementIntegrationTest`、`AuthPasswordIntegrationTest`、`AutoPushIntegrationTest`、`GitIntegrationTest`、`GitSmartHttpIntegrationTest`、`UnifiedStepPipelineIntegrationTest`、`ClosedLoopIntegrationTest`、`LegacySchemaBootTest`、`SchemaIdempotencyTest`、`FrontendContractTest` 通过（含合并冲突保留前缀/冲突分支展示/autoPush=false 冲突仅本地缓存/同目标重试跳过已合入等新增用例）。
- 全量验证：`mvn test` 实跑 **227 tests / 0 failures / 0 errors / 0 skipped**（2026-12-20，含后续 SSH 常见格式转换/帮助按钮、加载体验与 A 方案、合并冲突优化用例）。
- 文档同步：`README.md`、`doc/需求文档.md` v1.8、本文件与 `doc/sprint3.md` 注记。
