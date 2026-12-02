# 礁盘RM应用对接

任务：TASK-20261117-3E6FB8D4。日期：2026-11-17。

## 入口与协议

“应用管理”新建下位AGV应用，适配器选择“礁盘RM”。填写RM平台IPv4、HTTP端口（默认20041）、TCP端口（默认20042）、client_id、client_secret及目标机器人ID。HTTP/TCP共用`rm_ip`，配置键为`rm_ip/rm_http_scheme/rm_http_port/rm_tcp_port`，不使用Docker容器名或网络别名。RM中先建立外部应用，并对目标机器人授予read/navigate/lift权限。现场地址和凭据仅存私有运行配置，不放入源码。

目标机器人ID是RM机器人卡片上的数据库编号，决定本WCS应用采集和控制哪台设备，与AP0等站点名称不同。平台连接只依赖认证及心跳；机器人未连接、设备编号不存在或未获机器人权限时，单独显示设备状态/错误，平台保持连接。令牌失效、平台TCP中断才触发平台重连。

创建后生成三个独立协议：采集、导航、顶升。采集默认启用，仍通过现有“采集配置”勾选点位和维护看板。协议目录包含53个采集字段，覆盖定位、速度、导航、顶升、实际作业和故障反馈；未知值保留质量信息。

导航输入station直接填AP0或参数表达式；顶升输入height使用原生值0～0.06。设备受理不等于节点完成，RM等待导航到站停稳或顶升到位后返回。厂商错误以原数字码、source=application传回JS节点，返回值沿用task/system参数映射。超时不自动重发。

动作结果按所选RM协议的响应点位投影后再执行严格校验。`create_on`等厂商附加元数据留在RM操作的`acknowledgement`审计字段，不作为任务参数；WCS兼容历史RM响应中携带的这些元数据。声明字段的缺失和错误类型仍会报4225，厂商拒绝码不会变成成功。

WCS采集通过RM的TCP `status`读取缓存，RM按自己的采集配置查询机器人；AGV离线不再反复建立平台会话。离线时标记点位质量不可用、作业状态未知、故障状态未知，不合成成功回包或把上次位置显示成实时值。

同一机器人动作由RM互斥。程序停止只结束WCS等待，不暗中取消设备动作；后续动作由RM检查上一动作状态。WCS释放已结束RM调用的应用占用，仍运行的调用不得被抢占；原直连仙工应用也按当前物理空闲核对历史锁，不再要求当前位置等于旧目标；原数据、协议绑定和历史失败结果保留。

## 实现文件

- [RobotManagerAdapter](../backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)、[Provider](../backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapterProvider.java)：HTTP获取可撤销无TTL令牌，TCP主会话负责生命周期，辅助连接等待动作。
- [RmProtocolCatalog](../backend/src/main/java/com/cayleywcs/adapter/rm/RmProtocolCatalog.java)、[RmProtocolService](../backend/src/main/java/com/cayleywcs/adapter/rm/RmProtocolService.java)：独立协议及参数/返回点位，配置更新沿用当前协议，不修改已有节点输入和映射。
- [ProgramProtocolExecutor](../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)、[ProgramApplicationLease](../backend/src/main/java/com/cayleywcs/program/ProgramApplicationLease.java)：等待、错误传播及调用占用。
- [ApplicationView](../frontend/src/views/ApplicationView.vue)、[TaskView](../frontend/src/views/TaskView.vue)：连接配置、应用/协议选择与站点输入。
- [RobotManagerContractIntegrationTest](../backend/src/test/java/com/cayleywcs/adapter/RobotManagerContractIntegrationTest.java)：三个合同、采集锚点、旧节点身份、高度边界及历史占用5项数据库集成测试。

## 本次部署与验证

新建应用名“礁盘AGV RM”（当前AppID42），指向RM内的真实机器人359；原直连仙工应用23及其他设备配置保持。RM与WCS通过RM所在主机的IP及发布端口互通，两套Compose网络独立；RM部署私有环境文件的`RM_BIND_IP`控制服务绑定的主机IPv4。WCS现有数据卷、端口、8GiB/4CPU及JVM配置保留，Flyway仍为V35。

148项相关WCS测试在独立PostgreSQL/Redis环境通过；导航→顶升程序经RM及真实TCP模拟器完成，另5项失败/停止/重新运行验证通过。测试程序和记录已清理，原有8个程序保留。后台浏览器检查新适配器、三个协议及AP0直接输入。实车只尝试读状态连接，未成功，因此没有向实车发送导航/顶升。

部署稳定字段、数据卷与运行设置检查见[部署回执](deployments/2026-11-17-rm-adapter-receipt.json)，最后一轮隔离测试容器清理见[清理回执](deployments/2026-11-17-robot-manager-test-cleanup.json)。

RM完整工程、接口及验证脚本见相邻独立项目 `cayley_robot_manager/README.md`、`docs/api.md`、`docs/verification-2026-11-17.md`。
