# Sprint 2.3 实施计划（本轮 / 文档先行）：统一步骤模型 + 工作空间规则 + autoPush

> 状态：20261219-unified-steps 本轮迭代（文档先行/开发中）。依赖 Sprint 2.1 验收通过、W0.5 文档评审通过。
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
- 新增第三方依赖；提交 `test-support`/凭据；自动 push 本仓库或外部仓库；本轮不 commit/push（由主流程按门禁执行）。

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

- 前置：Sprint 2.1 验收通过；W0.5 文档（PRD v1.7/README/本 Sprint）评审通过；W1 编码前 H2 DDL 与 FILE_PATH HEAD detach spike 门禁通过（design §11.5）。
- 风险：旧 `FrontendContractTest`/集成测试大量受控改写（INIT/-1/重排/合并直推），不删除测试文件；`#{steps[i]}` 索引语义破坏性需迁移提示与脚本作者同步；幂等 ALTER/唯一索引 NULL 行为需 H2 spike 实测；FILE_PATH 破坏性准备需界面/文档明确告知；`autoPush` 关闭远端无目标分支属预期、避免误判；Windows 盘符根落盘需测试隔离覆盖；GitHub 外部夹具无凭据写操作红线；`/home/one-build` 发布扫描例外登记。
- 收尾：各功能校验通过后由主流程本地 commit（不 push，身份 repo-local `huitoukest <huitoukest@users.noreply.github.com>`）；独立验收由 reviewer 执行，本文不宣称已通过。
