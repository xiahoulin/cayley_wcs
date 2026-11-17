# 共享网关应用

同一 DR164 网关只维护一个 `sensor_gateway` 应用、一个 TCP 协议和一条物理 Modbus TCP→RTU 连接。应用采集方式为 `POLL`，周期默认 2000ms，最小 2000ms；串行读取同一轮的六个 FC03 块后原子发布三个业务响应点位。每个请求结束后至少间隔 250ms，不发送寄存器写入或设备参数配置指令。

| 逻辑点位 | 本轮指标 | 总线读取 |
|---|---|---|
| `vibration` | XYZ 振动速度、芯片温度、XYZ 位移、XYZ 频率，共 10 项 | Unit 80：0x3A×3、0x40×1、0x41×3、0x44×3 |
| `noise` | 声级 | Unit 1：0x0000×1 |
| `infrared_temperature` | 红外测量温度 | Unit 2：档案内 0x0000 或 0x0001×1 |

每个点位为 `OBJECT`：`cycleId`、`startedAt`、`finishedAt`、`receivedAt`、`sourceSampleAt`、`quality`、`values` 和 `measurements`。三个点位的批次 ID 一致；各指标独立记录原始寄存器值、单位、质量和接收时间。`values` 只提供本轮质量为 GOOD 的数值，失败/未知/预热指标为 null。`sourceSampleAt` 为 null，设备未提供统一采样时钟，因此同轮结果不表示硬件同步采样。

失败请求会断开当前 TCP 代次并停止本轮剩余请求，剩余指标标记未知；下一轮从其他块开始，避免缺失从站长期饿死其他传感器。不会用历史有效值填充新一轮结果。红外保留可信供电记录和 40 分钟预热判断。

## 保留和兼容

[V35](../backend/src/main/java/db/migration/V35__shared_sensor_gateway.java) 与 [创建器](../backend/src/main/java/com/cayleywcs/telemetry/SharedGatewayProvisioner.java) 保留原网关 ID、端点引用、量程、红外寄存器及供电记录，历史测量/最新值表继续使用原网关 ID 和原来的 12 个指标键。旧应用、点位 ID、协议快照、密钥、采集设置、任务文件及参数不删除。

旧三个应用通过 `merged_into_app_id` 关联新网关，在应用管理、连接监控和新建节点选择中隐藏，旧任务节点仍保留原应用/协议/输入/输出映射。运行旧只读节点时，执行器在新网关上读取同轮结果，再投影成原标量字段；占用锁也归到同一新网关。需要先启动共享网关采集。旧节点在程序树选中后仍可维护。已有用户看板勾选额外生成对应三个分组的展示设置，原设置保留。

## 实现与验证入口

- [点位及组装](../backend/src/main/java/com/cayleywcs/telemetry/profile/SharedGatewayPoints.java)、[适配器](../backend/src/main/java/com/cayleywcs/adapter/sensor/SensorGatewayAdapter.java)、[共享总线](../backend/src/main/java/com/cayleywcs/telemetry/polling/SensorPollingService.java)。统一 `collect` 返回每个逻辑点位的质量和接收时间。
- [指标展示组件](../frontend/src/components/StructuredSensorValue.vue) 在状态设置和看板共同使用，振动完整展示 10 项，通信状态与测量质量分开。
- [迁移保留验证](../backend/src/test/java/com/cayleywcs/agv/SharedGatewayMigrationTest.java)、[结构和质量验证](../backend/src/test/java/com/cayleywcs/agv/SharedGatewayPointsTest.java)、[真实 TCP 和旧/新程序验证](../backend/src/test/java/com/cayleywcs/agv/UnifiedCollectionIntegrationTest.java)。
- [隔离容器验证](../scripts/test_shared_gateway.ps1)、[保留资源的前后端部署](../scripts/deploy_shared_gateway.ps1)。测试容器带本任务标签，执行完成后删除，不使用生产数据库做模拟器测试。

现场接线仍须确认实际三个从站地址、同一串口波特率/校验位和红外寄存器版本。端点未配置时界面显示“待配置采集端点”，不生成模拟测量值。手册依据见 [预核对](plans/2026-11-16-shared-gateway-manual-feasibility.md)。
