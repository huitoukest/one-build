# Sprint 2.2 实施计划（顺延）：回调协议 + 状态跟踪 + 回调驱动步骤

> 状态：Sprint 2 拆分后的 2.2 部分（顺延，不在本轮 2.1 编码）。依赖 Sprint 2.1 完成并验收通过。
> 依据：`需求文档.md` v1.5（4.8、4.12、5.10/5.11）、`design.md §1/§13`、`sprint2.md`（总览）。
> 来源：原 `doc/sprint2.md` 的“回调协议 / 状态跟踪 / 回调驱动步骤”内容迁入并细化。**与 2.1 范围互斥**：2.1 = 远程 Git + INIT；2.2 = 回调通道与状态跟踪增量 / 回调驱动步骤。

## 1. 迭代目标

在 Sprint 2.1 远程 Git + INIT 闭环基础上，建立 `POST /api/callback` 回调通道与任务/步骤状态跟踪增量，支持 SCRIPT「执行后等待回调」模式（为 JENKINS 步骤复用），形成「合并 → 推送 → 步骤执行 → 回调推进 → 终态」的可观测闭环。

## 2. 闭环演示

触发一个「回调驱动」步骤（脚本或外部系统上报）→ 通过 `POST /api/callback` 上报 `RUNNING/SUCCESS/FAILED` → 任务与步骤状态、`externalId`、增量日志按 `stepIndex` 实时推进 → 最后一步成功则进入验证或直接 `SUCCESS`，失败则 `FAILED`。

## 3. 功能范围（需求映射）

| 模块 | 内容 | 需求章节 |
|------|------|---------|
| 回调协议 | `POST /api/callback`：任务 ID、`stepIndex` 校验；一次性回调令牌常量时间比较（`MessageDigest.isEqual`），失败 401/403；`status` 枚举 `RUNNING/SUCCESS/FAILED`；`resultCode` 可选（缺省按 `RUNNING=1`/`SUCCESS=0`/`FAILED=2` 映射）；`detailUrl` 仅 http/https、长度 ≤2048、只做展示；`message` 追加步骤日志（限长）；终态不可覆盖（`CANCELLED`/`INTERRUPTED` 不可改写）；重复/乱序回调幂等，同一 `stepIndex` 进度只前进不回退 | 4.8 / 4.7.5 |
| 状态跟踪增量 | `task_step` 运行态由回调推进；`callback_total_steps` / `callback_current_step`、`external_id`；双时间线（工具阶段 + 步骤时间线）；增量日志 `afterId` 的 2.2 增量（回调 `message` 追加）；进度只前进 | 4.12 / 5.10 / 5.11 |
| 回调驱动步骤 | SCRIPT「执行后等待回调」模式：注入 `callbackUrl` / `callbackToken` / `taskId` / `stepIndex`；以回调判定步骤完成（不使用轮询间隔）；空闲超时（长时间无回调按单步超时失败）、整体超时不可突破；为 JENKINS 步骤复用 | 4.7.3 / 4.7.5 / 附录 A |

## 4. 关键设计要点

- 回调令牌在任务创建时一次性随机生成，仅下发给对应回调驱动步骤；比较用常量时间算法防时序侧信道。
- 幂等口径：同一 `stepIndex` 的进度只前进不回退；终态任务回调只追加日志、不改变状态。
- 2.2 仅对 0 基业务步骤做回调推进；Sprint 2.1 引入的 `task_step(step_index=-1)` INIT 行不参与回调/超时/状态跟踪（设计已预留，不破坏 2.1 表结构）。
- `callback-base-url` 需内网可达（Jenkins 能回调本工具）；回调消息限长防日志膨胀。

## 5. 不在本迭代

- 本 2.2 轮次不重复 2.1 的远程 Git 与 INIT（已在 `doc/sprint2.1.md` 完成）。
- HTTP / JENKINS 步骤的完整实现、部署后验证、撤销、强制取消+审计、清理、普通用户管理、SVN 属 Sprint3/4（见 `doc/sprint3.md`、`doc/sprint4.md`）。

## 6. 验收（对应需求 10.x，2.2 增量）

- 10.5#26：构建工具按协议回调 → 步骤进度与日志更新；最后一步成功后进入验证或直接成功。
- 10.3#16：JENKINS 步骤回调 `RUNNING` 保持运行、`SUCCESS` 进入下一步、`FAILED` 终止；回调带 `stepIndex` / `externalId`。
- 回调幂等：重复/乱序回调进度不回退；终态不可覆盖（只追加日志）。
- 令牌校验：非法/缺失令牌返回 401/403；`stepIndex` 越界被拒；`detailUrl` 非 http/https 或超长被拒。
- 超时：回调驱动步骤长时间无回调按单步超时失败；整体超时不可突破。
- 兼容：2.1 的 `step_index=-1` INIT 行与 0 基业务步骤序号不被 2.2 回调逻辑误算（回归 `FrontendContractTest` 与既有集成测试）。

## 7. 前置与风险

- 前置：Sprint 2.1 完成并验收（远程 Git + INIT 稳定，`step_index=-1` 约定已定稿）。
- 风险：回调乱序/重复导致状态回退（幂等口径防护）；`callback-base-url` 内网可达性；回调消息膨胀；2.2 与 2.1 业务步骤序号兼容（`step_index=-1` 不参与回调）。
