# one-build

## 项目简介

one-build 是一个面向内部团队的单机自动化构建/部署工具。核心特点是支持自定义多环境、多分支自动合并推回源，支持自定义步骤。全程 AI 辅助开发和设计：使用本地 Pencil 完成原型，AI 实现编码和验证；默认前后端一体，打包为单个可执行 JAR。

## 契合场景

适配研发流程说明：[OneBuild 研发流程说明](doc/use/OneBuild研发流程说明.md)。

- 项目不是很多，最多几十个，单机管理即可
- 可能有多个环境，每个环境的目标服务器可能不一样
- 需要多分支自动合并部署

  - 例如：项目需求和时间排期不稳定，一个需求分支匹配灵活开发和发布，基于主分支拉取了a分支，但是a分支不清楚什么时候上线，所以开发测试环境都是临时集成测试，后续等到发布后才合并发布。
  - 例如：重大功能修改，必须在某环境测试很长的时间，但是又不发布，此时就需要和其它功能在测试环境共存很长时间却又不发布，这种灵活自动合并就比较方便
- 用户权限较为简单，只需要一个管理员配置加上最多数十人的账号管理

### 已实现

- 支持管理员、用户管理（sprint1；sprint2 增加普通用户管理：管理员可添加/禁用/重置普通用户，普通用户仅可项目选入、切换环境、部署/触发与查看日志）
- 支持多分支自动合并和回推（sprint1 本地 Git；sprint2 支持远程 Git HTTPS/SSH 凭证接入、合并与推送拆分、项目级 `autoPush` 自动推送开关，合并冲突时保留冲突分支之前的已合入前缀并标出冲突分支）
- 支持自定义多环境、多步骤配置（sprint1；sprint2 统一为预处理/自动处理/自定义/结束前 4 类步骤，内置 3 个自动处理步骤，支持环境变量、单步测试、前序步骤输出引用）
- 支持凭证、工作空间与部署日志（sprint2）：TOKEN / SSH_KEY / USERNAME_PASSWORD 凭证 AES-GCM 加密存储与日志脱敏；统一工作空间规则（本地路径项目直连 / 远程项目 `<workspaceRoot>/<projectId>_<cleanName20>`）；任务时间线、步骤日志与页面内联进度
- 事件触发、Cron 与多级令牌（sprint2.5）：顶层管理员「触发」tab（9 主 tab）统一管理触发规则（环境必选、项目与来源分支集合至少一项、PUSH/TAG/MR_MERGED/CRON 单选、唯一条件防重、过滤参数校验）、触发历史与 Cron 调度（6 段表达式预置/校验/下次时间预览、启停、立即执行）、三级入站令牌（`glo_`/`pro_`/`env_` + 15 位随机串，列表掩码、管理员多次查看明文、POST body 精确等值搜索、过期/吊销、环境 > 项目 > 全局优先级与同级轮换）；GitHub/GitLab/Gitee/Gitea/通用 HTTP Webhook 按平台验签或 Bearer 令牌、`deliveryId` 去重、`auto_merge/` 自动分支忽略，支持 push/tag/MR merged 事件；开放触发 API `POST /api/open/trigger`（仅 `Authorization: Bearer` + 雪花 `ruleId` 字符串）；任务详情展示触发来源并注入 `OB_TRIGGER_*` 变量
- 独立闭环补齐（sprint2.4）：部署后验证步骤（用户自定义步骤可选配，预置 HTTP 探针支持自定义请求头/延迟/超时/间隔/期望数据，作为普通步骤计入序号与计数）、任务详情响应式步骤方框网格（每行 4–8 个）、管理员强制取消、审计日志与用户管理顶层 tab（8 主 tab，普通管理员可见全部，普通用户不可见）、自动分支清理（默认仅清理自动合并分支、30 日内无提交或合并记录、默认保留最近 20 个、每日 3 点定时触发；支持正则/触发事件/判定基准/dry-run/保护规则）与任务日志保留、分支列表后端缓存与手动刷新、bcrypt 口令（兼容旧 md5 惰性升级）与资源归属字段预留

### 计划

- sprint2（独立闭环 + Git/SVN + 事件/Cron 触发，详见 [doc/sprint2.md](doc/sprint2.md)）

  - sprint2.6：SVN 全链路接入、路径浏览、合并提交与 SVN 触发事件
  - sprint2.7：多级管理员权限与数据归属、2.x 收口
- sprint3（外部集成与增强，详见 [doc/sprint3.md](doc/sprint3.md)）

  - HTTP / JENKINS 步骤、回调协议与回调驱动步骤、验证增强、远程 SSH 部署、`${secret.NAME}`、外部通知
  - 自定义脚本触发（脚本返回 `true` 才触发构建）、Git 分支创建/删除事件

## 快速开始

### 启动

前置：JDK 17、Maven 3.6.3+、已安装 `git`（远程 SSH 项目另需可用 OpenSSH `ssh`）。

```bash
# 构建
mvn -q -DskipTests package

# 运行（默认端口 8088）
java -jar target/one-build-1.0.0-SNAPSHOT.jar
```

- 默认地址：`http://localhost:8088`
- 默认管理员：`admin / admin123`（仅开发默认值，部署前必须修改）
- 数据目录：默认使用 JAR 所在目录，可用 `ONE_BUILD_HOME` 指定

### 功能使用手册

[功能使用手册_v1](doc/use/功能使用手册_v1.md)：按登录与用户管理 → 环境 → 凭证 → 项目 → 步骤 → 选入分支并部署 → 查看日志 → 事件触发/定时构建/多级令牌与开放 API 的顺序说明配置与使用。

### 后端

**技术栈**

- Java 17、Spring Boot 3.2.5、Spring Data JPA、Spring Security、Maven
- H2 文件数据库（单机单实例）、Hutool 5.8.25
- Git CLI（`ProcessBuilder` 调用系统 `git`），无额外 Git/SSH 客户端库

**结构**

```text
src/main/java/com/onebuild/
├─ auth/        认证、会话与 CSRF、管理员与普通用户管理
├─ credential/  凭证 CRUD、加密存储、连通性测试
├─ project/     项目、分支列表、回收站、工作空间目录树
├─ environment/ 环境与变量装配
├─ trigger/     触发配置与统一步骤（4 类 + 3 个内置自动步骤）
├─ triggerrule/ 统一触发规则、Cron 调度、触发历史与执行编排
├─ token/       多级入站触发令牌（格式/加密存储/优先级/Bearer 认证）
├─ webhook/     Git 平台 Webhook 验签与开放触发 API
├─ verify/      部署后验证步骤（HTTP 简单探针、自定义请求头、配置校验）
├─ cleanup/     自动分支清理策略/执行/定时、任务与日志保留清理
├─ audit/       审计日志写入、脱敏与查询
├─ git/         Git 命令、认证注入、合并与推送、工作空间、分支列表缓存
├─ task/        任务编排、状态机、项目锁、任务日志
├─ exec/        SCRIPT 执行与 SpEL 表达式
├─ config/      配置属性、安全配置、数据库初始化与迁移、单实例锁
├─ common/      通用能力（AES-GCM 加解密、脱敏、路径守卫、SSH 私钥规范化、归属辅助）
├─ web/         健康检查
└─ startup/     启动恢复（非终态任务置 INTERRUPTED、清锁、清理孤儿进程）
```

`src/main/resources/` 包含 `application.yml`、`schema.sql` 与静态前端 `static/`。

**配置说明**

[后端启动与配置说明](doc/use/后端启动与配置说明.md)：运行前置、数据目录、配置项与默认值、工作空间与运维说明。

### 前端

**技术栈**

- 原生 HTML / CSS / JavaScript + 原生 `fetch`，无前端构建链
- 本地内置 Bootstrap 5.3 静态资源（`vendor/bootstrap/5.3`），无 CDN / 外部运行时依赖
- 由 Spring Boot 直接托管静态资源，随 JAR 一起发布

**结构**

```text
src/main/resources/static/
├─ login.html                              登录页
├─ index.html / tasks.html / steps.html    项目 / 任务 / 步骤
├─ environments.html / credentials.html   环境 / 凭证
├─ audit.html                               审计日志（管理员）
├─ users.html                               用户管理（管理员）
├─ settings.html                           个人设置
├─ admin.html                              旧地址兼容重定向
├─ css/                                    app.css 与各页面样式
├─ js/                                     common.js 与各页面脚本
└─ vendor/bootstrap/5.3/                   本地 Bootstrap 静态资源
```

**配置说明**

[前端配置说明](doc/use/前端配置说明.md)：页面入口、路由与权限、共享约定、静态资源修改与验证方式。

## 安全与隐私

- 面向内网单机部署，未针对公网暴露做加固；禁止启动多个实例。
- 部署前必须修改默认管理员口令（`admin / admin123`）和开发主密钥（`ONE_BUILD_MASTER_KEY`）。
- 凭证使用 AES-GCM 加密存储，接口不回显明文，日志与错误信息脱敏；用户口令以 bcrypt 存储（兼容旧 md5+salt 记录并在登录后惰性升级；不保存/不回显明文）。
- 管理员与普通用户权限分离：配置、凭证、环境、步骤、审计日志、清理/强制取消与用户管理仅管理员；普通用户仅可项目选入/切换环境、部署/触发、查看与取消自己发起的任务。
- 仓库不包含个人身份信息、本机绝对路径、私钥或真实令牌；发布前按 [AGENTS.md](AGENTS.md) 执行内容扫描与身份检查。

## 许可证

Apache License 2.0，详见 [LICENSE](LICENSE)。

Copyright 2026 one-build contributors.
