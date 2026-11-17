# 通信恢复后手动重跑自动核对历史占用

任务 `TASK-20261113-6F9F8B7B` 的恢复后续。用户确认重启后连接恢复，但重新运行被旧 4222 运行占用阻止，要求失败后无需反复人工解除占用。

## 现场恢复

新鲜 1020/1004/1005/1050/1020 查询一致：车辆在 AP0，task_status=0、目标为空、定位有效、速度为零、is_stop=true，无 errors/fatals。已通过现有 API 解除指定 AP0 导航锁和旧运行 `3a99ae70-2249-4c66-b230-293ce0a5155c` 的占用；旧运行仍为 failed/protocol/4222，未发送任何实车动作。

这里只确认重启后的通信和空闲恢复，不能从重启后状态 0 反推原导航成功，也不能认定首次失联根因已经解决。

## 新行为

- 确定失败/取消且停稳：继续按既有逻辑立即释放。
- 通信中断等未知结果：失败当时无法确认车辆状态，暂存待核对占用。
- 用户手动重跑导航：在同一应用执行锁内核对旧运行已结束、原导航记录属于其运行时间范围、配置代次未变且没有其他未确认导航；读取两次新鲜、同连接、相隔至少 200ms 的导航/定位/速度/告警反馈。
- 无任务或原导航已处于一致终态，定位有效且连续停稳：通过原确认入口再读空闲状态，释放旧导航锁和旧占用，继续本次用户新运行。原状态/错误码保持原样，新增 `applicationReconciled` 事件记录旧运行、请求和现场反馈。
- 状态 1/2/3（排队/执行/暂停）、未停稳、失联、配置变化或记录不符：不释放、不发送；错误给出实际核对原因。不存在后台自动重试或恢复连接即重发。

实现：[ProgramProtocolExecutor](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)、[SeerNavigationTracker](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java)、[ProgramServiceImpl](../../backend/src/main/java/com/cayleywcs/program/impl/ProgramServiceImpl.java)。不改数据库结构或前端。

## 验证和部署

42 项 Java 测试通过，无失败/错误/跳过：导航 HTTP/真实 TCP 21 项、导航跟踪 6 项、程序运行 15 项。新增验证包括：断线失败→状态恢复但不自动发送→用户手动重跑→自动核对旧锁并完成新导航；设备仍执行（即使速度为零）不能释放；原导航配置不匹配不能释放；失败历史及证据保留。

21 项隔离 Docker 验收全部通过，包括手动重跑自动核对、仍执行时拒绝释放、失联诊断及此前到站/暂停恢复/原生故障场景。当前后端于 **2026-11-13 18:02:12（Asia/Tokyo）**更新并重启，镜像 `cayley_wcs-backend:navigation-reconcile-20261113`。健康接口和前端代理正常；AGV 为 RUNNING、retryCount=0，连续取得新鲜状态；应用占用数为 0，导航下发锁为 false。

原程序、参数、设备配置、导航与运行历史完整保留，数据库仍为 V30，前端/PostgreSQL/Redis 未重建。沿用原环境、挂载、端口和资源配置；没有全量备份、数据库迁移、JVM 排查或实车运动操作。原始报文/配置留在仓库外，结果见 [脱敏证据](2026-11-13-navigation-reconcile-evidence.json)。实车连续导航仍由用户手动验证，不将当前恢复视为首次全客户端失联原因已经确定。
