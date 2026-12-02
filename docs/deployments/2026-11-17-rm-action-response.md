# RM导航到位后4225返回值错误

任务：TASK-20261117-08E5B777。日期：2026-11-17，Asia/Tokyo。

## 现场证据与原因

- WCS“往返测试”运行`543a1b2a-bb75-4df6-8995-f7aff390314b`，17:59:55.789开始，18:00:45.389失败，engine:4225，`payload.create_on: 未定义或禁止访问的点位`。
- 对应RM动作5611在17:59:55.951开始，18:00:45.285记录SUCCEEDED、code=0；arrived=true、task_status=4、current_station=AP0、is_stop=true。
- RM结果包含`create_on`。原逻辑把完整厂商ACK直接与到位字段合并，WCS随后按协议严格校验，104毫秒后因该未声明字段拒绝结果。到位反馈已完成，失败发生在返回映射阶段。

## 修改

RM在接收ACK后立即保存完整`acknowledgement`，业务结果仅保留返回码/消息及导航、顶升完成字段。WCS在RM适配器边界按独立协议的响应字段投影，顶升height映射为actual_height；既兼容旧RM返回，也不影响必填、类型和错误码校验。全局点位校验器没有放宽。

原失败运行和RM成功动作记录保留，不重算历史状态，不重发实车导航。没有修改既有程序、输入参数或输出映射。

## 验证

WCS真实HTTP/TCP适配器测试10项、RM原始回执边界测试3项通过；包含导航/顶升额外字段、旧值隔离、必填/类型错误继续拒绝。

独立SEER模拟器端到端10项通过：通过真实3051/6073帧返回`create_on`及嵌套厂商元数据；导航、顶升均等待到位后返回精确定义字段；原始ACK单独留存；重复request_id复用结果且设备帧数不增；40020拒绝码及application来源保持。测试目标为专用临时机器人，未调用真实AGV动作。

两个后端已更新，前端未改动。RM的配置与原动作历史摘要保持、数据库/Redis容器保留；WCS20类配置稳定字段、数据卷及资源/JVM设置保持，未做数据库结构迁移。部署后WCS平台RUNNING、RM机器人状态CONNECTED；8个程序、35次运行及本次原失败记录保留，应用占用0，原导航记录327条不变。

模拟器、临时机器人/应用及其操作、历史采样和会话已清理。原RM动作5611仍为SUCCEEDED，历史result中的原始`create_on`保留；历史记录不自动改写或重跑。

部署保留检查见[回执](2026-11-17-rm-action-response-receipt.json)。RM测试入口为`cayley_robot_manager/scripts/ack_metadata_regression.py`，本机执行日志为`.logs/2026-11-17-ack-metadata-regression.log`。

源码：[WCS字段投影](../../backend/src/main/java/com/cayleywcs/adapter/rm/RmProtocolCatalog.java)、[实际TCP回归](../../backend/src/test/java/com/cayleywcs/adapter/RobotManagerPlatformConnectionTest.java)。
