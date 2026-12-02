# RM平台连接与设备状态解耦

任务：TASK-20261117-69B3CC9D。日期：2026-11-17。

## 行为与配置

原实现把机器人采集放在平台建连和周期请求中，机器人关闭/超时会导致WCS反复连接RM。现在平台建连只执行HTTP令牌、TCP认证和ping；周期状态读取使用RM的`status`缓存接口，RM单独按配置执行设备采集。

连接监控和看板分别显示平台通信、目标机器人连接、作业和故障状态。设备离线时旧值不可用、故障反馈未知；设备恢复后自动显示新反馈。设备编号/授权错误单独显示，不打断有效的平台会话。平台真正断线或令牌失效时仍进入原来的重连流程。

连接参数为`rm_ip`、`rm_http_scheme`、`rm_http_port`、`rm_tcp_port`、client_id/client_secret及robot_id。IP仅接受IPv4；不依赖容器名。目标机器人ID在RM卡片显示，表示采集/控制对象，与站点名称不同。

RM私有部署配置的`RM_BIND_IP`用于向主机IP发布HTTP/TCP端口；两套Docker网络独立。保留现有设备、协议点位、任务输入/返回映射、参数、数据卷和资源分配。

## 验证结果

- 7项真实HTTP/TCP适配器回归通过：离线建连、恢复/再次离线、旧值失效、设备配置错误、平台断线、令牌撤销、离线动作、任务显式采集错误和纯IP参数。
- 5项RM数据库合同及9项当前协议维护测试通过，使用独立PostgreSQL/Redis；临时容器已清理。
- WCS/RM前端类型检查、Vite构建及后端打包通过。
- RM的7项真实HTTP/TCP接口验证通过：临时机器人关闭时平台认证和ping正常，缓存状态返回离线，导航/顶升返回`RM_DEVICE_OFFLINE`，设备越权查询被拒绝但平台会话保留。临时应用和机器人已删除，未发送设备动作。
- RM及WCS前后端Docker已更新，现有RM应用连接参数已迁移为主机IP；RM仅接入自己的Docker网络，不再与WCS共享网络别名。WCS最终后端镜像`rm-platform-ip-final-20261117`，前端镜像`rm-platform-ip-20261117`。
- 实际AGV通信失败时，WCS到RM连续16秒保持RUNNING、心跳推进、retryCount=0；最新部署后再次确认平台正常、机器人离线，68个可见点位均未标为有效。
- 隐藏后台浏览器确认连接监控和看板的分层状态、IP/HTTP/TCP/目标ID编辑项、旧主机名输入已移除、RM卡片显示ID359；没有使用桌面鼠标、键盘或窗口焦点。
- 配置表稳定字段、数据卷及资源/JVM设置保留，PostgreSQL/Redis容器未更换。原8个程序、34次运行、1527条事件、1条参数记录和327条原导航记录保留；活动程序及应用占用均为0。无数据库结构迁移。

真实AGV仍未返回状态，未进行实车导航或顶升；这不影响现在的平台连接。原直连仙工应用及其协议、任务保持原样。

部署保留检查见[回执](2026-11-17-rm-platform-receipt.json)，隔离测试容器清理见[回执](2026-11-17-rm-platform-test-cleanup.json)。后台验证后关闭本次标签页，测试机器人和测试应用均为0；最终RM保留1台真实机器人、7条指令及1个WCS应用。

![平台通信正常与机器人离线分别显示](rm-platform-connection-20261117.jpg)

源码：[适配器](../../backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)、[平台回归](../../backend/src/test/java/com/cayleywcs/adapter/RobotManagerPlatformConnectionTest.java)、[应用配置](../../frontend/src/views/ApplicationView.vue)、[看板](../../frontend/src/components/DashboardDeviceCard.vue)、[连接监控](../../frontend/src/views/ConnectionView.vue)。
