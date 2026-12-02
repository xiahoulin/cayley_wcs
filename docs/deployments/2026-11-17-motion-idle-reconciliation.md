# 跨运动协议的历史占用自动核对

任务：`TASK-20261117-E1840141`。

旧实现把“历史记录可以退休”与“回到历史目标”混在一起：直连留下CP18记录后，即使RM已带车到AP0/AP12并停稳，WCS仍要求当前位置匹配CP18。RM历史导航核对也复用了同一限制。

## 实现

- `ProtocolAdapter.executionIdle()` / `ExecutionIdleFeedback`统一声明当前物理空闲，不依赖功能号和历史目标。公共适配器通过真实状态/故障点位支持TCP、HTTP、MQTT、OPC UA、Modbus/S7及仿真；仙工和RM覆盖各自真实反馈。没有空闲反馈的适配器不猜测设备状态。
- `ConnectionManager.confirmExecutionIdle`核对两次递增来源时间戳的有效样本，间隔至少200ms，来源最多陈旧6秒。MQTT订阅重复读取同一缓存不能冒充第二次新采样。动态`create_on`等诊断字段不参与设备状态一致性比较。
- 仙工使用1020/1004/1005/1050和额外的1027只读机构反馈。当前完成目标须与当前位置一致，或明确无任务/失败/取消；定位、底盘速度、停稳、机构和故障均需有效。当前位置不必等于旧CP18。1027不新增为对外业务协议，原协议版本和点位配置不变。
- 程序入口、连接监控手动导航和显式核对共用该规则；普通运动协议也能自动核对已结束运行的历史租约及执行记录。当前运行、等待/运行/暂停、故障、陈旧/不完整反馈、其他在飞任务和配置身份变化继续拦截。
- WCS和RM对刚下发/刚超时的记录保留2秒受理观察期，避免用下发前的旧空闲状态过早释放。RM导航、顶升与写指令入口统一核对底盘及机构；原错误码、请求参数和失败结果保留，只退休旧占用，不重发旧动作。

源码入口：[反馈抽象](../../backend/src/main/java/com/cayleywcs/adapter/ExecutionIdleFeedback.java)、[连接核对](../../backend/src/main/java/com/cayleywcs/connection/ConnectionManager.java)、[历史导航](../../backend/src/main/java/com/cayleywcs/program/ProgramNavigationReconciler.java)、[任务协议执行](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)。

## 验证与部署

- WCS：76项定向测试全部通过，含29项真实SRC帧/HTTP程序集成、普通运动协议历史租约恢复、TCP/HTTP、真实MQTT订阅时间戳及RM平台/设备区分。
- RM：13项单测通过；部署后14项独立SEER TCP模拟器断言通过，覆盖旧CP18/旧高度跨入口退休、导航/顶升到位、当前运行与故障保护、不重放历史动作及夹具清理。模拟器只收到明确请求的三次动作，实车未收到测试动作。
- 测试使用独立PostgreSQL、Redis、MQTT三容器，测试完成全部删除，未建持久测试卷。测试期间原生产容器未更换。
- 部署前向正在循环的“往返测试”发停止请求，等RM当前动作结束、实车在AP12空闲后更新。WCS/RM后端新构件已部署，四个前后端容器均重启，健康检查和前端代理通过。程序保留停止状态供用户手动重新运行。
- WCS20张业务表稳定字段摘要一致，保留8个程序、39次运行、1720条事件、1条参数、327条导航历史。RM七类业务表（含可维护故障字典）摘要一致。两套PostgreSQL/Redis容器、卷、端口与资源配置保留；Flyway仍WCS V35 / RM V3。没有全库备份或数据库结构迁移。

## 实车旧CP18记录核对

更新后通过`/agv/navigation/reconcile`对应用23执行只读空闲核对。实车当前位置AP12，底盘和机构停稳；旧CP18请求`39ab4767f65f280d69eb73e8eb48c434`的`needsAcknowledgement`从`true`变为`false`。旧受理结果保留，没有发送导航/顶升或重放CP18。该入口只退休历史锁，不创建新任务。

最终只读检查再次确认车辆`CONNECTED / IDLE`、CP18无需核对、WCS当前程序和应用租约均为0、RM运行中动作为0；两套容器中的JAR摘要与已验证本地构件完全一致。业务计数不变、测试容器为0，见`.logs/2026-11-17-motion-idle-final-check.json`。

本机证据：`.logs/2026-11-17-motion-idle-tests.json`、`.logs/2026-11-17-motion-idle-test-cleanup.json`、`.logs/2026-11-17-motion-idle-deployment.json`、`.logs/2026-11-17-motion-idle-real-reconciliation.json`；RM对应`.logs/2026-11-17-motion-idle-{stop-handoff,deployment,regression}.json`。
