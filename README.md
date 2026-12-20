# one-build

> 内部自动化构建工具：多分支自动合并、推送与部署编排，前后端一体。
>
> 当前阶段：**Sprint 2.1（远程 Git HTTPS/SSH + 初始化钩子 INIT）已交付（本地提交，待 push 与人工 TLS/SSH 验证）；统一步骤模型 + 工作空间规则 + autoPush（v1.7）与 v1.8 自测修复 + 简单用户管理已实现（待验收/push）**。接口、配置与数据库结构可能随迭代调整。
>
> 本轮迭代（20261219-unified-steps + 20261220 追加）：**统一步骤模型 + 工作空间规则 + autoPush** 已完成；追加：① SSH 私钥临时文件写入前规范化与常见格式转换（BOM/CRLF、末尾换行、单行折叠、字面量换行、PEM 头尾/正文重排），凭证表单新增 `?` 帮助按钮展示标准示例；② AUTO3 合并结果与已拉取远端目标分支一致时跳过远端 push；③ 简单用户管理（管理员添加/禁用/重置普通用户；普通用户仅项目选入/部署/查看日志；密码 md5+salt 存储、不存/不显明文）；④ 项目页 A 方案优化（来源分支选入先渲染、分支列表异步加载）+ 全局统一加载态（顶部细进度条 + 旋转图标占位）；分支列表缓存/手动刷新 B 方案顺延下一迭代；⑤ 合并冲突优化（中止冲突分支合并并保留此前已合入前缀，目标分支本地/远端停在冲突分支之前，界面明确显示冲突分支）。规则已写入 `doc/需求文档.md` v1.8，下表相关功能描述为现行实现口径。

## 项目简介

one-build 是一个面向内部团队的自动化构建/部署工具。它把多个开发分支按稳定规则合并到临时目标分支，推送回仓库，再按环境执行有序的构建/部署步骤；未选来源分支时直接部署基分支（master）。Sprint 2.1 已将远程 Git 仓库（HTTPS/SSH）与初始化钩子（INIT）接入闭环；本轮（v1.7，已实现并本地提交，待 push）把 INIT 升级为类型 1 预处理步骤、将全部步骤统一为 4 类别 + 3 个内置自动处理、拆分合并与远程推送并新增项目级 `autoPush`、落地工作空间规则（详见 `doc/需求文档.md` v1.7、`doc/sprint2.3.md`）。回调协议/状态跟踪/回调驱动步骤与部署时自动分支清理顺延 Sprint 2.2，HTTP/JENKINS 步骤与部署后验证等见 Sprint 3。工具本身不内置具体构建逻辑，具体动作由用户配置的步骤完成。

- **AI 辅助开发**：需求分析、设计、编码、测试与文档由 AI 辅助生成，人工负责目标设定、评审与验收。
- **前后端一体**：Spring Boot 后端 + 原生 HTML/CSS/JS 前端，打包为单个可执行 JAR，适合单机内网部署。
- **多分支自动合并**：基准分支 + 可选来源分支，按稳定命名规则生成目标分支；冲突安全中止并给出定位信息；未选来源分支时直接部署基分支（master）。
- **内部自动化**：面向内网、单机单实例，不是通用公有云 CI/CD 平台。

## 已实现功能（Sprint 1 + Sprint 2.1 + v1.7 + v1.8 追加）

- **认证与用户管理**：管理员登录/登出（管理员由 `application.yml` 播种并持久化到 `app_user`）、个人设置页改密（写 `app_user`、旧会话失效）、Session + HttpOnly + SameSite、CSRF、登录失败 5 次锁定 30 分钟。v1.8 简单用户管理：管理员在「个人设置 → 用户管理」添加普通用户、启用/禁用、手动重置密码；普通用户可登录、修改自身密码、项目选入/切换部署环境、部署/触发、查看任务与步骤日志（并可取消自己发起的任务），不能配置项目/步骤/环境/凭证或管理用户；密码以 md5+salt 编码存储（`md5$<salt>$<md5>`，不保存/不回显明文，新密码 ≥ 8 位），禁用/改密后旧会话立即失效。
- **v1.8 自测修复**：SSH 私钥写入临时文件与加密存储前统一规范化（去 UTF-8 BOM、CRLF/CR→LF、补齐末尾换行、拆分被折叠的单行 PEM、字面量 `\n` 转换、正文按 64 列重排），兼容 OpenSSH / PEM（RSA/EC/DSA/PKCS#8）并校验私钥格式（拒绝公钥/PPK），修复 Windows OpenSSH `Load key ... invalid format`；凭证表单 SSH_KEY 值旁新增 `?` 帮助按钮，展示标准格式示例与自动转换说明；AUTO3 推送前比对 AUTO2 已拉取的远端目标分支，合并结果无变化时跳过远端 push（记录「跳过推送」并清理本地缓存），有新提交时正常推送。
- **加载体验（v1.8 追加）**：统一全局加载态（任意 `OB.api` 请求顶部细进度条 + 表格/选入/详情/用户列表/步骤树统一旋转加载占位）；项目页本期按 A 方案优化：`deployment-context` 返回后立即渲染来源分支选入/目标分支/上下文，分支列表与环境并行异步加载（分支区显示统一加载态）；后端分支列表缓存与手动刷新（B 方案）顺延下一迭代。
- **合并冲突优化（v1.8 追加）**：冲突时仅中止冲突分支的合并，此前按序成功合入的来源保留为目标分支状态（远程写本地 bare 缓存并在 `autoPush` 开启时普通 push 到远端目标，`autoPush=false` 仅本地缓存；`FILE_PATH` 写回源仓库）；目标分支本地与远端停在冲突分支之前（无冲突标记、不执行后续步骤）；任务记录 `conflictBranch`/冲突前提交，项目冲突区、任务列表与详情显示冲突分支并生成基于实际分支的处理命令；重试复用已合入前缀。
- **凭证管理**：TOKEN / SSH_KEY / USERNAME_PASSWORD；AES-GCM 加密存储；展示/日志脱敏、引用项目展示、编辑（类型只读、值留空不改）、删除引用检查。
- **项目与分支**：本地目录 / `file://` Git 项目接入、项目校验、分支列表与分页、基准分支、启用/禁用、回收站（默认 30 天，可恢复）；项目级 `autoPush`「自动推送目标分支到远端」（v1.7 已实现，默认开启、可关，仅远程生效，见下）。
- **统一步骤模型（v1.7 已实现）**：「项目 + 环境」下所有步骤统一为 4 类别——1 预处理（原 INIT 升级，可多个）、2 自动处理（系统内置，恰 3 个）、3 自定义、4 结束前；排序值 `sortValue` 为闭区间 `[0,1000]` 整数、**缺省/服务端默认 0**、同值按 id（创建顺序）升序，阶段优先（1→2→3→4）+ 同类别排序值升序；UI 新建预填建议值（同类别当前最大+1，无则 0，仅前端便利、不改服务端契约，越界/非整数 400）；统一 CRUD/表单/排序/校验/单步测试/复制/生命周期，统一 0 基 `step_index`/计数/日志/变量（取消 `-1`，`#{steps[i]}`/`OB_STEP_i` 索引语义变化属破坏性）。
- **3 个内置自动处理（v1.7 已实现）**：`AUTO_CHECK_OR_PULL`（本地文件存在性检查/远程拉取，默认 10）、`AUTO_MERGE_LOCAL`（本地合并 + 本地落盘 + 准备工作空间，默认 20）、`AUTO_PUSH_REMOTE`（远程自动推送，默认 30）；系统托管不可增删改类型/动作/名称/命令/启停，仅可调排序值且 AUTO1≤AUTO2≤AUTO3；在任务时间线/日志/进度/变量中可见。3 个内置自动步骤随「项目 + 环境」触发配置创建（含首次新增用户步骤时自动创建配置）自动补齐；新建项目/环境在未配置步骤前步骤页尚无步骤（不显示内置行）。
- **结束前步骤（类型 4，v1.7 已实现）**：仅在前面步骤全部成功后、部署后验证前执行；前序失败/冲突/超时/取消时全部 `SKIPPED`（仅成功路径）。
- **自动合并与推送拆分（v1.7 已实现）**：确定性目标分支命名、来源 ASCII 升序合并、已合入跳过、冲突仅中止冲突分支合并并保留此前已合入前缀（目标分支本地/远端停在冲突分支之前、标记冲突分支）、禁止 force push；AUTO2 本地合并 + 本地落盘（成功路径不推远端；冲突保留时远程写 bare 缓存且 `autoPush` 开启时普通 push，`FILE_PATH` 写回源仓库），AUTO3 才远端普通 push（**无提前 `pushCreate`**、保留 `push-option`）；失败可重试。
- **工作空间**（v1.7 已实现）：`FILE_PATH` 项目直接以配置的本地路径为工作空间、零工具侧持久副本，任务触发前 checkout 目标分支 + `reset --hard` + `clean -fd`（无 `-x`，保留 ignored、丢弃未提交改动/未跟踪文件）、不 `fetch`、非 bare 校验；远程项目为唯一持久目录 `<workspaceRoot>/<projectId>_<cleanName20>`，默认 `/home/one-build/{projectId}_<cleanName20>`（如 id=12、名称 `Hello World!` → `/home/one-build/12_HelloWorld`），**根可配** `one-build.workspace.root` / `ONE_BUILD_WORKSPACE_ROOT`（默认 `/home/one-build`），**目录名固定不可配** = `{projectId}_{项目名清洗后前≤20字符}`（NFC、`Character.getType` 仅保留字母/数字/组合标记、去空白/标点/符号、空回退 `project`；改名 best-effort 移动/遗留清理）；`clone/fetch/checkout/reset --hard/clean -fd`、路径越界防护；失败保留现场、下次触发准备重置。旧 `<home>/workspace/` 不再写入/不自动迁移。
- **自动推送开关 `autoPush`**（v1.7 已实现）：默认开启、项目表单可关，仅远程类型生效（`FILE_PATH` 不适用，仍在 AUTO2 本地写回供准备切换）；映射内置 AUTO3 有效启用；关闭时不向远端做任何 push，目标分支仅存本地 bare `refs/one-build/targets/<target>`，非空来源且本地缓存存在时工作区从本地缓存无认证取目标（该解析与开关无关，开启时同样优先 AUTO2 刚写入的本地缓存）并 checkout/reset --hard/clean -fd（保留 ignored），仍执行步骤/日志；重新开启按本地缓存>远端>base 规则推送并清理缓存。忙碌时禁止修改（409），切换不清理目录/缓存/远端分支。
- **环境与步骤**：环境 Key 与默认变量、按环境一套的个人环境变量（优先级 `OS < env={key} < 环境默认 < 个人（该环境） < OB_* < OB_STEP_* < 步骤自定义`）、按「项目 + 环境」配置 SCRIPT 步骤、单步/整体超时、用户 SCRIPT 结果契约（`0` 成功、非 `0` 立即失败、无轮询）、单步测试；`pollIntervalSeconds` 字段保留兼容但不生效，轮询仅未来 HTTP/JENKINS（Sprint 3）预留。
- **步骤详情页**：步骤新增/编辑/删除/启用禁用/排序、0 基步骤序号、命令说明、工作空间目录树（`FILE_PATH` 显示项目本地目录、远程显示 `<workspaceRoot>/<projectId>_<cleanName20>`；不存在时给明确提示）、复制相对/绝对路径、填入工作目录（相对各自工作空间根）。
- **部署日志**：项目页查看部署日志列表/详情（阶段卡、每步耗时与日志、最多 3000 行、复制 URL）与页面内联部署进度（不阻塞操作）。
- **前序步骤输出**：通过 SpEL `#{steps[i].output/exitCode/status/name}` 与 `OB_STEP_{i}_*` 环境变量读取，带长度预算。
- **任务编排**：项目锁、合并/触发状态机、整体超时、取消本人任务、启动恢复、增量日志、每步日志截断（默认 3000 行）。
- **界面**：6 主 tab（项目/任务/步骤/环境/凭证/个人设置，白底顶栏 + 激活下划线、无侧栏）、登录回跳与 URL Hash 深链、1280×720–3840×2160 无横向溢出适配；时间统一 `YYYY-MM-DD HH:MM:SS`。普通用户仅显示项目/任务/个人设置，隐藏步骤/环境/凭证导航与项目配置按钮，直接访问配置页重定向项目页。

## Sprint 2.1 已实现功能（远程 Git 接入 + 初始化钩子 INIT）

- **远程 Git 接入**：`GIT_HTTP`（http/https，TOKEN / USERNAME_PASSWORD）与 `GIT_SSH`（SSH_KEY）可用；保存/编辑执行真实 `git ls-remote` 连通性校验，失败不落库、原因脱敏；URL 禁止内嵌凭据。
- **凭证注入**：HTTPS 走 `GIT_ASKPASS` + 禁用 credential helper，SSH 走 `GIT_SSH_COMMAND` + 临时私钥（POSIX 600、用后删除）+ known_hosts（默认 `accept-new`）；临时材料唯一命名、异常/取消清理、日志与响应脱敏；凭证测试连接执行真实远程校验（TOKEN 默认用户 `oauth2`）。
- **分支/合并/推送/工作空间**：远程全链路认证；普通推送（非 force）；`push-option` 非空追加 `-o <value>`（默认 `""`，不擅改）；冲突仅中止冲突分支并保留冲突分支之前已合入前缀（目标本地/远端停在冲突分支前、标记冲突分支）；取消/超时可中断远程操作。工作空间目录规则见 v1.6 修订（已由 v1.7 实现）：远程持久目录改为 `<workspaceRoot>/<projectId>_<cleanName20>`（默认 `/home/one-build/{projectId}_<cleanName20>`，根可配、目录名固定），`FILE_PATH` 直连项目本地路径并在任务触发前 checkout 目标分支 + reset --hard + clean -fd（保留 ignored）；合并对非 bare 源仓库在推送前临时 detach HEAD 以保障连续两次触发同一目标分支成功；项目级 `autoPush` 关闭时仅远程不推目标分支到远端、目标存本地 bare 缓存，仍完成准备/步骤/日志。
- **初始化钩子 INIT（Sprint 2.1 历史实现）**：挂「项目 + 环境」的单一 SCRIPT 钩子，仅 TRIGGER 任务先于自动合并与全部业务步骤执行；独立目录 `<home>/init/<projectId>/<environmentId>/` 与 `OB_INIT_DIR`；退出码 0 成功/非 0 立即失败（无轮询）；`INITIALIZING/INIT`、`failed_stage=INIT`、`step_index=-1`；进度不计 INIT。**v1.7 已升级为类型 1 预处理步骤（可多个、统一 CRUD/计数/0 基序号），移除 `/init` API/表/INIT 卡片与 `-1` 约定，旧数据迁移为类型 1 步骤。**
- **前端与文档**：项目表单远程类型去“预留”、凭证页真实测试结果、步骤页 INIT 配置区、任务/日志页 INIT 时间线与 `stepIndex=-1` 过滤（以上为 2.1 历史实现）；无 CDN/构建链；PRD/Sprint 文档按 `doc/需求文档.md` v1.7 同步（统一步骤模型 + 工作空间 + autoPush，已实现并本地提交，待 push）。

> 2.1 范围与验收见 `doc/sprint2.1.md`；统一步骤模型本轮见 `doc/sprint2.3.md` 与 `doc/需求文档.md` v1.7；回调协议/状态跟踪/回调驱动步骤与部署时自动分支清理顺延 2.2（`doc/sprint2.2.md`，已按新模型加注）。

## 迭代计划

| Sprint | 状态 | 主题与主要内容 |
|---|---|---|
| Sprint 1 | 已交付（v1.4） | 基础骨架、本地 Git 合并推送、SCRIPT 步骤、任务/锁/日志、前端闭环；按 v1.3/v1.4 使用反馈持续修订 |
| Sprint 2.1 | 已交付（本地提交，待 push） | 远程 Git（HTTPS/SSH）拉取与凭证注入、连通性校验、凭证真实测试、分支/合并/推送/工作空间全链路；初始化钩子 INIT（v1.7 已升级为类型 1 预处理步骤） |
| 统一步骤模型 + 工作空间 + autoPush | 已实现（本地提交，待 push，v1.7） | 4 类别统一步骤 + 3 个内置自动处理 + 排序值 `[0,1000]` + 统一 0 基序号；INIT→类型 1、结束前步骤；合并/推送拆分、项目级 `autoPush` 默认开；`FILE_PATH` 直连 + 远程 `<workspaceRoot>/<projectId>_<cleanName20>` 工作空间规则；见 `doc/需求文档.md` v1.7、`doc/sprint2.3.md` |
| 20261220 追加（v1.8） | 已实现（待验收/push） | SSH 私钥格式规范化修复、目标分支无变化跳过远端推送、简单用户管理（md5+salt、管理员添加/禁用/重置、普通用户仅项目选入/部署/日志）、加载体验与项目页 A 方案、合并冲突保留已合入前缀并显示冲突分支；见 `doc/需求文档.md` v1.8、`doc/sprint2.3.md` |
| Sprint 2.2 | 规划（顺延） | `POST /api/callback` 回调协议；任务/步骤状态跟踪增量与回调驱动步骤；部署时自动清理 30 天（可配置）内无提交的自动生成分支（见 `doc/sprint2.2.md`，已按统一步骤 0 基序号加注，2.2 仍顺延不实现） |
| Sprint 3 | 规划 | HTTP / JENKINS 步骤；部署后验证；撤销；取消/强制取消；定时目标分支清理与日志清理；普通用户与审计；远程 SSH 部署 |
| Sprint 4 | 规划 | SVN 来源、分支/路径浏览、SVN 合并与提交推送 |

> 计划可能随使用反馈调整；详细需求与迭代拆解见 `doc/需求文档.md` v1.7（统一步骤模型 + 工作空间 + autoPush）、`doc/sprint1.md`、`doc/sprint2.md`（2.1/2.2 总览）、`doc/sprint2.1.md`、`doc/sprint2.2.md`、`doc/sprint2.3.md`（本轮）、`doc/sprint3.md`、`doc/sprint4.md`。

## 技术栈

- Java 17、Spring Boot 3.2.5、Spring Data JPA、Spring Security
- H2 文件数据库（单机单实例）
- Hutool、Maven
- 原生 HTML / CSS / JavaScript（无前端构建链）

## 快速开始

前置：JDK 17、Maven 3.6.3+、已安装 `git`。

```bash
# 构建
mvn -q -DskipTests package

# 运行（默认端口 8088）
java -jar target/one-build-1.0.0-SNAPSHOT.jar
```

- 默认地址：`http://localhost:8088`
- 默认管理员：`admin / admin123`（仅开发默认值，部署前必须修改）
- 普通用户由管理员在「个人设置 → 用户管理」创建；普通用户仅可项目选入/切换环境、部署/触发、查看任务与日志；管理员重置普通用户密码时直接手动输入新密码。
- 数据目录：默认使用 JAR 所在目录，可用 `ONE_BUILD_HOME` 指定
- 主密钥：`one-build.security.master-key`，生产环境用 `ONE_BUILD_MASTER_KEY` 覆盖
- 排序值口径（v1.7 已实现）：步骤按 4 类别（1 预处理/2 自动处理/3 自定义/4 结束前）管理；`sortValue` 为闭区间 `[0,1000]` 整数、**缺省/服务端默认 0**、同值按 id 升序、阶段优先（1→2→3→4）；UI 新建预填建议值（同类别当前最大+1，无则 0，仅前端便利、不改服务端契约，越界/非整数 400）。
- 远程工作空间根（v1.7 已实现）：`one-build.workspace.root`，环境变量 `ONE_BUILD_WORKSPACE_ROOT`，默认 `/home/one-build`，项目目录为 `<root>/<projectId>_<cleanName20>`（Linux 默认 `/home/one-build/{projectId}_<cleanName20>`）；**根可配、目录名固定不可配**（无目录名配置项）。目录名 = `{projectId}_{项目名清洗后前≤20字符}`（`Character.getType` NFC、仅保留字母/数字/组合标记、去空白/标点/符号、空回退 `project`，例：`12_HelloWorld`）；改名时非 busy best-effort 移动、遗留 `{id}_*` 目录由清理处理、不删 FILE_PATH 源路径；旧 `<home>/workspace/` 不迁移。`FILE_PATH` 项目不使用该根，直接以项目配置的本地路径为工作空间。
- `autoPush`（v1.7 已实现）：项目级开关，默认开启、项目表单可关，仅远程类型生效（`FILE_PATH` 不适用，仍在 AUTO2 本地写回供准备切换），映射内置 `AUTO_PUSH_REMOTE` 有效启用；关闭时远端无 auto 目标分支属预期，目标分支存本地 bare `refs/one-build/targets/<target>`、非空来源且本地缓存存在时准备从本地缓存无认证取目标（与开关无关）；合并前无提前 `pushCreate`，推送无 force、保留 `push-option`；无全局配置项。
- Windows 下默认工作空间根跟随应用/jar 所在盘解析（jar 在 D 盘 → `D:\home\one-build`），根相对路径（`/` 或 `\` 开头）同样按应用盘解析，不依赖进程 cwd 所在盘；Linux/macOS 默认仍 `/home/one-build`。仍可用 `ONE_BUILD_WORKSPACE_ROOT` / `one-build.workspace.root` 显式覆盖（绝对路径含盘符/UNC 原样、相对路径仍相对 `one-build.home`）；本地开发/测试/E2E 建议显式覆盖到工作目录/临时目录以隔离。
- 目录树与清理：步骤详情页目录树对 `FILE_PATH` 显示项目本地目录、远程显示 `<workspaceRoot>/<projectId>_<cleanName20>`；清理/彻底清理不会删除 `FILE_PATH` 项目本地源路径；旧 `<home>/workspace/` 升级后不再写入、不自动迁移/删除，需运维确认后人工清理。
- `FILE_PATH` 注意：任务触发前会对本地源仓库 checkout 目标分支 + `reset --hard` + `clean -fd`（无 `-x`，保留 ignored、丢弃未提交改动/未跟踪文件），操作前请提交/备份；源仓库须为非 bare 工作仓库。单步测试/目录树/分支列表/项目编辑不执行该重置。

## 测试

```bash
mvn test
# 仅跑前端/文档静态契约机检（快速门禁）
mvn -q -Dtest=FrontendContractTest test
```

- 单元/集成测试使用临时目录（含 `one-build.workspace.root` 覆盖到临时目录，不写默认 `/home/one-build`），不依赖外部测试仓库；默认 `mvn test` 可离线全绿。
- `FrontendContractTest`（上方第二条命令）快速校验前端静态契约：保留仍适用的守卫、Bootstrap 5.3 约束 3 处措辞，随统一步骤模型更新后通过。
- Sprint 2.1 远程 Git 自动化测试用本地夹具：smart-HTTP（`http://127.0.0.1:<随机端口>/repo.git`）验证认证/拉取/合并/推送/凭证测试链路，SSH 用命令组合单测与可选 fake-ssh 夹具；**不依赖真实公网 Git 平台/SSH 服务器**，真实远端为人工/环境门控的可选验证。本轮新增统一步骤模型/排序/step_index 重算/内置 3 步种子与保护/类型 1 多步/结束前跳过/AUTO1-3 与 autoPush 开关/工作空间命名与隔离/session 幂等迁移等测试（已实现，基线 `mvn test` 195 tests 0 failures/0 errors）。
- 基线 `mvn test`（v1.8 追加后实跑 227 tests / 0 failures / 0 errors / 0 skipped；新增 SSH 规范化与常见格式转换/公钥与 PPK 拒绝、跳过推送、md5+salt/用户管理与权限、普通用户实际部署、加载体验/A 方案、凭证帮助按钮、合并冲突保留前缀与冲突分支展示、前端契约用例）。外部测试夹具（可选/手动，v1.7 本轮）：公开仓库 `https://github.com/huitoukest/hello-world` **仅作外部测试夹具**（非产品功能/默认值）用于配置、分支列表、工作区 clone、`autoPush=false` 合并+准备+步骤等匿名读验证；写操作（推送/合并推送）仅在用户运行期提供测试凭据时手动执行，**禁止把 token/密码/私钥写入代码、文档、日志、命令输出或提交**，无凭据或网络不可用时以本地 smart-HTTP 夹具替代并记录。测试不自动 push/改写本仓库或外部仓库。
- 前端 E2E：在 `../test-support/e2e` 下执行 `node run-e2e.mjs`。v1.7 本轮浏览器 E2E（headless Chromium + Playwright）结果 **74 PASS / 0 FAIL / 2 SKIP**：5 分辨率无横向溢出/控件重叠、console error=0；2 SKIP 为远程 GitHub 写场景按无凭据/不写外部仓库边界跳过，由集成测试覆盖；详见 `doc/sprint2.3.md`。
- `test-support` 是与本仓库同级的**本地测试项目**（其中 `hello-world` 为独立 Git 仓库），仅用于测试夹具与 E2E；它不属于本仓库、不提交到 GitHub，也不是 git submodule。

## 安全与隐私

- 本项目面向内网、单机、单实例；未针对公网暴露做加固。
- 部署前必须修改默认管理员口令与开发主密钥。
- 凭证使用 AES-GCM 加密存储，日志输出做脱敏。
- 口令存储（v1.8）：管理员与普通用户口令均以 md5+salt 编码存储（`md5$<随机盐>$<MD5(salt:password)>`，不保存/不回显明文）；校验兼容既有 bcrypt 行，新写入一律 md5+salt。仅内网单实例工具使用；如后续安全等级提升可统一切换更强算法。
- 角色权限（v1.8）：`/api/users/**`、凭证/环境/步骤配置接口、纯合并任务及项目配置写接口仅 ADMIN；普通用户仅可读取项目/任务/日志、保存选入与切换环境、部署/触发，且仅可取消自己发起的任务。
- 仓库不包含个人身份信息、本机绝对路径、私钥或真实令牌；提交身份使用 GitHub noreply 地址。
- 公开文件在发布前执行内容扫描，规则见 `AGENTS.md`；`/home/one-build` 为产品默认工作空间路径（非个人信息），发布扫描 `/home[/]` 命中时按此例外登记说明，不作隐晦拼接规避。
- 运维（v1.7 已实现）：旧 `<home>/workspace/` 不再写入、不自动迁移/删除，升级后由运维确认无价值再人工清理；改名/崩溃遗留的 `{id}_*` 旧目录由 `purge`/到期按前缀 best-effort 清理（NOFOLLOW、不删 FILE_PATH 源路径），亦可运维评估后人工清理；`FILE_PATH` 项目本地源目录在任何清理/更新/彻底清理中均不被删除，但任务触发的准备阶段会 checkout 目标分支 + reset --hard + clean -fd（保留 ignored、丢弃未提交/未跟踪），需提前提交/备份；`autoPush=false` 的远程项目远端不会出现 auto 目标分支（目标仅在本地 bare 缓存 `refs/one-build/targets/<target>`），重新开启后可按需推送；本地缓存 refs 随 bare 删除而清理。
- 升级迁移与破坏性（v1.7）：`schema_version=3` 幂等迁移（旧 `trigger_init_hook` 行转类型 1 步骤、旧步骤补 `step_category=3`，内置 3 步自动补齐）；破坏性变更含移除 `/init` API/表/INIT 卡片、`/steps/order`、`step_index=-1`、`#{steps[i]}`/`OB_STEP_i` 索引语义变化、合并前不再提前 `pushCreate`、`git.workspace-dir` 移除、`FILE_PATH` prepare 语义、默认根 `/home/one-build`；旧客户端数量/序号假设与旧脚本需按 `doc/需求文档.md` v1.7 §12 调整。

## 目录结构

```text
one-build/
├─ src/main/java/com/onebuild/   后端（认证、凭证、项目、Git、任务、步骤等）
├─ src/main/resources/           配置、Schema、静态前端
├─ src/test/java/                单元/集成测试
├─ doc/                          需求文档与 Sprint 计划
├─ README.md
├─ LICENSE
└─ AGENTS.md
```

## 许可证

Apache License 2.0，详见 [LICENSE](LICENSE)。

Copyright 2026 one-build contributors.
