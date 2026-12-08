# JS 任务编排引擎

本模块替换旧任务队列。实施前计划和自审见 [计划](js-orchestration-plan.md)。节点树、begin/end 事件、子程序层级参考 CayleyArm_ws 的 Lua 在线编程；节点语义为 WCS 应用协议和流程控制，不包含机械臂运动指令。

## 运行架构

```mermaid
flowchart TB
  UI[任务编排 / 参数设置 / 实时看板] --> API[POST /program 接口]
  API --> STORE[(程序 / 运行快照 / 参数 / 节点事件)]
  API --> THREAD[10 个 Java 平台工作线程 · 无排队]
  THREAD <--> JS[每任务独立 Node.js 进程 · JS 节点解释器]
  THREAD --> LEASE[按应用持久互斥占用]
  LEASE --> PLC[完整设备协议握手]
  LEASE --> AGV[仙工导航发送 + 实际到站反馈]
  LEASE --> READ[只读协议采集]
  PLC --> ADAPTER[既有协议适配器 / PLC / 模拟器]
```

每次开始生成独立运行 ID，冻结程序、被引用子程序、任务参数默认值和本次输入。设备节点通过协议 ID 读取当前点位，程序运行期间禁止修改所用设备的有效协议。系统参数按租户共享，每个检查点重新读取，写入使用版本 CAS；冲突明确报错，不能用无版本全量覆盖。

单个任务只有一个 Java 工作线程及一个 JS 进程，最多 10 个，包括暂停和等待应用的实例。第 11 个请求返回业务码 429，不进入隐藏队列。每个运行只持有当前协议对应的一个应用，完整协议结束后释放；不同应用可以并行，同应用串行等待。监控读取不属于程序调度，不中断既有设备状态采集。

本期支持 **单个活动后台实例**。服务启动时将未结束运行标记为 `interrupted / PROCESS_RESTART`，保留结果不确定的应用占用，不自动重放动作。禁止用多个活动实例共享同一运行数据库；集群主节点选举不在本期范围。

程序现在保存为 [JS/XML 工程](program-projects.md)，支持目录选择、代码生成、文件/文件夹导入和 ZIP 导出；源程序原位编辑，运行仍冻结当前代码与依赖。

## 节点与参数

| 类型 | 执行语义 |
|---|---|
| `PROGRAM` / `BLOCK` | 顺序执行 `children`；编辑器用 BLOCK 创建嵌套容器 |
| `PROTOCOL` | 使用 `appId/protocolId` 选择设备应用及当前协议，execute 等待设备动作完成，read 读取状态 |
| `SET` | `target=task.name/system.name`；`value` 是 JSON 字面量或 `{"expr":"JS 表达式"}` |
| `IF` | 条件为真执行 children；否则按 branches 的 ELSEIF、ELSE 顺序选择一个分支 |
| `WHILE` | 条件为真时重复 children；每轮有检查点 |
| `WAIT` | durationMs 时间等待，或 condition + timeoutMs 条件等待；每 100ms 检查控制和系统参数 |
| `REPEAT` | `repeatMode=count` 时按 `repeatCount` 重复 children，完成后继续后续节点；`repeatMode=forever` 时一直重复，直到任务停止或失败 |
| `CALL` | 有 programId 时调用冻结子程序，独立 task 参数和 inputs/outputs 映射；无 programId 时顺序执行内嵌 children，共享当前 task |
| `SCRIPT` | 有界 JS 语句块，可写函数、循环、条件；块结束后执行 children，允许再次嵌套 SCRIPT/CALL |

REPEAT 编辑器只有“一直重复”和“重复几次”两个可选模式。次数必须为 1～1000000 的整数，不能留空；新节点默认重复 1 次。每一轮按顺序执行全部子节点，支持嵌套 REPEAT/CALL/SCRIPT；一直重复每轮让出 100ms，可暂停、恢复和停止，不会执行它后面的同级节点。`iteration` 事件记录 `iteration` 与 `total`，一直重复的 `total` 为 null。

旧节点不批量改写：未提供 `repeatMode` 时，`condition=true/false` 分别兼容为重复 1 次/一直重复；其他条件继续保留 Lua repeat-until 的至少一次语义。编辑器会提示旧条件，选择新模式才删除 `condition`。新模式不得同时提供旧条件，避免两种结束规则混用。

条件直接填写 JS，例如 `task.count < 10 && system.ready`。参数表单使用 JSON 字面量（字符串需引号），或 `=task.station` 表达式。输出映射形如 `{"status_Position":"task.position"}`。脚本能访问 `task`、`system`、最近的 `result`、当前调用层的 `results[nodeId]`。大整数使用十进制字符串与协议的 decimal_string 编码，避免 JS Number 精度丢失；脚本拒绝输出不安全整数、NaN 和 Infinity。程序级参数默认值在参数设置页选择具体程序维护，运行时复制成各自的 task；SCRIPT/SET 不回写程序默认值。

仙工 3051 的“目标站点”使用直接文本输入：填 `AP0` 即可，适配器生成 `{"id":"AP0"}` 和协议帧，无需用户写 JSON。仍支持 `=task.station`、`=system.station` 参数表达式；旧程序中的字符串值及旧引号输入兼容，站点 `123` 也保持字符串而非数字。其他协议及 SET 的输入规则不变。

协议返回值和完成信息的右侧是**参数目标**，不是需要与返回字段同名的声明。可填 `task.navCode`、`task.arrived`、`task.currentStation` 等有效名称（字母/下划线开头，其后为字母、数字或下划线，名称最长 64 字符）；不能只写 `arrived`。映射规则如下：

| 目标 | 是否预先登记 | 可见范围与保存方式 |
|---|---|---|
| `task.xxx` | 不需要，运行时自动创建/覆盖 | 本次运行的当前程序及内嵌节点共享；不回写默认参数，不自动传到其他运行 |
| `system.xxx` | 需要，在参数设置创建同名、类型匹配的系统参数 | 同租户各任务共享，持久保存；写入使用版本检查 |

例如把 `arrived` 映射到 `task.arrived`，后续 IF 条件可写 `task.arrived === true`；把 `current_station` 映射到 `task.currentStation`，后续站点输入可写 `=task.currentStation`。留空则不映射。引用式 CALL 的子程序有独立 task，需要 CALL 输入/输出映射传递。所有返回映射仅在节点成功完成后写入；导航失败查看运行的 `error_code/error_source/message`，不会把失败回执写入成功输出映射。返回为 null 的字段若映射到系统参数，应使用可容纳 null 的 `json` 类型；`string/number/boolean` 参数不接受 null。

SCRIPT 仅面向 JSON 数据计算，不提供 `process`、`require`、文件、网络或设备对象；禁用 ArrayBuffer/类型化数组和 WebAssembly 外部内存分配。表达式/脚本不是任意第三方代码托管服务；Node `vm` 本身不作为权限隔离边界，编辑和运行入口限管理员，进程隔离和预算用于故障约束。异步网络协议必须通过 PROTOCOL 节点调用。

先选择应用，再从该应用下选择协议。普通设备使用应用当前启用的协议。仙工允许选择任一所属、已发布且启用的独立功能，旧组合协议不出现在任务目录。未发布、停用或上位入站协议显示原因且不可选作设备执行节点。只读传感器只提供 read。设备 execute 按设备处理器完成原有握手；仙工 AGV 发 3051 后还需目标站点匹配、导航完成、定位在目标站和停稳反馈，再结束节点。`accepted` 仅表示受理，不表示到站。未知 AGV 执行适配器拒绝执行。

`/program/protocols` 给出 `function_api` 和各自的 `operation_schemas`：3051 只有 execute，1020/1004/1005 只有 read，界面不再让用户在一个仙工协议里选择导航或整车读取。3051 的 `outputs` 只有 `ret_code/err_msg` 两个原生下发回执字段；`completion_outputs` 是单独的 WCS 到站信息 `arrived/task_status/target_id/current_station/is_stop`，节点分别用 `outputs/completionOutputs` 映射。三类查询各自返回对应 API 的字段及 ret_code/err_msg，不夹带其他功能状态。可选固件字段缺省为空。输出只有节点成功完成后才写入任务参数。

V30 自动迁移旧定义：导航输出映射分开存储；旧整车读取或携带额外状态输出的旧导航节点转为 BLOCK，依次执行独立功能并按原字段汇总。迁移保留原节点 ID、参数、映射和 `result/results[旧节点ID]` 访问方式；新字段 `resultSources/resultFields` 只用于兼容结果聚合。历史运行快照不改写。JS 的导航结果对象为兼容旧脚本仍含完成信息，这不改变原生 3051 的协议定义。

到站过程使用同一状态连接的新鲜 1020/1004/1005/1050/1020 查询组，前后导航状态一致才判定，并核对本次任务关联、目标、定位、速度及故障。状态持续等待时保留应用独占和当前节点高亮；暂停设备、停障、旧同站点完成状态均不会被误判为成功。成功需两次以上一致观测、跨越至少 200ms 停稳；具体判据、故障码来源与旧版协议关联限制见 [仙工导航说明](seer-agv-navigation.md#任务编排中的到站闭环2026-11-13)。

```json
{
  "name": "搬运程序",
  "definition": {
    "nodes": [
      {"id":"init","type":"SET","target":"task.count","value":0},
      {"id":"loop","type":"REPEAT","repeatMode":"count","repeatCount":3,"children":[
        {"id":"delay","type":"WAIT","durationMs":100},
        {"id":"count","type":"SCRIPT","script":"task.count += 1;","children":[]}
      ]}
    ]
  }
}
```

设备节点需用 `/program/protocols` 返回的本环境 AppID 和协议 ID 构造，不能复制其他环境的 ID。

## 控制、错误与恢复

状态：`running`、`waiting_application`、`waiting_navigation`、`pausing`、`paused`、`stopping`、`completed`、`failed`、`cancelled`、`interrupted`。3051 的 `timeoutMs` 是应用/下发预算，`navigationTimeoutMs` 单独控制到站等待，默认 0 持续等到最终站点到位或报错，不能用途经点判成功。`waiting_navigation` 显示“等待导航到站”，并区分受理、任务等待、行驶、设备暂停、状态切换和停稳核对。编程页在原左侧程序树高亮当前步骤及引用子程序，右侧显示运行状态和完成/错误码；运行历史及协议返回事件继续保存在后台。本页不再展示实例列表、参数覆盖或另一棵运行树。

暂停和停止是协作控制。WAIT 和节点边界可响应，JS 语句块在执行预算内完成后响应；已开始的设备协议先完成交接，所以先显示 pausing/stopping。这不是设备急停。暂停保留 JS 执行栈、循环状态、子程序参数；恢复继续原位置，不重新开始节点。应用等待时间不计暂停时长，协议执行开始后使用自己的超时预算。

返回 `error_code` 为字符串，避免设备原生码和引擎码混淆：

| 来源 / 例子 | 含义 |
|---|---|
| application / `18`、`60002` | 原生设备故障码、仙工协议拒绝码，保留原值 |
| protocol / `4222` | 适配器通信错误，保留适配器错误码 |
| engine / `JS_TIMEOUT`、`JS_ERROR` | 脚本超时、语法或运行异常 |
| engine / `WAIT_TIMEOUT`、`STEP_LIMIT` | 条件等待超时、执行预算耗尽 |
| engine / `APPLICATION_WAIT_TIMEOUT` | 等待其他活动运行释放应用超时，本次协议未发送 |
| engine / `APPLICATION_RECONCILIATION_REQUIRED` | 历史占用无法自动确认已空闲，返回占用运行 ID 及核对失败原因，不空等协议超时 |
| engine / `PROTOCOL_TIMEOUT` | 已开始的完整设备协议执行超时，禁止自动重发 |
| engine / `JS_PROCESS_EXIT` | JS 子进程退出或资源限制；JVM 继续承载其他运行 |
| engine / `PROCESS_RESTART` | 后台重启；运行中断，需要核对后新建运行 |

协议执行结果不确定时保持应用占用。仙工导航节点在用户手动新建运行时，会在应用锁内自动核对旧运行、旧导航与配置，以及连续两次新鲜的无任务/终态、定位和停稳反馈；确认空闲后解除旧导航锁与占用，再执行用户的新运行，并写入 `applicationReconciled` 事件。旧失败结果不改写为成功，不会因重连而自动重发。具体判据见 [恢复后重新运行](deployments/2026-11-13-navigation-reconcile.md)。其他不能自动核对的情况仍可由管理员核对实物后调用 release-app，后台再次验证运行已结束、物理空闲及无其他执行记录；AGV 人工释放前还需确认导航下发锁。手工释放不会发送运动指令。

AGV 导航发送前被拦截（例如旧指令待核对、车辆正在执行任务、版本或配置失效）会返回原错误码，并释放本次运行刚取得的应用占用，不产生新导航记录、不解除旧导航锁。通过全部发送前检查后，导航服务在应用行锁内、写入 `sending` 记录之前通知执行器保留占用。已关联本次导航、设备明确报告失败或取消且已停稳时，自动核对解除本次导航锁并释放应用占用，保留原生错误码及失败证据；用户修正参数或排除故障后手动重新运行，不自动重发。登记结果不明、回执丢失、超时、导航仍在执行、外部改目标或连接变更时仍保留核对锁；再次核对失败也保留锁，且不覆盖原错误码。明确未发送、设备拒绝及正常到站仍按确定结果释放。不能仅根据 `409` 或 `sent=false` 判断未发送。

## 接口

全部 `POST application/json`，JWT Bearer 鉴权，统一 ApiResponse。列表、详情和目录按当前用户租户读取；保存、启动、控制、参数写入及释放要求 admin。

| 路径 | 请求体 / 结果 |
|---|---|
| `/program/list` | `{}` → 程序定义列表 |
| `/program/save` | `{id?,name,directory?,definition:{nodes:[]}}` → 原位更新 JS/XML 工程，不需要源程序版本 |
| `/program/protocols` | `{}` → 应用协议目录、可用性、请求/响应字段 |
| `/program/start` | `{programId,requestId,parameters?:{}}` → 运行记录；requestId 8–64 位且同租户唯一，同输入重复调用返回原记录 |
| `/program/control` | `{runId,action:"pause/resume/stop"}` → 运行记录 |
| `/program/runs` | `{}` → 最近 200 个运行 |
| `/program/detail` | `{runId}` → 快照、状态、调用栈、参数、最近 200 条事件、应用占用 |
| `/program/parameters` | `{scopeId:"system/程序ID"}` → 名称、类型、值、版本 |
| `/program/parameter/save` | `{scopeId,name,type,value,version}`；新建 version=0，类型 number/string/boolean/json |
| `/program/parameter/delete` | `{scopeId,name,version}`；已被修改则冲突 |
| `/program/release-app` | `{runId,appId}`；服务端核验后释放结果待核对的应用 |

运行入口包括管理端程序接口和应用 TASK OpenAPI。为兼容 WMS 原协议直派，`/open/task/dispatch` 接受原报文，并在当前运行内核中执行一段设备作业。直派和 TASK 共用入站业务号认领及设备占用，数字任务和原业务号仍供现有查询、对账及回调使用。[TASK 接入与直派契约](plans/2026-12-03-task-root-openapi-wms.md)

## 数据迁移与删除范围

[V28](../backend/src/main/resources/db/migration/V28__js_program_runtime.sql) 新建程序、参数、运行、事件、应用占用五张表。只取消没有物理开始、没有派发时间、没有原生任务号占用的旧 pending/waiting 行；在飞和结果不确定的历史证据原样保留，并阻止新程序占用该设备。

物理删除 TaskEngine、TaskRecoveryScheduler、task/orchestrate 策略及链编排、旧 dispatch/cancel/retry 服务入口、管理及开放队列入口，重写 TaskView，移除前端旧队列 API，实时看板切换到运行实例。保留 task 包的设备握手、协议调用记录、原生任务号、历史对账代码及历史数据库迁移；它们不再扫描或调度队列。历史链表仅作引用保护和既有历史回调使用。

部署切换前应排空或现场核对旧在飞任务，备份数据库后执行 V28。数据库历史迁移文件不改写。工程和未结束运行引用的应用与协议禁止删除，编辑、维护写入和导航发送也受应用占用约束。

[V29](../backend/src/main/resources/db/migration/V29__agv_navigation_response.sql) 仅为导航记录增加可空 `response_payload` 保存原始回执 JSON；历史记录保持 null，不补造原始响应。当时部署见 [导航闭环验收](deployments/2026-11-13-seer-arrival.md)。

[V30](../backend/src/main/java/db/migration/V30__seer_independent_functions.java) 为每个仙工应用追加四份独立协议和 `wcs_seer_function_binding`，原协议标为历史保留，原发布快照不改写。程序定义引用迁移后版本递增一次，前后内容保存在 `wcs_seer_split_audit`。连接配置、参数、历史运行及未确认导航记录保留。后台监控通过三份查询协议组合显示状态；应用主版本绑定 1020，仅作为监控配置锚点。当前部署见 [独立协议部署记录](deployments/2026-11-13-seer-functions.md)。

## 资源配置与验证

| 项目 | 默认预算 |
|---|---|
| backend 容器 | 8GiB、4 CPU、512 PID、init=true |
| JVM | Xms512m、Xmx2g、Xss1m、MaxDirectMemorySize512m |
| JS | Node 22，每任务 old-space 128MiB、semi-space 8MiB，最多 10 个进程 |
| 数据库连接池 | maximum-pool-size=20，minimum-idle=2 |
| 语句块 / 表达式 | 默认 500ms；受配置上限 5000ms 限制 |
| 节点树 / 调用 | 每定义 1000 节点、32 层；子程序调用最多 16 层，禁止循环引用 |
| 定义 / 快照 | 单定义 256KiB；程序及子程序运行快照 512KiB |
| 执行预算 | 默认 100000 个节点/循环检查点；显式 REPEAT 两种模式及旧常量条件兼容模式按每轮计数，结束后恢复外层预算，内部和外层 WHILE 仍受限制；WAIT 的 100ms 轮询不消耗此预算或写入重复事件；超限明确失败 |
| 单参数 / 参数数 | 64KiB / 每作用域最多 256 个 |

环境覆盖：`CAYLEYWCS_BACKEND_MEMORY`、`CAYLEYWCS_BACKEND_CPUS`、`CAYLEYWCS_JAVA_OPTIONS`、`CAYLEYWCS_JS_HEAP_MB`、`CAYLEYWCS_DB_POOL_SIZE`；独立进程由 `cayleywcs.program.node-command` 指定。本机开发须安装 Node 22。`wcs.program.active` 指标观察占用的运行名额。Docker 中配置留有 JVM 元空间、V8 年轻代和原生分配余量；old-space 不是整个进程 RSS 的硬限额，仍需按实际脚本、协议负载和连接数容量验收。

既有 Temurin 25 C2 崩溃是独立事故，增加堆和容器内存不能证明修复该问题。2026-11-13 已按后续部署指令替换当前前后端，沿用 Temurin 25.0.5+8、完整 C2 和原 JIT 日志参数，增加上述明确的堆与容器资源限制。部署过程及实测边界见 [当前 Docker 验收](deployments/2026-11-13-js-program.md)。

测试入口：

```text
node --test backend/src/test/js/runtime.test.cjs
cd backend
mvn -Dtest=ProgramRuntimeIntegrationTest,ProgramMigrationTest,AgvNavigationIntegrationTest,TaskPayloadExecutionIntegrationTest test
mvn test
cd ../frontend
npm run type-check
npm run build
```

浏览器操作验证：[program-engine-ui.mjs](../frontend/tests/program-engine-ui.mjs)，使用 CAYLEY_BROWSER_MODULE_DIR 指定 Playwright 安装目录，CAYLEY_UI_URL 指向隔离 Vite 服务。

隔离 Docker 的 HTTP 验证脚本见 [program_engine_smoke.py](../scripts/program_engine_smoke.py)，实际测试结果另存项目 `.logs/`。需明确区分模拟器实测、现场设备实测和长时稳定性验收。

已授权的现有 Docker 部署使用 [program_engine_deployment_acceptance.py](../scripts/program_engine_deployment_acceptance.py)：不依赖历史模板，创建显式点位合同的独立内存输送线模拟应用，验证完整控制流、参数作用域、应用互斥、协议暂停交接、原生故障码和十路真实模拟协议并发。仅操作本次新建应用，测试结束关闭连接，程序/参数/历史保留。每次重跑会新建带唯一前缀的夹具；运行前应确认当前有十个空闲任务名额，并提供测试管理员凭据。
