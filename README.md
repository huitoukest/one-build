# one-build

## 项目简介

one-build 是一个面向内部团队的单机自动化构建/部署工具。核心特点是支持自定义多环境、多分支自动合并推回源，支持自定义步骤。全程 AI 辅助开发和设计：使用本地 Pencil 完成原型，AI 实现编码和验证；默认前后端一体，打包为单个可执行 JAR。

## 契合场景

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

### 计划

- sprint2

  - 回调协议 `POST /api/callback`、任务/步骤状态跟踪增量与回调驱动步骤
  - 部署时自动清理 30 天（可配置）内无提交的自动生成分支
  - 分支列表后端缓存与手动刷新（B 方案）
- sprint3

  - HTTP / JENKINS 步骤（含 `${secret.NAME}` 密钥引用）
  - 部署后验证、撤销、取消/强制取消、目标分支与日志定时清理
  - 审计日志、更强口令算法、远程 SSH 部署
- sprint4

  - SVN 来源接入、分支/路径浏览、SVN 合并与提交推送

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

[功能使用手册_v1](doc/use/功能使用手册_v1.md)：按登录与用户管理 → 环境 → 凭证 → 项目 → 步骤 → 选入分支并部署 → 查看日志的顺序说明配置与使用。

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
├─ git/         Git 命令、认证注入、合并与推送、工作空间
├─ task/        任务编排、状态机、项目锁、任务日志
├─ exec/        SCRIPT 执行与 SpEL 表达式
├─ config/      配置属性、安全配置、数据库初始化与迁移、单实例锁
├─ common/      通用能力（AES-GCM 加解密、脱敏、路径守卫、SSH 私钥规范化）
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
├─ settings.html                           个人设置与用户管理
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
- 凭证使用 AES-GCM 加密存储，接口不回显明文，日志与错误信息脱敏；用户口令以 md5+salt 存储（不保存/不回显明文）。
- 管理员与普通用户权限分离：配置、凭证、环境、步骤与用户管理仅管理员；普通用户仅可项目选入/切换环境、部署/触发、查看与取消自己发起的任务。
- 仓库不包含个人身份信息、本机绝对路径、私钥或真实令牌；发布前按 [AGENTS.md](AGENTS.md) 执行内容扫描与身份检查。

## 许可证

Apache License 2.0，详见 [LICENSE](LICENSE)。

Copyright 2026 one-build contributors.
