# 共享网关应用

同一 DR164 网关只维护一个 `sensor_gateway` 应用、一个 TCP 协议和一条 Modbus TCP→RTU 连接。WCS 使用 FC03 读取零基寄存器，一个请求结束后留 120 ms 再发下一帧。采集方式为 `POLL`，周期默认和下限均为 2000 ms。端点地址、端口和超时由设备端点维护，现场单帧超时为 3000 ms。

| 逻辑点位 | 本轮指标 | 总线读取 |
|---|---|---|
| `vibration` | XYZ 振动速度、芯片温度、XYZ 位移、XYZ 频率，共 10 项 | Unit 1，`0x003A×13`，跳过 r3–r5 |
| `noise` | 三次成功读取的声级中位数 | Unit 2，`0x0000×1`，原始值除以 10 |
| `infrared_temperature` | r1 目标温度，r0 环境温度作为诊断 | Unit 3，`0x0000×2`，有符号值除以 10 |

每个点位为 `OBJECT`：`cycleId`、`startedAt`、`finishedAt`、`receivedAt`、`sourceSampleAt`、`quality`、`values` 和 `measurements`。三个点位的批次 ID 一致；各指标独立记录原始寄存器值、单位、质量和接收时间。`values` 只提供本轮质量为 GOOD 的数值，失败/未知/预热指标为 null。`sourceSampleAt` 为 null，设备未提供统一采样时钟，因此同轮结果不表示硬件同步采样。

初次轮询覆盖启用的通道，再重试失败帧，最多 2 次。完整帧迟到时按事务号丢弃。断开或收到无法继续解析的帧时，重新连接前退避 3–5 秒。全组无应答的轮次连续达到 3 次才标记通信中断。部分通道失败时保留其他通道读数，失败值为 null。

振动档案优先整帧读取。此前现场 10 次整帧均超时，手册寄存器表也跨过了 `0x003D–0x003F`。确认其余启用通道能应答或只启用了振动通道，且整帧累计三次失败时，本次连接配置使用手册定义的 `0x003A×3`、`0x0040×1`、`0x0041×3`、`0x0044×3`。同一轮分段振动失败达到三次后，延后的块在下一轮优先读取。

实时看板和状态设置在各通道应答后即可刷新。有效期取三倍轮询周期与两倍轮询周期加单个从站重试预算及正常帧间隔中的较大值，两倍周期涵盖两轮之间的采集间隔和调度等待。已知的超时和协议错误保留原质量。任务和 SSE 使用完成轮次，管理端实时观测可能来自相邻两轮。

## 设备手册

- 《USR-DR164/DR162 使用说明书》V1.0.1 第 3.2.5 节说明 Modbus TCP 与 RTU 协议转换。
- 《WTVB01-485 新版说明书》寄存器地址表和振动数据读取示例分别列出速度、芯片温度、位移和频率的读段。
- 《RS-ZS-N01-BK 工业噪声变送器使用说明书》V1.1 第 4.3–4.4 节定义零基 `0x0000` 和换算比例。
- 《RS-WD-HW-N01-2 非接触式红外测温传感器用户手册》V1.2 第 1.2 节要求预热至少 40 分钟。第 4.3 节列出型号相关的 `0x0000` 或 `0x0001`。现场 r0/r1 含义依据实施侧寄存器表。供电时间待确认时，看板仍展示观测温度和接收时间，并标记质量。

## 保留和兼容

[V35](../backend/src/main/java/db/migration/V35__shared_sensor_gateway.java) 与 [创建器](../backend/src/main/java/com/cayleywcs/telemetry/SharedGatewayProvisioner.java) 保留原网关 ID、端点引用、量程、红外寄存器及供电记录，历史测量/最新值表继续使用原网关 ID 和原来的 12 个指标键。旧应用、点位 ID、协议快照、密钥、采集设置、任务文件及参数不删除。

旧三个应用通过 `merged_into_app_id` 关联新网关，在应用管理、连接监控和新建节点选择中隐藏，旧任务节点仍保留原应用/协议/输入/输出映射。运行旧只读节点时，执行器在新网关上读取同轮结果，再投影成原标量字段；占用锁也归到同一新网关。需要先启动共享网关采集。旧节点在程序树选中后仍可维护。已有用户看板勾选额外生成对应三个分组的展示设置，原设置保留。

## WMS 实时读取（SSE）

上位应用用应用令牌订阅 `POST /open/sensor/stream`（`text/event-stream`）。WCS 每轮采集完成后推送一条全量快照。字段与帧格式见 [README](../README.md#传感器-sse-推送与现场档案2026-11-30)。

- 不提供拉取接口：每帧是全量快照，丢帧由下一帧覆盖，不做补发与断点续传。
- 授权：按应用级绑定判定，可见网关为「自身或已授权应用」作为网关应用、归属车辆或旧传感器应用；连接建立时固化，改授权需重连。只读遥测没有点位合同，故不钉合同；指挥与下发仍走合同钉扎。
- 实现与回归：[SensorStreamController](../backend/src/main/java/com/cayleywcs/openapi/SensorStreamController.java)、[SensorStreamBroadcaster](../backend/src/main/java/com/cayleywcs/telemetry/stream/SensorStreamBroadcaster.java)、[SensorStreamIntegrationTest](../backend/src/test/java/com/cayleywcs/openapi/SensorStreamIntegrationTest.java)。

## 实现与验证入口

- [点位及组装](../backend/src/main/java/com/cayleywcs/telemetry/profile/SharedGatewayPoints.java)、[适配器](../backend/src/main/java/com/cayleywcs/adapter/sensor/SensorGatewayAdapter.java)、[共享总线](../backend/src/main/java/com/cayleywcs/telemetry/polling/SensorPollingService.java)。统一 `collect` 返回每个逻辑点位的质量和接收时间。
- [指标展示组件](../frontend/src/components/StructuredSensorValue.vue) 在状态设置和看板共同使用，振动完整展示 10 项，通信状态与测量质量分开。
- [迁移保留验证](../backend/src/test/java/com/cayleywcs/agv/SharedGatewayMigrationTest.java)、[结构和质量验证](../backend/src/test/java/com/cayleywcs/agv/SharedGatewayPointsTest.java)、[真实 TCP 和旧/新程序验证](../backend/src/test/java/com/cayleywcs/agv/UnifiedCollectionIntegrationTest.java)。
- [隔离容器验证](../scripts/test_shared_gateway.ps1)、[保留资源的前后端部署](../scripts/deploy_shared_gateway.ps1)。测试容器带本任务标签，执行完成后删除，不使用生产数据库做模拟器测试。

现场接线仍须确认实际三个从站地址、同一串口波特率/校验位和红外寄存器版本。端点未配置时界面显示“待配置采集端点”，不生成模拟测量值。手册依据见 [预核对](plans/2026-11-16-shared-gateway-manual-feasibility.md)。
