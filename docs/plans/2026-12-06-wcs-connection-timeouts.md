# WCS 设备连接超时盘点与统一设置

> 此文记录设计审查时的状态。后续实现、隔离回归及未签收项见[实施验收记录](2026-12-06-protocol-timeout-verification.md)。

2026-12-06，设计待审。按当前工作区源码盘点。未查询客户数据、未测试在线设备、未更改生产配置。本文与[异常等待和恢复方案](2026-12-04-agv-obstacle-recovery.md)配套。 跨服务所有权、停止顺序、物理证据以及放行条件见[全方案边界复审](2026-12-06-wcs-timeout-boundary-review.md)。

## 一、唯一默认值，以及唯一例外

在 WCS「协议管理」为每份**具体执行协议**设置「协议超时（毫秒）」。应用只维护地址、端口、认证及协议绑定。后台建连、手动连接测试、自动重连、采集和无编排直派用实际协议的值。新编排步骤默认继承，只有明确选择「单独设置」才覆盖本步骤。步骤覆盖不改变应用共享连接的默认值，不影响其他步骤。WMS 没有第二份待同步的配置。专用应用和通用协议两类 [Provider](../../backend/src/main/java/com/cayleywcs/adapter/ProtocolAdapterFactory.java) 均须经过同一取值入口。

**例。** 协议设 60 秒，一个步骤覆盖为 90 秒：后台建连和原协议直派取 60 秒，该步骤的专属协议调用及连续异常等待取 90 秒。若异常已经过去 80 秒，重连或查询原作业最多再用 10 秒，不能因某个旧 TCP 或 RM 默认值再得到一整段时间。公共连接控制器不能把 90 秒写回应用；SDK 若仅支持连接级时限，实施时须支持可取消的请求或安全隔离的操作会话，不允许偷偷按 60 秒结束该步骤，也不能为延长时间重发动作。

同一项配置统一的是**数值来源**。建连或一次请求从发起时计时；持续返回有效进度的健康业务没有整单时限；同一连续异常从首次有效异常或已持续无应答的必需通信起算。同次建连的 DNS、取令牌、握手、读写、等待回包和清理依次消费剩余时长。周期性无关采集、另一个设备或另一个操作不共用这段时间。发出写请求后结果未知，只读核对。

## 二、现行源码和拟处理方式

范围包括 WCS 后端建连及调度、全部已注册通信适配器、端点、程序及直派、Web 管理入口，以及 OpenAPI、推送和 Webhook 等外围连接。数值用于定位现状，不代表某台设备当前配置。

| 路径 | 源码现状 | 统一方式 |
|---|---|---|
| 首次打开、启动恢复、手工及自动重连 | [ConnectionManager](../../backend/src/main/java/com/cayleywcs/connection/ConnectionManager.java) 用全局 `connect-timeout-seconds`，默认 60 秒；[部署配置](../../backend/src/main/resources/application.yml)还包含重连次数、退避、心跳新鲜度和恢复扫描。 | 去除全局值作为设备建连配置的作用。每次解析目标协议，贯穿外层等待及底层建连。超时取消或关闭相应连接尝试，忽略迟到成功；停止/手工关闭后不自动开连接。 |
| 通用 TCP、HTTP、MQTT | [TCP](../../backend/src/main/java/com/cayleywcs/adapter/tcp/TcpAdapter.java) 的 `connectTimeoutMs` 与 `requestTimeoutMs` 分读，默认均 5000 毫秒；[HTTP](../../backend/src/main/java/com/cayleywcs/adapter/http/HttpAdapter.java) 默认 5000，覆盖 HTTP 客户端建连、探活与请求；[MQTT](../../backend/src/main/java/com/cayleywcs/adapter/mqtt/MqttAdapter.java) 分建连、客户端等待及相关回包。 | 去掉应用 JSON 超时键，为每次网络动作传剩余时长。完整帧、相关回包和总请求都必须有界，锁等待也不能绕过截止。区分回包丢失与写入未出站。 |
| PLC4X Modbus TCP、S7、通用 OPC UA | [PLC4X](../../backend/src/main/java/com/cayleywcs/adapter/plc4x/Plc4xAdapter.java)和三个 Provider 从连接配置传入请求超时，默认 5000；通用 OPC UA 另有[堆垛机主动心跳](../../backend/src/main/java/com/cayleywcs/adapter/plc4x/StackerOpcUaAdapter.java)。 | 不只替换 I/O 参数，也要约束同步建连；同一轮复合读写避免逐点重新拿满时限。主动心跳发送周期不是第二份超时。 |
| 汇川 H5U 专用 OPC UA | [H5U 应用界面](../../frontend/src/components/H5uConnectionFields.vue)明确可填请求超时，默认 5000，现有范围 100～60000；[Milo 传输](../../backend/src/main/java/com/cayleywcs/adapter/opcua/MiloOpcUaTransport.java)用于建连、请求和 Future 等待。 | 移除应用输入项、旧连接参数及运行时回退。协议值传入并对建连、发现和读写做总截止，不能只改页面。H5U 协议内物理反馈和受理证据条件仍有效。 |
| 仙工 TCP 直连 | [SeerConnectionSettings](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerConnectionSettings.java) 优先读应用 `timeoutMs`，可回退端点，默认为 1000，原范围 100～10000；[协议会话](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)的状态、导航和控制主要经 [DeadlineSocket](../../backend/src/main/java/com/cayleywcs/adapter/readonly/DeadlineSocket.java)。 | 状态读、导航发送、结果核对共用执行协议及剩余期限。不要把每个功能号或每次设备采样当成新的完整窗口。新鲜反馈、防止误判到站及原导航的身份核对不变。 |
| DR164 共享采集与端点测试 | [共享采集适配器](../../backend/src/main/java/com/cayleywcs/adapter/sensor/SensorGatewayAdapter.java)、[Modbus 帧读取](../../backend/src/main/java/com/cayleywcs/telemetry/gateway/ModbusReadSession.java)受端点连接设置影响。[端点查询](../../backend/src/main/java/com/cayleywcs/adapter/readonly/DeviceEndpoints.java)含库字段与环境配置回退，[端点管理及探测](../../backend/src/main/java/com/cayleywcs/device/endpoint/impl/DeviceEndpointServiceImpl.java)和[页面](../../frontend/src/components/AgvCollectionPanel.vue)还有独立设置。 | 端点只提供寻址，不再存取或接收用户超时。探测携带经授权的协议标识。对同地址但不同时限的协议，采用请求级截止或安全隔离会话；不修改其他采集者的 socket 或把无关设备告警算作本步异常。 |
| WCS 调用 RM | [RobotManagerAdapter](../../backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)含 HTTP 取令牌及 TCP 的固定 3 秒/5 秒等等待，发送动作带 `timeout_ms`，外层曾额外加 20 秒。 | 握手、鉴权、状态查询、控制及动作均携带同一协议时限或剩余量；取消额外宽限作为业务窗口的作用。大于一次请求时长的健康动作应先受理、按原操作号查询。RM 独立进程也须遵守该语义，未具备能力不能宣称端到端已统一。 |
| 原协议直派、编排、PLC 设备处理 | [OpenProgramService](../../backend/src/main/java/com/cayleywcs/program/OpenProgramService.java)直派合成节点固定 120000；[编排执行器](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)有 60000、RM 动作 300000 回退和到站分支。[堆垛握手](../../backend/src/main/java/com/cayleywcs/task/StackerHandshakeStateMachine.java)有 5 秒受理确认；门、输送线、提升机有自己的推进与反馈判定。 | 直派使用目标设备协议，编排才接受显式覆盖。等待原设备受理按执行有效时限，不能因旧固定轮数或健康运行时长失败。真实设备明确拒绝、原地急停、作业号对不上，均须保留物理结果，不能靠延时或补发掩盖。 |
| Loopback、Sim 和协议选择 | [Loopback](../../backend/src/main/java/com/cayleywcs/adapter/loopback/LoopbackAdapter.java)与[Sim](../../backend/src/main/java/com/cayleywcs/adapter/sim/SimAdapter.java)没有真实网络建连。 | 共用适配层执行契约，但不为即时操作增加休眠。可用模拟延迟、丢包和迟到回复验证统一截止。 |

### 必须在驱动内验证的细节

1. **后台连接与操作协议可能不同。** [功能协议选择](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java#L134)允许仙工或 RM 步骤使用该设备拥有的另外一份功能协议。后台开连接取应用绑定的协议；具体步骤按经授权的节点协议标识取值，再应用本步显式覆盖。不可把某次建连时缓存的协议值当成所有操作的值。[连接配置匹配](../../backend/src/main/java/com/cayleywcs/connection/ConnectionManager.java#L363)目前主要比较应用配置代次和协议 ID，未来同一 ID 的协议超时原位修改也需可见；不能靠重开全部连接或让在途动作自动重新受理来刷新。
2. **设置超时必须真正能中断相应等待。** TCP 使用独立的建连和整帧时限；HTTP 包含探活、实际建连和完整响应体；MQTT 现用 Paho 的同步 token 等待，还需设置或在外层约束真实 broker 建连、自动重连、发布及回复，避免最小一秒截断或两次计时。[PLC4X 连接串](../../backend/src/main/java/com/cayleywcs/adapter/plc4x/Plc4xConnectionStrings.java)可包含驱动参数，也须检查。对阻塞建连仅取消 Future 不能证明连接已关闭，须清理迟到资源。H5U 的发现、认证、会话和订阅分别等待时扣减同一批操作的预算。
3. **共享总线串行，不能让最后一个配置的应用覆盖其他应用。** [传感器调度器](../../backend/src/main/java/com/cayleywcs/telemetry/polling/SensorPollingService.java)用端点时限加 120 毫秒帧间隔估计一次帧预算，并据此估算数据新鲜度。统一后不能把很长的任务配置直接乘进展示新鲜度，导致传感器掉线后仍长时间显示在线。帧间隔是总线要求，界面应展示采样时刻及数据质量。仙工控制中已有至多 1000 毫秒的状态读取切片，切片只用于及时响应取消或继续观察，不应直接把步骤判失败。
4. **RM 是显式的双端兼容项。** WCS 的动作认证、控制确认、停止和取消各有短时限，动作应答等待还有额外 20 秒。当前 [RM 动作服务](../../../cayley_robot_manager/backend/src/main/java/com/cayleyrm/robot/impl/ActionServiceImpl.java)本身也会把动作限制在 1 秒～30 分钟，默认 300 秒；[RM 传输层](../../../cayley_robot_manager/backend/src/main/java/com/cayleyrm/transport/impl/MultiProtocolTransport.java)的单命令时限为 200～15000 毫秒，默认 3000。建议约定无歧义的毫秒单位、支持范围及查询原操作的能力；混合版本能力不足时应在配置或受理前明确提示/拒绝，不能把更短的实际时限显示为「已按本协议生效」。后台连接超时不应吞掉早已发生的物理停止条件。
5. **旧应用字段也要盘点。** [应用实体](../../backend/src/main/java/com/cayleywcs/application/entity/ApplicationEntity.java)还有历史任务停滞字段 `task_stale_seconds`（秒，0 表示关闭），常规更新受限。其语义与连续故障窗口不同，不能把 0 当作统一协议超时，也不能只按名字将旧值原样复制为毫秒。实施前检查历史迁移、API、数据库侧查询和现场是否仍有消费者，再停写/移除；若需要保留停滞观察，只作运维提示，不能提前结束健康作业。

### 不从设备协议读取的时间参数

- 心跳**发送间隔**、重连退避/次数、轮询周期、仪表显示刷新、Modbus 帧间隔、PLC 复位脉冲保持及停稳采样间隔有各自用途。保留这些节奏，不把它们包装成新的超时配置。若心跳过期或缓存过期被用于判定真实设备失联，须区分[仅展示陈旧数据](../../backend/src/main/java/com/cayleywcs/openapi/impl/DisplayStatusServiceImpl.java)和执行时的必需反馈；涉及执行超时按原操作统一规则结算。
- 安全停止必须立即发起。原生安全联锁、请求归属核对和确认物理停稳不能为满足统一数值而取消。安全控制轮询可采用固定短周期；若存在设备手册要求的不可突破上限，须验证来源，显式校验配置并由唯一执行方按能力处理。没有停稳证据时仍保留占用，即使协议时限已到。
- [Webhook 投递](../../backend/src/main/java/com/cayleywcs/webhook/WebhookDeliveryWorker.java)面向独立回调订阅，目前建连默认 5 秒、请求 10 秒。它没有对应的下位设备执行协议，不用任意设备值覆盖；若未来建成协议管理的业务通信适配器，则走相同协议入口。入站监控 WebSocket、SSE、后台管理 [HTTP 客户端](../../frontend/src/api/client.ts) 的 15 秒、数据库/Redis 连接池、鉴权过期和容器健康探针也没有设备协议归属。这些平台连接可以超时或重连，不能据此宣告设备任务失败。长操作应使用受理并查询，避免管理 HTTP 超时引起重复动作。
- JS 执行限额、显式 WAIT 条件、进程存活检查为编排/平台控制。设备独立的到站“上限”只能作为提醒或迁移项，不能绕过统一策略终止健康任务。

## 三、迁移、切换与验证

现有[协议变更处理](../../backend/src/main/java/com/cayleywcs/protocol/impl/ProtocolServiceImpl.java)与[应用配置切换](../../backend/src/main/java/com/cayleywcs/application/ApplicationConfigurationService.java)已包含设备占用检查、配置代次更新和按原期望状态重连。拟将协议超时纳入这条受控路径。若在途动作或待核对占用不允许变更，则沿用现有拒绝或延后机制，不跳过守卫。已经人工关闭的应用仍保持关闭。

1. 先按租户和协议标识列出数据来源，包含协议、所属设备应用的连接参数、共享端点及环境回退、节点覆盖和现用全局/驱动缺省。区分真正配置值、页面自动填入的数字和内置常量。报告只含标识、字段名和时间，不导出连接凭据。直接读取新协议配置时不再默默回退旧字段。
2. 逐协议输出目标值和影响。已经明确维护的协议值优先；只有一个明确旧值时可建议沿用，但列出此次它将同时用于哪些原本不同的场景。多个不一致的旧值、共享端点跨协议、旧时限超出驱动能力，列入冲突清单，由运维在实施前确认。旧代码的 120 秒和 300 秒不能当作用户配置。新协议或无可继承旧值时建议 60000 毫秒。步骤历史合法显式值保留为可见覆盖，不能回填到协议或应用。
3. 未来实施按“增加协议字段、预览和填值、验证所有读取路径、切换接口及页面、移除旧字段”执行。协议变更后使连接缓存及会话正确失效；不在设备仍动作时强制重建连接。原执行保留受理时的有效值和占用，新执行取新值。过渡期旧只读客户端可展示派生值，旧客户端写入应用/端点超时须明确拒绝并指向协议设置；禁用连接 JSON、环境模板或 SDK URL 参数偷渡覆盖。优先在无真实设备的隔离副本验证，最终删除前保留可核验的迁移清单。
4. 验收至少覆盖：共享协议的两条应用路径取得相同默认值、覆盖 90 秒不污染后台 60 秒；建连与多阶段回包不叠加时限；单次写入到截止仍未确认不补发；毫秒与秒换算和不支持范围明确报错；协议变更、重启、连接池重用不重开原异常窗口；健康动作持续超过协议值不失败；经 RM 两段分别掉线仍不叠加；端点探测、重连、设备管理页和 WMS 直派均无应用级取值后门。没有设备协议的 API/回调和物理安全控制单独验证。
5. 仅改协议超时时，不触发点位合同指纹、调用授权或任务发布身份变化。控制通道在普通请求池满时仍要能受理停止。旧 WMS、WCS、RM 混部须能保持原作业号、截止和占用；未证实兼容的设备路径暂停新动作。回退前逐笔移交或隔离在途作业及待核对库存，不以回滚数据库代替实物核对。
