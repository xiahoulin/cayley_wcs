# 仙工 AGV IP 配置与站点导航

任务：`TASK-20261112-DBAB1D0A`；独立协议重构：`TASK-20261113-D6B07C34`。

## 使用

在「应用管理 → 仙工 AGV → 编辑」维护车辆 IPv4 地址。地址保存到该应用的 `conn_params.ip`，状态查询和导航共用；原有端点引用、超时、发布点位及其他应用配置保留。原连接处于开启状态时，保存连接参数后自动重连。存在尚未核对的导航下发记录时，禁止修改连接参数或切换协议。

在「连接监控 → 仙工 AGV → 导航至站点」填写**当前地图站点 ID**，例如 `AP0`，点击「发送导航指令」。这里的名称不是地图显示标签，不做模糊匹配。站点附带的动作仍由车辆地图配置决定。系统不抢占控制权，不自动重发运动命令。

在「任务编排 → PROTOCOL → 仙工应用 → 3051」的“目标站点”同样直接填写 `AP0`，无需引号或 JSON；适配器负责生成原生请求。可用 `=task.station` 引用运行参数。右侧返回值可映射到自动创建的本次运行参数（如 `task.arrived`），或预先定义且类型匹配的系统参数（如 `system.arrived`）；详细作用域见 [参数与输出说明](js-program-engine.md)。

下发接口仅面向已登录管理员，并限制在当前账户所属应用；检查当前发布版本、配置代次、应用启用状态、连接、未完成任务和未清理的设备任务号。发送前重新查询定位、速度及导航状态，要求定位置信度有效、任务已结束或空闲且底盘停稳。配置不足、设备拒绝、应答无法确认都会明确提示。

连接监控窗口的成功或结果不确定下发保留锁定。下一次下发前，操作员须核对车辆实际状态，并在窗口中点击「核对车辆状态并解除锁定」；后台再次确认任务已结束且停稳。此窗口是**单次导航下发与回执功能**。任务编排中的 3051 节点另有自动等待到站逻辑，见下文；编排暂停不等于车辆急停。

## 协议与点位

协议类型仍为通用 `tcp`，应用适配器为 `seer_agv`。`SeerConnectionSettings` 解析应用地址，`SeerTcpAdapter` 保持三类状态查询，`SeerNavigationSession` 负责独立导航连接的组包和回执校验。

| 连接参数 | 作用 |
| --- | --- |
| `ip` | 应用维护的 IPv4 地址，优先于历史部署端点的地址 |
| `endpointRef` | 可选历史端点引用，保留租户归属校验及原有兼容配置 |
| `statusPort` | 可选状态端口，未指定时沿用历史端点端口，否则默认 19204 |
| `navigationPort` | 可选导航端口，默认 19206 |
| `timeoutMs` | 可选整帧超时，100–10000 ms；默认沿用原端点，否则 1000 ms |

站点导航使用 API `3051`，请求体为 `{"id":"AP0"}`，16 字节 v1 头和 UTF-8 数据区，正常响应 API `13051`。请求序号、响应编号、长度、保留区和显式整数 `ret_code` 均须有效。仅 `ret_code=0` 表示设备确认接收；状态查询的“缺省返回码兼容”不应用于导航。通用错误 API `60000` 按失败处理。

V4 将四项功能保存为独立协议，不再把导航命令与整车状态放在一份定义中：

| 功能号 | 独立协议 | 请求 / 响应 |
| --- | --- | --- |
| 3051 | 导航 | 请求 `nav_station` 映射原生 `/id`；响应只有 `ret_code/err_msg` |
| 1020 | 导航状态查询 | `nav_*` 状态字段及本次查询的 `ret_code/err_msg` |
| 1004 | 定位查询 | `loc_*` 定位字段及本次查询的 `ret_code/err_msg` |
| 1005 | 速度查询 | `speed_*` 速度字段及本次查询的 `ret_code/err_msg` |

查询协议还各有一个内部原始报文字段供监控诊断使用，不作为新任务节点的业务输出。上述前缀是 WCS 点位别名，原生 JSON 字段由地址映射确定。新建仙工应用自动创建四份独立协议；V30 为现有应用生成独立版本并迁移程序，旧只读应用保持导航禁用。`/agv/navigation/enable` 仅启用独立 3051，不再复制组合状态协议。V1–V3 定义、历史运行快照及 `nav_send_success` 历史结果仅保留供追溯/迁移兼容。普通点位写接口继续拒绝 AGV 运动写入。

接口定义参考[仙工官方历史 TCP API 手册](https://github.com/seer-robotics/Robokit_TCP_API_py/blob/master/robotkit-netprotocol-l-1.2.1.pdf)及[官方 Java SDK 端口路由](https://github.com/seer-robotics/SeerSdk4j/blob/master/src/main/java/com/seer/sdk/rbk/RbkClient.java)，并按 `seer-agv-operator` 技能区分设备接收与到站完成。模拟器通过不等于实车运动验收。

## 管理接口

全部 `POST application/json`，使用管理端 Bearer JWT。`/agv/navigation/state`、`/enable` 请求为 `{"appId":23}`；AppID 必须取本平台实际分配值。

`/agv/navigation/send` 请求示例：

```json
{"appId":23,"revisionId":18,"configurationEpoch":4,"requestId":"unique-command-001","stationName":"AP0"}
```

版本和配置代次取 `/agv/navigation/state` 的当前返回，不使用示例固定值。成功响应信封的 `data.sent` 为是否收到成功应答，`data.status` 的含义如下：

| 状态 | sent | 含义 |
| --- | --- | --- |
| `accepted` | true | 设备确认接收，不代表到站 |
| `rejected` | false | 设备明确拒绝，附返回码和说明 |
| `failed` | false | 导航连接未建立，未发送指令 |
| `unknown` | false | 写入后超时或应答无效，可能已被执行，不可据此重发 |
| `sending` | false | 已持久登记，尚无持久回执；重启后仍须核对 |

同一应用的相同请求编号始终返回原结果，不再次发送；相同编号配不同站点或版本会被拒绝。`/agv/navigation/acknowledge` 请求为 `{"appId":23,"requestId":"unique-command-001"}`，仅解除人工核对锁定，不修改原下发结果，不声称导航已到达目标。

任务编排中，旧导航锁或车辆忙碌在发送前拒绝新的节点时，只释放新运行的应用占用；旧导航锁仍需核对后解除。内部 `send(Command, Runnable)` 回调在全部发送前检查通过、准备持久登记时触发，使执行器区分“尚未进入下发”和“结果可能不确定”。已进入登记/发送阶段的通信异常不会因此放开占用。对应回归测试包含旧锁拦截不残留新占用、车辆忙碌不新增指令、解除旧锁后重启程序成功，以及实际收到 3051 但回执丢失时保持占用且不重发。

若浏览器请求中断，窗口保留原请求编号和站点；「重试本次导航请求」仍是显式导航请求，后台已登记的指令不会重发。「刷新下发结果」只查询记录，不发送导航。

V27 新增 `wcs_agv_navigation_command`，发送前提交记录，回执单独保存，避免进程退出后自动重发。导航历史引用的应用和发布版本禁止删除；该表不作为瞬时缓存清空。现有数据库业务记录无需改写。

## 验证入口

新增任务编排验证：[到站跟踪器](../backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java)、[操作输出合同](../backend/src/main/java/com/cayleywcs/program/ProgramProtocolSchema.java)、[跟踪器测试](../backend/src/test/java/com/cayleywcs/agv/SeerNavigationTrackerTest.java)、[V28→V29 保留测试](../backend/src/test/java/com/cayleywcs/agv/NavigationResponseMigrationTest.java)。部署后的真实 TCP 模拟器与 HTTP 验收入口分别为 [seer_navigation_simulator.mjs](../scripts/seer_navigation_simulator.mjs) 和 [seer_navigation_acceptance.py](../scripts/seer_navigation_acceptance.py)。

- `backend/src/test/java/com/cayleywcs/agv/SeerNavigationTest.java`：真实 TCP，UTF-8、分片、异常应答、拒绝、超时及不重发。
- `backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java`：完整 HTTP + 数据库 + 双端口模拟器，IP、版本升级、权限、请求去重、状态核对和删除保护。
- `scripts/postgres_migration_rehearsal.py`：支持 V26 → V27，只在数据库副本升级并比较全部原有业务数据。

真实车辆验证限于只读状态查询；本任务不发送实车导航。部署备份、现场 IP 和原始响应保留在仓库外。

2026-11-12 已部署至现有 WCS Docker：相关测试 60 项、PostgreSQL 副本 HTTP 联调 3 项、升级保留检查 17 项、部署检查 46 项均通过；连续 121 秒共 348 次生产只读接口检查通过。浏览器确认了 IP 字段与导航入口。详见[验收证据](operations/2026-11-12-agv-navigation-evidence.json)及[工作记录](../.logs/2026-11-12-agv-navigation.md)。

## 任务编排中的到站闭环（2026-11-13）

核实来源为仙工官方公开仓库的 [Robokit TCP API 1.2.1 手册](https://github.com/seer-robotics/Robokit_TCP_API_py/blob/master/robotkit-netprotocol-l-1.2.1.pdf)：3051/13051 见印刷页 67，1020/11020 见页 31–32，1050/11050 见页 36。该公开 PDF 为 2017 年历史版本。2026-11-13 检查[官方帮助中心](https://cn.seer-group.com/help-center)的当前 API 文档入口，其飞书页面要求登录，未能核验当前固件的完整字段或 `task_id` 回显合同；这里不将历史手册称为最新固件规范。

3051 受理回执定义的是 `ret_code` 和 `err_msg`，不是所有车辆状态。1020 的 `task_status` 为 0 无任务、1 等待、2 执行、3 暂停、4 完成、5 失败、6 取消；固定路径导航的 `task_type=3`。1050 的 fatals/errors/warnings 是对象数组，**数字键是故障码，值是时间戳**，不能将时间戳当错误码。

编排操作分开定义：

| 操作 | 输出 |
|---|---|
| 1020 导航状态查询 | nav_task_status 等导航状态字段 |
| 1004 定位查询 | loc_x、loc_current_station 等定位字段 |
| 1005 速度查询 | speed_vx、speed_is_stop 等速度字段 |
| 3051 导航并等待到站：下发回执 | ret_code、err_msg，来源为实际 13051 JSON |
| 3051 导航并等待到站：WCS 到站结果 | arrived、task_status、target_id、current_station、is_stop；这些是 WCS 综合结果，不冒充 13051 原始字段 |

运行顺序：

1. 获取导航前基线，确认状态一致且没有 errors/fatals；登记请求并只发送一次 3051。原始回执保存到 V29 的 `response_payload`，旧记录不补造。
2. 受理成功进入 `waiting_navigation`；保持当前节点与应用占用，后续节点不执行。通过同一状态连接顺序查询 **1020 → 1004 → 1005 → 1050 → 1020**，前后 task_status/target_id/task_type 不同则重新采样，避免把切换过程拼成成功。
3. 本次关联可观察匹配目标或 unfinished_path 末站为本次目标、且 type=3 的 1/2/3；target_id 可以是途经点。最终目标未改变的途经点变化继续等待。也可观察到与导航前目标不同的本次目标终态。旧的同目标 status=4 不算新导航完成；只有显式设置 navigationTimeoutMs 且该到站等待上限耗尽时，未关联返回 `AGV_NAV_UNCONFIRMED`；默认 0 持续等待到位或设备报错，不复用下发 timeoutMs 的 60 秒预算。未验证 task_id 的旧协议无法证明“同站点立即成功且中间状态完全未被观察到”，此情况保守保留占用，禁止自动重发。
4. 到站要求：本次关联成立、1020 status=4 且目标匹配；1004 current_station 匹配且 confidence 在 (0,1]；1005 is_stop=true 且 |vx|/|vy|/|w| 均 ≤0.001；1050 无 errors/fatals。上述条件须在连续采样中保持至少 200ms，随后完成节点、映射输出、释放占用。200ms/速度阈值是本工程的停稳确认策略，不是官方保证。
5. status=1/2/3、停障或仅有 is_stop=true 均继续等待。运行中的暂停指令是编排暂停：当前导航继续完成交接，随后阻止下一节点；不伪装成车辆急停。
6. status=5 或运行中新出现的 errors/fatals 返回 1050 原生码，`error_source=application`；多条码保存在 `protocolFailure` 证据中。无原生码时返回 `AGV_NAV_FAILED`；取消返回 `AGV_NAV_CANCELLED`，均标记为 engine，不能把状态值 5/6 当作应用错误码。查询拒绝保留该查询返回的原生 ret_code。警告不会单独判定失败。
   对于已关联本次、前后采样一致、状态为 5/6 且速度为零/停稳的终态，再次读取确认空闲后自动解除本次导航锁并释放应用占用。失败记录和原生错误码保留；修正站点、排除故障后可手动重新运行，无须再人工解除已明确失败的占用，不自动重发。运行中出现告警但导航未进入终态、仍在运动或核对通信失败时，不能据此解锁。
7. 超时、目标被外部改变、连接被替换或通信不确定时，任务失败并保留占用及证据，不自动补发动作。用户手动重新运行导航节点时，先核对该应用的旧运行与旧导航：旧运行必须已结束（failed/cancelled/interrupted）；最新导航须创建于旧运行期间且配置代次一致，不得存在其他未确认导航。两次相隔至少 200ms 的新鲜 1020/1004/1005/1050 采样须来自同一连接、状态一致、定位有效并停稳；状态 0 允许空目标/原目标，状态 4 须原目标且实际处于原站点，状态 5/6 须原目标或空目标。符合后确认旧导航、释放旧占用，再执行新运行；旧失败结果不改成成功。`applicationReconciled` 事件保留旧运行、请求与反馈证据。
   正在执行/排队/暂停、未停稳、失联、配置不符、反馈不一致或其他未知记录不会自动释放，返回 `APPLICATION_RECONCILIATION_REQUIRED` 和具体核对原因；原人工核对入口继续保留。连接恢复本身不会启动新运行或重发旧指令。

   2026-11-15 起连接监控的手动导航入口也使用同一核对器，在新的明确发送请求内核对并解除历史失败程序占用，再处理本次指令。两次采样还要求无 errors/fatals。旧运行保留失败结果，追加 `manualNavigationReconciled` 事件；手动响应另附 `reconciliation` 信息，原生 3051 响应不混入核对状态。活动任务或无法确认的记录继续阻断，不后台重放。详见 [手动入口部署记录](deployments/2026-11-15-manual-navigation-reconcile.md)。

通信采样失败仍返回 `protocol: 4222`，消息同时给出 API 和原因，例如 `导航到站状态采样（API 1020：状态响应超时）`；`protocolFailure.detail.evidence` 保存 `api`、`sequence`、`reason`、`causeType`。`reason` 区分 `TIMEOUT`、`CONNECTION_FAILED`、`CONNECTION_CLOSED`、`INVALID_RESPONSE`；1050 告警内容校验失败使用 `INVALID_ALARM`。这些是 WCS 传输/解析诊断，不能当作车辆原生错误码；查询原生 `ret_code` 非零仍按 application 错误处理。诊断不写入现场地址或原始报文。

连接监控中的 `RUNNING` 需要成功读取并校验该应用监控协议的新鲜反馈，TCP 握手成功本身不表示状态恢复。自动重连的状态查询继续失败会累加重试次数，达到现有上限后进入 `FAILED`，期望连接仍为 open 时按原冷却策略再次尝试。看门狗与导航采样共用应用互斥，不能在采样持锁期间关闭/重建连接。监控恢复只恢复只读采集，不重放导航，也不自动恢复已经失败的程序。

独立 `/agv/navigation/send` 和连接监控导航窗口仍是下发接口，其 accepted 仅表示受理；本节完整等待行为属于任务编排 3051 节点。任务节点的 `outputs` 只映射原生响应，`completionOutputs` 单独映射 WCS 到站信息。V30 自动保留并迁移旧导航、整车读取、嵌套节点及参数映射；旧整车读取转换为包含三个独立查询的 BLOCK，汇总结果保持旧节点 ID 的访问方式。不会重放历史运行或自动解除历史导航锁。

2026-11-13 当前 Docker 更新见 [V30 独立协议部署记录](deployments/2026-11-13-seer-functions.md)，先前到站闭环模拟验收见 [V29 部署记录](deployments/2026-11-13-seer-arrival.md)。没有在现场车辆上发送运动指令。

## 途经点与等待预算修正（2026-11-13）

现场 AP12 运行在 60.107 秒失败时，反馈仍为 task_status=2、task_type=3、is_stop=false；target_id=LM22，unfinished_path=["LM22","AP12"]。旧代码未关联途中状态，并共用 60 秒预算。本次按实际路径末站关联，不把途经点视作改目标；连续采样也核对路径字段一致。到站成功仍要求最终目标/当前站点均为 AP12、status=4、无故障及连续停稳，路径中包含 AP12 不会直接完成。

`navigationTimeoutMs` 单独控制到站等待（0～86400000ms，默认 0 持续等待），`timeoutMs` 保留应用/下发或普通协议预算。接受指令后出现的新设备故障立即返回原生错误码；已关联的途经状态失败/取消也保留原生错误及原确认释放流程。已失败的运行保留历史，不自动重发。按用户要求，本次不运行测试，只编译部署并重启 Docker。
