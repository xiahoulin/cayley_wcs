# JS 任务编排验证记录

日期：2026-11-12。任务：TASK-20261112-FB78B04D。基线：29b422b；本次修改未提交、未替换现场运行容器。

以上是 11 月 12 日源码验收时点。后续已于 **2026-11-13** 按用户部署指令更新当前 Docker 前后端，完成数据保留及模拟器验收，见 [部署记录](deployments/2026-11-13-js-program.md)；本页保留当时隔离测试事实。

## 需求验收

| 需求 | 实现与证据 |
|---|---|
| 开始、暂停/恢复、当前步骤、错误码、完成提示 | 独立运行实例；Java + Node 检查点；真实 HTTP 和浏览器操作通过 |
| 应用协议最小粒度、动态参数、返回参数 | 发布协议目录；请求合同校验；实际 sim 握手后输出位置 7/9；protocolResult 事件持久化 |
| 每任务线程、10 并发、应用互斥 | 10 个平台工作线程及隔离 JS 进程；同应用串行、异应用并行；第 11 个业务码 429；停止释放容量 |
| 当前节点高亮 | 运行快照树与调用栈；浏览器确认 WAIT 高亮且暂停后位置保留 |
| SET / IF / ELSEIF / WHILE / WAIT / REPEAT | Node 用例覆盖条件选择、循环、repeat-until、等待更新、超时与执行预算 |
| 程序/系统参数、子程序、JS 块嵌套 | 默认值与运行副本、租户共享 CAS、冻结子程序输入输出、嵌套 SCRIPT/CALL 均通过 |
| 完全替换旧队列 | 删除旧调度器/策略/任务链/派工取消重试入口与前端封装；原路由不再接受派工；底层协议调用记录及握手保留 |
| 重启与设备未知结果 | 未完成实例标 interrupted；不自动重放；应用占用保留；物理空闲核验后释放，原故障码及历史保留 |

## 自动化结果

- 后端全量：**401 项，391 通过，0 失败，10 跳过**。跳过的是可选外部 MQTT、外部 PLC、现场 AGV、另行配置的 PostgreSQL 专项；不是将失败改成跳过。新增 PostgreSQL 部署与 HTTP 运行另有下述实际测试。
- Node JS 运行时：**11/11**，包括无限循环、异步微任务超时的独立进程约束、数字范围、禁用外部缓冲区、WAIT 轮询不消耗节点预算。
- 原前端点位输入测试：**8/8**；`vue-tsc --noEmit`、Vite 构建通过。
- 浏览器真实 UI：**8/8**；完成程序编辑保存、切换节点不丢值、启动/高亮/暂停/恢复/完成、参数新增与版本更新，无浏览器运行错误。修复了首次参数加载覆盖刚输入内容的竞态。
- 真实 SRC TCP 模拟器：发送 3051、等待实际到站完成、返回当前站点、拒绝码 `60002` 原样返回；非实体车辆运动。
- V27→V28 实际 Flyway 升级：未开始旧行取消；在飞/结果未知行保持；历史完成行保留；重复迁移不重复执行。
- 隔离 PostgreSQL 17 + Redis + Docker：HTTP 验证 **12/12**。实际 Flyway 到 V28、真实 sim 数据读写、输出参数、应用锁、系统 CAS、10 个子进程、第 11 个拒绝、暂停恢复、停止容量回收和旧路由退役。

## Docker 资源采样

独立后台端口仅绑定本机 20031，独立数据库及网络；没有访问现场 PLC/AGV。镜像运行时为 Temurin 25.0.5+8 与 Node **22.23.5**，Node 和 JRE 均使用已核对的镜像 digest。

| 配置 / 采样 | 结果 |
|---|---|
| 容器预算 | 8GiB / 4 CPU / 512 PID / init |
| JVM | Xms512m、Xmx2g、Xss1m、MaxDirectMemorySize512m |
| JS | 每进程 old-space 128MiB、semi-space 8MiB；实际 10 个 Node 进程 |
| 10 并发持续采样 | 45 秒，16 个资源样本；前后另有真实协议执行 |
| 容器内存 | 759.1–805.5MiB，含 JVM 与 JS 子进程 |
| Docker CPU 百分比 | 8.01%–37.81%；Docker 口径 100% 约为一核，不是 4 核总额的百分比 |
| PID | 151–175 |
| OOM / 重启 | OOMKilled=false，RestartCount=0 |

这是一轮有限时长、指定脚本和模拟器负载的容量验证，不代表所有用户脚本或长期生产工况的稳定性证明。既有 JVM C2 崩溃事故没有在本任务中闭环，不能把增大堆内存解释为修复该缺陷。

完整 Docker 多阶段构建在远程 Maven `dependency:go-offline` 预取阶段长时间停滞，已停止该验证构建。验证采用本机 Maven 构建的同一 JAR，并用相同的已固定 JRE 和 Node 运行层制作独立测试镜像；容器内 Node/JVM 与实际业务均已运行验证。最终 JAR SHA-256：`A50F1E81B01A295E08F4ADC7047DD0A150446BA4126D01467CDA0A94B8E6CEC8`。

## 证据位置与边界

项目 `.logs/` 保存：`program-retirement-regression.log`、`program-test-counts.json`、`program-docker-final-evidence.json`、`program-delivery-smoke.json`、`program-ui-final/result.json` 及界面截图。测试脚本和语义说明分别为 [HTTP](../scripts/program_engine_smoke.py)、[UI](../frontend/tests/program-engine-ui.mjs)、[引擎说明](js-program-engine.md)。

工作区 `sync_to_claude.py --check` 通过；`doctor.py` 报 8 处既有薄指针问题，位置在旧 worktree 与 WMS 培训文档，未修改本次任务之外的文件。`git diff --check` 和 Compose 配置校验通过。

本期是单个活动后台的程序引擎。暂停/停止不代替物理急停；新程序没有自动迁移旧 MES/WMS 派工接口，也不新增程序完成 Webhook。现场部署、真实设备运动联调、长时稳定性及现有 JVM C2 事故应分别验收。
