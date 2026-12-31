# Sprint 2.x 计划总览（v1.9 重排）：独立闭环 CI/CD + 多 VCS + 事件/Cron 触发

> 状态：功能点级计划（v1.9 重排定稿）；各小迭代的详细设计开发文档在该小迭代启动时补充。
> 依据：`doc/需求文档.md` v1.19。
> 已交付：Sprint 2.1（远程 Git + INIT）、Sprint 2.3（统一步骤模型 + 工作空间规则 + autoPush）、Sprint 2.4（独立闭环补齐：验证步骤/步骤网格/强制取消/审计与用户管理顶层 tab/清理与保留/分支缓存/bcrypt/归属预留；撤销功能已取消）、Sprint 2.5（事件触发/Cron 调度/多级令牌/Webhook/开放触发 API/雪花 ID/schema v5/触发顶层 tab）、Sprint 2.6（SVN 全链路与 SVN_COMMIT 触发/schema v6/9 主 tab 适配）、Sprint 2.8（参数化手动触发与脱敏、失败工作空间保留清理、入口互斥与按项目 FIFO 队列、环境 adminOnly/Schema v8、2.x 收口审计修复；已实现并通过独立验收（2026-12-31，PASS WITH NOTES）。
> 归并说明：原 `doc/sprint2.2.md` 中回调协议/状态跟踪/回调驱动步骤迁入 `doc/sprint3.md`（Sprint 3.1）；部署时自动分支清理并入 Sprint 2.4；原 `doc/sprint4.md` 的 SVN 并入 Sprint 2.6。

## 1. 定位与原则

- Sprint 2.x 以**不依赖 Jenkins/外部平台、本工程独立完成 CI/CD 闭环**为主线：触发（手动/事件/Cron）→ 合并 → 部署 → HTTP 探针 → 清理/审计，并补齐 SVN 等多 VCS 支持。
- 每轮小迭代仅冻结功能点；详细设计、接口、表结构、验收用例在该小迭代启动时补充并评审。
- 需外部系统参与的能力（HTTP/JENKINS 步骤、回调协议、远程 SSH 部署、外部通知、自定义脚本触发等）统一放 Sprint 3.x。

## 2. 子迭代一览

| 子迭代 | 主题 | 功能范围概要 | 文档 |
|---|---|---|---|
| Sprint 2.4 | 独立闭环补齐（已交付） | 验证步骤化（用户自定义步骤可选配：普通脚本 / 预置 HTTP 探针，自定义请求头，计入步骤序号/计数）、任务详情响应式步骤方框网格（每行 4–8 个）、强制取消、审计日志与用户管理顶层 tab（8 主 tab）、清理与保留（默认仅自动合并分支、30 日内无提交或合并记录、默认保留最近 20、每日 3 点定时；正则/事件与判定基准可配、保护/dry-run/审计）、分支列表缓存 B、bcrypt 口令、资源归属字段预留；撤销功能已取消 | `doc/sprint2.4.md` |
| Sprint 2.5 | 事件触发、Cron 与多级令牌（已交付） | 逐级收口触发规则（项目→环境→分支/来源→事件/参数）、Git Webhook（push/tag/MR merged）、Cron 预设生成器+手输+调度（不处理时区）、全局/项目/环境多级令牌（无个人级，支持过期/删除，仅管理员配置） | `doc/sprint2.5.md` |
| Sprint 2.6 | SVN 全链路（需求已对齐并实现，2026-12-30） | RepoProvider 抽象与 Git 零回归、SVN 项目接入/凭证/路径浏览/目标路径命名、`svn merge` 合并/冲突回退/前缀提交/重试、持久工作副本与步骤复用、SVN 触发事件（`SVN_COMMIT`/post-commit hook 模板/修订轮询/令牌/去重/历史）、清理联动、schema v6、9 主 tab 界面适配 | `doc/sprint2.6.md` |
| Sprint 2.7 | 权限完善（已实现，2026-12-30，待独立验收） | 三级角色 `SUPER_ADMIN`/`ADMIN`/`USER`、唯一超管（启动配置口令、不可界面改密）、超管管理普通管理员与普通用户、用户归属与普通管理员范围、资源归属隔离与移交、审计、9 主 tab 权限适配；原 2.x 收口硬化移入 2.8 | `doc/sprint2.7.md` |
| Sprint 2.8 | 2.x 收口硬化（已实现并通过独立验收，2026-12-31，PASS WITH NOTES） | 参数化手动触发/触发参数（`params`/8192 上限/递归脱敏/`OB_TRIGGER_PARAMS`）、`keep-on-failure-days` 失败工作空间保留清理（默认 3 天/每日 4 点/仅失败终态/仅远程工作空间）、并发/队列策略（入口=项目+环境、同入口 409 `PROJECT_BUSY`、不同入口按项目 FIFO `QUEUED`、上限 20 `PROJECT_QUEUE_FULL`、排队取消/重启恢复）、环境 `adminOnly` 仅管理员可见/可部署（Schema v8）、2.x 收口审计修复、2.x 联动回归/全量测试/E2E/文档验收 | `doc/sprint2.8.md` |

## 3. 不在 Sprint 2.x（归入 Sprint 3.x）

- HTTP 步骤 / JENKINS 步骤 / 回调协议 / 任务与步骤状态跟踪增量 / 回调驱动 SCRIPT 模式。
- 部署后验证增强：SCRIPT 验证、复杂 HTTP 判定/SpEL、`REVERIFY`。
- 远程 SSH 部署目标注入、`${secret.NAME}` 密钥引用、外部通知/IM/邮件/通用 webhook、平台状态回写。
- Git 分支创建/删除触发事件、自定义脚本触发（脚本返回 true 才触发构建）。
- 并行/DAG、制品归档、审批流等远期能力。

## 4. 历史说明

- `doc/sprint2.1.md`、`doc/sprint2.2.md`、`doc/sprint2.3.md` 保留为历史记录；其中 `sprint2.2.md` 的现行归属见本文件与 `doc/sprint2.4.md`、`doc/sprint3.md`。
- `doc/sprint4.md` 保留为历史草案，SVN 现行计划见 `doc/sprint2.6.md`。
