# 导航状态采样 4222 与连接恢复修复

任务 `TASK-20261113-6F9F8B7B`。本次只处理状态采样、连接恢复和诊断；不重新调查已解决的 JVM 问题，不做数据库迁移或全量备份，不发送现场运动指令。

## 现场证据与判断边界

2026-11-13 17:15（Asia/Tokyo）用户运行 AP12 → AP0：第一段约 39 秒完成，返回 AP0 段开始约 9 秒后失败，错误为 `protocol: 4222`、导航到站状态采样。原记录缺少底层原因，不能从这一行判定是响应超时、连接关闭还是格式问题。

失败后旧后端反复记录 `RUNNING → DISCONNECTED → RECONNECTING → RUNNING`，每次均为 reconnect attempt 1。Windows 绕过 WCS 向原状态端口分别发起 1004、1020 合法只读报文，TCP 建连成功，但两次均在 3 秒内没有响应。该现象证明失联期间问题发生在解析前；它尚不能排除 WCS 原查询行为触发车端异常，也不能单独确定是设备服务、连接数量、网络或其他控制端的问题。

## 已修复的软件问题

1. 首次连接和重连原先仅凭 TCP 握手成功就进入 RUNNING 并重置重试计数，导致状态服务不回包时反复显示假恢复。现在取得并校验监控反馈后才恢复 RUNNING/清零重试；失败计数保留，现有上限与冷却策略继续生效。
2. 看门狗原先未参加协议操作的应用互斥，存在采样期间关闭连接的竞争。现在看门狗与轮询、协议操作串行访问同一应用。
3. 适配器原先只抛通用 4222，丢失请求 API 和传输原因。现在错误消息标注 API/原因，运行的 `protocolFailure` 事件保留 API、序号、原因分类、异常类型；原生应用错误码保持不变。

实现：[ConnectionManager](../../backend/src/main/java/com/cayleywcs/connection/ConnectionManager.java)、[SeerQuerySession](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerQuerySession.java)、[SeerTcpAdapter](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)、[ProtocolException](../../backend/src/main/java/com/cayleywcs/adapter/ProtocolException.java)、[ProgramProtocolExecutor](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)。

通信恢复不自动重发导航；已受理但终态未知的失败运行继续保留待核对占用。不能把“WCS 查询失败”当作“车辆已停止并取消导航”。已明确失败且确认停稳时自动释放、用户手动重新运行的既有规则保持不变。

## 验证

相关 Java 测试 51 项通过，无失败/错误/跳过：导航 HTTP/TCP 18 项、只读传输 19 项、自愈 8 项、连接管理 6 项。新增场景包括第一段完成后第二段状态不回包、4222/API 1020/TIMEOUT 证据、不重发、TCP 能连接而状态读取失败时重试耗尽及恢复、看门狗不得中断独占操作。

入口：[AgvNavigationIntegrationTest](../../backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java)、[SelfHealingTest](../../backend/src/test/java/com/cayleywcs/connection/SelfHealingTest.java)、[Docker 验收](../../scripts/seer_navigation_acceptance.py)、[SRC 模拟器](../../scripts/seer_navigation_simulator.mjs)。隔离 Docker 的 19 项 HTTP/JS/真实 TCP 检查全部通过，包括模拟状态接口不回包、精确 API/TIMEOUT 证据、重连失败计数递增、反馈恢复后重新进入 RUNNING，且全程不补发导航。

测试调试中修正了模拟器控制字段遗漏，并把故障注入改为在下一次 1020 采样时开始，避免后台轮询抢先断开使程序只观察到“连接未就绪”。这属于确定性复现安排，不能推导所有通信中断都会在导航节点产生 4222；后台先发现失联时仍可返回连接未就绪，具体原因见连接日志。

## 正式部署及未解决部分

当前 Docker 后端已于 **2026-11-13 17:36:58（Asia/Tokyo）**更新重启，镜像 `cayley_wcs-backend:sampling-recovery-20261113`，健康接口及前端代理正常。只替换业务 JAR；原运行时、资源配置、环境变量、挂载、端口和数据库 V30 保持不变。程序、参数、协议、历史运行、导航记录及未知导航占用保留，前端/PostgreSQL/Redis 仍是原容器。原历史报警完整保留，停机前旧重连循环产生的新增通信报警未删除。

在停止 WCS 后端、关闭其全部设备会话后，Windows 独立发送 1004 和 1020 查询，TCP 建连仍成功，但两次均在 3 秒内未收到响应。新版启动后实际日志明确为 **API 1020：状态响应超时**；观察到 retry 1～5 → FAILED → 冷却后重新尝试，没有任何无反馈的 RUNNING 迁移。说明重连判定修复已在现场生效，但**现场状态通信尚未恢复，首次失联的根因尚未定位**。

用户随后确认：RoboShop/Packet Sender 同时也断开或读不到状态。进一步只读检查发现默认访问该地址的路由为 Mihomo 虚拟网卡；4 次 ping 均未收到回复。使用 Windows [IP_UNICAST_IF](https://learn.microsoft.com/en-us/windows/win32/winsock/ipproto-ip-socket-options) 为测试 socket 单独指定实体 WLAN（不修改系统路由），并绑定该网卡在同网段的地址后，1004/1020 两次查询都在 **TCP 建连阶段**超时；对应 WLAN 邻居状态为 **Unreachable**。

因此先前经虚拟网卡观察到的“TCP 接通”不能证明已连到车辆；当前直接阻碍是电脑与 AGV 的局域网可达性，不能把它定性为 4222 解析错误，也不能断言最初失联与客户端行为无关。下一步需在车端确认在线/Wi-Fi 状态以及当前 IP 是否仍与 WCS 配置一致。未改全机代理或网络配置。

本次 AP0 已受理而结果未知，保留其待核对锁及失败运行，未伪造到位、未重发或抢占车辆控制权。本次不能宣布实车连续导航已修复。

[脱敏验收证据](2026-11-13-sampling-recovery-evidence.json) 区分软件验证通过与现场通讯未恢复。隔离测试容器已停止，保留测试历史；原始诊断、连接配置和报文均留在仓库外的私有目录。

## 后续恢复与历史占用处理

同日用户反馈重启后重新连通。17:51 以后新鲜查询确认车辆在 AP0、task_status=0、目标为空、速度为零且无 errors/fatals；已解除指定旧 AP0 锁与失败运行占用，保留原 4222 结果。进一步补充“手动重跑时自动核对并释放已确认空闲的历史导航占用”，18:02:12 更新当前后端后 AGV 为 RUNNING、retryCount=0、无导航锁及应用占用。具体行为和验证见 [恢复后重跑记录](2026-11-13-navigation-reconcile.md)。首次失联的唯一根因仍未确定。
