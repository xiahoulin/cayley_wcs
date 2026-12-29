# 礁盘 WCS 仓库控制系统

WCS 位于 WMS 等上位系统与现场设备之间。上位系统提交任务，WCS 将任务分解为设备步骤，跟踪执行状态，并把结果返回给调用方。AGV 可由 WCS 直连，也可经 RM 管理。

## 整体架构

| 层次 | 组成与职责 |
| --- | --- |
| 配置与操作 | [Vue 工作台](frontend/src/views/)用于管理应用与协议、编排程序、监看设备、查看告警和运行记录（[Nginx 反代模板](frontend/docker/nginx/default.conf.template)透传 `$http_host` 保留访问端口，保障局域网/异机同源访问与 WebSocket 连接）。 |
| 任务与控制 | [Spring Boot 后端](backend/src/main/java/com/cayleywcs/)提供对外接口、任务调度、程序执行、状态查询、结果通知及独立首装初始化（[FirstInstallMain](backend/src/main/java/com/cayleywcs/install/FirstInstallMain.java) / [PasswordService](backend/src/main/java/com/cayleywcs/auth/PasswordService.java) 支持任意非空管理员密码 BCrypt 设密，无最小字符长度限制）。 |
| 设备接入 | [适配器层](backend/src/main/java/com/cayleywcs/adapter/)连接机器人管理平台、AGV、堆垛机、PLC、传感器和采集网关。 |
| 数据 | PostgreSQL 保存应用协议、程序、任务和运行记录。Redis 支持会话、设备状态缓存及服务协调。 |

## 功能模块

| 模块 | 作用 |
| --- | --- |
| 应用与协议 | 定义上位调用方、下位设备、连接参数、授权关系，以及可读写的指令和点位。 |
| [任务编排](frontend/src/program/) | 将设备指令、参数和流程控制组合成程序，支持本地编辑、导入导出和发布可调用任务。局域网 HTTP 下通过 [UUID 兼容函数](frontend/src/utils/uuid.ts) 生成节点和运行请求标识。 |
| [任务执行](backend/src/main/java/com/cayleywcs/program/) | 执行程序步骤，管理设备占用、暂停、恢复、停止和异常后的状态核对。 |
| 设备控制 | 对接仙工 AGV、RM、汇川 H5U 堆垛机及通用协议设备，统一呈现执行回执和设备状态。 |
| 共享采集与看板 | 通过采集网关读取传感器，展示连接、点位质量及报警，向已授权的上位应用提供状态数据。 |
| 连接监控、告警与统计 | 监控设备连接，维护设备故障码，统计任务完成情况、设备利用率和报警分布。 |
| 对外调用与运行追踪 | 受理上位任务与查询，交付结果通知，关联任务事件、通信日志和告警记录。 |

### DR164 共享采集与 AGV 控制

导入 DR164 共享采集网关时，如果指定的 AGV 应用编码不存在，导入脚本可自动创建一条 AGV 关联档案。网关通过这条档案关联车辆。请保留档案的启用状态和关闭的直连状态，任务中的导航、顶升仍选择实际控制车辆的应用。

WCS 校验写入路径时，会识别同租户有效 DR164 网关引用的仙工 AGV 档案。档案须关闭直连、连接参数为空、未合并、没有主协议或额外协议，且没有待核对的动作或占用。启动时补建的默认仙工功能绑定不会把这类档案变成控制入口。直接向档案写入会返回 `AGV_REFERENCE_ONLY`，存在未核对任务时会返回 `AGV_REFERENCE_UNRESOLVED`。

如果另一个应用已配置直连地址等控制参数，WCS 会继续核对物理设备编码。遇到 `AGV_WRITE_IDENTITY_REQUIRED` 时，根据提示中的应用编号和编码，在「应用管理」核实实际车辆。不同车辆使用不同编码，同一辆车的直连和 RM 应用使用相同编码且只启用一个控制入口。遇到 `DEVICE_WRITE_CONFLICT` 时，核对该车的其他控制入口和未结束动作。

### 任务工程保存

点击「保存」更新 WCS 中的工程，不会自动下载 ZIP。需要工程压缩包时，点击右侧「导出」下载包含 `program.js` 和 `steps.xml` 的 ZIP 文件。在支持目录选择的 HTTPS 或 localhost 页面，保存时还会将这两个文件写入所选本机目录，取消目录选择会中止保存。

### 将任务提供给外部应用

1. 管理员在「应用管理」新建或启用调用方，方向选「上位（对接应用）」。调用应用列表仅包含本租户有效且启用的上位应用。下位设备不会出现在这里。
2. 在「任务编排」选中 TASK 根节点，将「调用方式」设为「外部访问」，选择「调用应用」。如刚新增应用，可点击「刷新应用」。选择「WCS 内部」时，「协议所属应用」只决定可选协议。
3. 填写对外任务编码，例如 `MOVE_01`。编码在该调用应用内唯一，支持 1～64 位英文字母、数字、下划线和连字符。选择同一应用的任务协议。没有合适的协议时，从「维护任务参数点位」进入「新建任务协议」，保存后返回选择。
4. 添加至少一个执行步骤，保存工程，再到「任务发布」找到任务并点击「发布」。上位应用通过 `POST /system/token` 获取应用令牌后，可通过 `POST /open/program-task/list` 和 `POST /open/program-task/contract` 查看已发布任务和参数。只有需要实际启动任务时才调用 `POST /open/program-task/invoke`。

保存仅更新工程草稿。已发布版本在下架或发布新版本前仍可调用。要停止受理新的外部调用，请到「任务发布」下架原版本。导入工程后需重新选择调用应用。

### 查看错误和原始反馈

接口失败时可读取 `diagnostic.code`、`diagnostic.reason` 和 `diagnostic.suggestion`。原有业务码与响应字段继续使用。任务编排显示当前步骤的中文原因、处理建议和错误码。设备返回未知码时保留原码，按来源给出核查建议。

RM 的等待和失败信息随 `protocol_operation.rmError` 保存，失败详情见 `fault.rmError`，直接接口异常见 `data.rmError`。可核对 `code`、`source`、`message` 和 RM 明确返回的 `sent`。终态另有原始原因时保留 `original_code`、`original_source` 和 `original_message`。只保存错误相关字段，过滤凭据及内部异常信息。旧记录或无响应时，无法还原设备未提供的内容。

### 排查 RM 导航等待与超时

「任务编排」显示「等待异常恢复」时，可在当前步骤查看目标站点、最近等待原因和本步骤的连续异常超时设置。超时后保留 `PROTOCOL_EXCEPTION_TIMEOUT` 和最近的等待原因。超时不代表车辆已经停稳，不能据此重发动作。

| 等待原因 | 含义 |
| --- | --- |
| `RM_NAV_RECONNECTING` | RM 正在核对原导航的路径、位置和停稳状态。 |
| `RM_NAV_RETRY_PENDING` | 上次尝试确认未写出。RM 复查起点与安全条件，WCS 核对新许可后允许自动重发一次。 |
| `RM_NAV_EXECUTION_UNKNOWN` | 反馈不足以确认原指令是否执行。按原操作号核对，不能只凭车辆仍停在起点认定未执行。 |
| `RM_NAV_RETRY_EXHAUSTED` | 两次建连均未写出，请检查车辆网络和导航端口。 |
| `RM_NAV_ATTEMPT_MISMATCH` | 收到旧序号、缺失序号或到站结果的序号不一致，WCS 继续查询原操作。 |
| `RM_LIFT_NOT_HOME` | 顶升机构未回零，当前 RM 应用授权要求导航前回零。若上一步为顶升，请核对任务顺序和应用授权是否符合现场搬运流程。 |
| `RM_LIFT_MOVING`、`RM_LIFT_HEIGHT_INVALID`、`RM_LIFT_SPEED_INVALID` | 顶升机构未停稳，或高度、速度反馈无效。核对机构状态和采集结果。 |
| `RM_CHASSIS_MOVING`、`RM_CHASSIS_FEEDBACK_INVALID` | 底盘未停稳或停稳反馈无效。核对车辆速度和停车反馈。 |
| `RM_LOCALIZATION_INVALID` | 定位置信度无效。核对车辆的实时定位状态。 |
| `RM_NAVIGATION_ACTIVE`、`RM_NAVIGATION_FEEDBACK_INVALID`、`RM_NAVIGATION_CHANGING` | 已有导航任务、导航反馈无效或连续两次反馈不一致。核对当前导航任务。 |
| `RM_ADMISSION_NOT_READY` | RM 仅报告首次下发条件未满足，需核对导航、底盘及顶升状态，不能据此断定顶升未回零。 |
| `RM_NAV_PREVIOUS_ARRIVAL` | 发令前就显示目标站点已到达。RM 仍在等待能确认本次导航完成的反馈。 |
| `RM_STATION_TASK_UNCONFIRMED`、`RM_STATION_PATH_PENDING` | 核对 1020 的任务类型、已完成路径终点及剩余路径。顶升后再去同站时，终点应与当前站和请求目标一致。 |
| `RM_INVALID_FEEDBACK` | 缺少能确认本次动作的有效反馈。旧版 RM 的同站到达也可能显示此码。 |
| `RM_RESPONSE_UNAVAILABLE` | WCS 未收到有效的 RM 原操作响应。 |

首次下发条件未满足时，页面显示 RM 最近一次检查的结果。若等待超时，需按原操作号核实 RM 的最终发送记录和现场设备状态。延长等待时间不会改变导航授权条件。

经 RM 导航时，若车辆已经停稳在目标站，支持同站确认的 RM 在授权后、下发前用最新安全反馈确认目标已满足，默认不再发送 3051。WCS 核对本次操作、设备和 `SUCCEEDED` 结果。只有 `sent=false`、`already_at_target=true`、`arrived=true`、`is_stop=true`，且当前站和目标站都与请求一致时，才按同站到位继续下一步。导航状态保留真实值 0（空闲）或 4（已到达）。同站标志只用于结果校验，无需修改已有协议点位或任务。

若本次导航已下发，仙工 3051 的正常应答只确认受理。RM 重连后核对原请求，确认在途则继续等待。只有原请求、设备、目标和当前站点一致，结果为 `SUCCEEDED`、`arrived=true`、`is_stop=true`、`task_status=4` 且没有设备错误，WCS 才继续下一步。

每个导航步骤只准备一次。WCS 用原请求号查询，记录 RM 最新的尝试序号 `attempt`，只接受序号匹配的结果。兼容未提供序号的旧版 RM，某次操作开始返回序号后不得回退或缺失。收到 `sent=true` 后不再授权写入。旧许可、失联和仅停在起点都不能触发重发。停止或进程重启后不自动重新授权，顶升和仙工直连的发送规则保持不变。

在 `backend/` 运行 `mvn -Dtest=RobotManagerPlatformConnectionTest test` 验证断线、过期回包、许可与停止。在 `frontend/` 运行 `node --experimental-strip-types --test tests/recovery.test.mjs` 验证进度和错误展示。

## 仙工 AGV 内置协议

首装空库在创建应用后生成协议和 302 条故障码。仙工直连生成 [5 个协议](backend/src/main/java/com/cayleywcs/adapter/seer/SeerFunctionCatalog.java) 共 56 个点位，其中 3051 的起点由驱动填写。经 RM 接入生成[导航、顶升和采集](backend/src/main/java/com/cayleywcs/adapter/rm/RmProtocolCatalog.java)共 68 个点位，导航起点由 RM 填写。升级时 [V5 迁移](backend/src/main/resources/db/migration/V5__seer_builtin_api.sql) 保留原有协议、点位编号和已有同码配置。

[仙工 3051 固定路径导航](https://seer-group.feishu.cn/wiki/Q26SwaNoGisuLWk2vCxcPfVWn2e#doxcnGnYSF7IXA9RQnycqbpdUVh)只用于单车，禁止用作多车调度。业务方提供目标站点。驱动从下发前 1004 的 `current_station` 生成 `source_id`，明确返回空字符串时使用 `SELF_POSITION`。起点缺失或格式无效时阻止下发。功能号和序号匹配的正常 JSON 回执允许省略 `ret_code`，有错误信息的缺码回执仍按异常处理。动作受理后继续等待状态反馈。经 RM 的站点导航仅在确认未写出时允许自动重发。

1020 的 `containers` 是对象数组。[1027](https://seer-group.feishu.cn/wiki/YlE8wUuCbilX7RkVitkcHV3Xn93) 的 `jack_mode` 是布尔值，`jack_state=255` 表示执行失败。高度单位为米，速度单位为毫米每秒。1004 的 `correction_errs` 和 `reliabilities` 是现场固件扩展，依据历史反馈保留数组，不预设元素类型。

故障字典包含手册的 299 条记录和 [1050 驱离与复位](https://seer-group.feishu.cn/wiki/WrZFwfzDKinuVFkKrsxcbBVhnSg#doxcnS5MKmA0dPLGoi8hJ8g4ndh) 的 3 条补充记录。52235 为错误，54233、54234 为警告。设备报警与接口返回码分开处理。

## RM 平台空授权握手验证

- [RobotManagerReadOnlyProbe](backend/src/test/java/com/cayleywcs/adapter/RobotManagerReadOnlyProbe.java) 是独立测试入口 `com.cayleywcs.adapter.RobotManagerReadOnlyProbe`，仅在本机一次性 Docker 验证项目中使用。运行方先核对本地 Docker 上下文、容器归属、内部网络和空机器人库。只为当次 RM 新建无设备授权的临时应用。探针不启动 Spring，不写 WCS 配置，不注册或调用设备动作，不打入生产 JAR。
- 在 `backend/` 运行 `mvn "-Dtest=RobotManagerReadOnlyProbeTest" test` 检查[离线输入及路由限制](backend/src/test/java/com/cayleywcs/adapter/RobotManagerReadOnlyProbeTest.java)。动态验收仅加载 `target/test-classes/com/cayleywcs/adapter/RobotManagerReadOnlyProbe.class` 和同版本 WCS 运行依赖。默认无参数，另可单独传入 `--idle-reconnect`。`CAYLEY_VERIFY_PROJECT` 必须等于本轮 `cgw-verify-` 加 16 位小写十六进制随机值。标准输入至 EOF 为不超过 1,024 字节的 JSON 对象，仅含同名项目值 `project`、32 至 64 位小写十六进制 `client_id` 和 48 至 128 位小写十六进制 `client_secret`，不落盘。
- 探针检查 Docker 环境、内置 DNS、专用直连路由及无默认 IPv4 路由，仅解析服务名 `rm`。真实适配器完成 HTTP 应用换证、TCP 主连接认证及心跳。设备状态读取必须返回 `RM_FORBIDDEN`，平台仍保持连通。无参数时，成功关闭客户端后依次输出 `wcs_rm_adapter_connected`、`wcs_rm_adapter_read_denied`、`wcs_rm_adapter_closed`。失败只返回固定阶段标识与非零退出码。服务端会话撤销需由隔离栈另外核验。
- `--idle-reconnect` 使用同一个适配器和同一临时应用。第一次心跳确认无设备权限后，主连接静默 130 秒，再次心跳并核对拒绝码。随后断开连接，重新换证、绑定并复测心跳，最后断开。三次设备状态均须为 `UNAVAILABLE` 且错误码为 `RM_FORBIDDEN`。全程成功时在上述第二行与第三行之间依次补充 `wcs_rm_adapter_idle_130` 和 `wcs_rm_adapter_reconnected`。建议运行方超时至少 180 秒。

## 采集数据 SSE 的应用授权

- 上位应用用 [POST /system/token](backend/src/main/java/com/cayleywcs/openapi/ApplicationTokenService.java) 换取应用令牌，再向 [POST /open/sensor/stream](backend/src/main/java/com/cayleywcs/openapi/SensorStreamController.java) 提交原有 JSON 信封。响应为 `text/event-stream`，指定 `X-Accel-Buffering: no`。首帧 `ready` 列出授权网关，后续每轮推送 `cycle`，无数据时发送 `heartbeat` 注释。`CAYLEYWCS_SENSOR_STREAM_HEARTBEAT_MS` 默认 15000，最小 1000。用户 SSO 退出不撤销该应用的连接。
- [订阅广播器](backend/src/main/java/com/cayleywcs/telemetry/stream/SensorStreamBroadcaster.java)保留应用及租户标识、原令牌和凭据的摘要、失效时间及初始网关范围。采集线程只向有界队列投递快照。每个订阅串行复核并发送，空闲时每 500 毫秒复核，发送每帧前重新校验。令牌到期、撤销、应用停用、凭据变化、原有网关读权限收回或授权依赖异常均关闭该订阅。若复核卡住，独立定时检查在授权租约超过 2.5 秒后发起关闭，网络送达耗时另计。新增授权或新换的应用令牌不扩展既有订阅，需重新建连。
- 在 `backend/` 运行 `mvn "-Dtest=SensorStreamIntegrationTest,SensorStreamBroadcasterTest,ApplicationTokenIntegrationTest" test`，验证[应用令牌](backend/src/test/java/com/cayleywcs/openapi/ApplicationTokenIntegrationTest.java)、[实际 SSE 的到期与权限变化](backend/src/test/java/com/cayleywcs/openapi/SensorStreamIntegrationTest.java)和[队列、依赖失效与慢订阅隔离](backend/src/test/java/com/cayleywcs/telemetry/stream/SensorStreamBroadcasterTest.java)。

## 监控 WebSocket 单次票据

- 先以当前 WCS 登录的 Bearer 调用 [POST /monitor/ws-ticket](backend/src/main/java/com/cayleywcs/monitor/MonitorWsTicketController.java)，请求体为 `{}`。返回 `data.ticket`、`data.expiresAtMillis`。在同一可信网络使用 `/ws/monitor?ticket=<单次票据>` 建连。只允许一个 `ticket` 参数，禁止在 URL 携带 JWT，既有 Origin 白名单继续生效。旧无 `sid` 令牌不允许换票，需重新登录。
- [监控看板](frontend/src/views/DashboardView.vue)通过[同源监控连接](frontend/src/api/monitorSocket.ts)选择固定路径。未配置 `VITE_WCS_MONITOR_PATH` 或显式设置 `/ws/monitor` 时保留站点原路径。经网关部署时，在构建阶段同时设置 `VITE_BASE_API=/api/wcs` 与 `VITE_WCS_MONITOR_PATH=/api/wcs/ws/monitor`。浏览器使用当前 HTTPS 站点及端口，向 `/api/wcs/monitor/ws-ticket` 取票，连接同站点的 `wss://<站点>/api/wcs/ws/monitor`，代理去除 `/api/wcs` 前缀并转发 Upgrade 和 Origin。该开关独立于登录版本，仅配置 API 前缀不会改变原 WebSocket 路径。
- 路径只接受上述两个值。监控不支持跨源 API，网关路径只支持 HTTPS 和对应的 API 前缀。配置不匹配时在取票前停止连接并提示，已有 HTTP 状态轮询保持独立。握手失败只在同一路径用新票重连，绝不改走另一条路径。使用 `node --experimental-strip-types --test tests/monitor-socket.test.mjs` 在 `frontend/` 验证[监控路径、票据格式、取消与连接失败](frontend/tests/monitor-socket.test.mjs)。
- [Redis 超时配置](backend/src/main/resources/application.yml)按毫秒读取纯数字。命令超时 `CAYLEYWCS_REDIS_COMMAND_TIMEOUT_MS` 默认 2000，连接超时 `CAYLEYWCS_REDIS_CONNECT_TIMEOUT_MS` 默认 1000。两项分别低于监控连接 2500 毫秒的授权租约。覆盖配置时应分别保持在租约以内。它们约束不同阶段，不能当作整个请求的总耗时上限。
- [Redis 票据](backend/src/main/java/com/cayleywcs/monitor/MonitorWsTickets.java)使用随机 32 字节值，按摘要存键，保存资源、租户、用户、会话和账号及角色版本。多节点共享同一 Redis、数据库和签名密钥。待用上限为整个部署 2,048 张，超限返回 429。`CAYLEYWCS_MONITOR_TICKET_TTL_MS` 默认 30000，范围 1000 至 30000，最晚与原访问令牌或会话同时失效。Redis 7.4 在同一 Lua 脚本内执行 GETDEL 和配额回收。为防止票据泄漏，代理访问日志应省略查询串。
- [握手](backend/src/main/java/com/cayleywcs/monitor/MonitorWsHandshakeInterceptor.java)消耗票据并复核会话，重复、过期、撤销和权限失效均返回 403，认证依赖故障返回 503。[推送](backend/src/main/java/com/cayleywcs/monitor/MonitorPusher.java)按租户筛选连接和报警，`slots.used` 为该租户可见连接数。[连接处理器](backend/src/main/java/com/cayleywcs/monitor/MonitorWebSocketHandler.java)每次发送前复核权限。[独立调度器](backend/src/main/java/com/cayleywcs/config/SchedulerConfig.java)每 500 毫秒检查空闲连接，复核失败或访问令牌到期以 1008 关闭。即使依赖卡住，授权租约最多保持 2.5 秒，调度正常时最迟 3 秒发起关闭。网络送达耗时另计。访问令牌刷新不会延长已建连接，重连时重新取票。
- 在 `backend/` 运行 `mvn "-Dtest=MonitorTicketStageTest,MonitorPusherTest,MonitorWebSocketIntegrationTest,RefreshTokenStageTest" test`。[离线测试配置](backend/src/test/java/com/cayleywcs/monitor/MonitorSecurityFixture.java)仅模拟 Redis 与账号来源。[票据测试](backend/src/test/java/com/cayleywcs/monitor/MonitorTicketStageTest.java)覆盖并发、故障、撤销及跨租户过滤，[推送测试](backend/src/test/java/com/cayleywcs/monitor/MonitorPusherTest.java)与[握手测试](backend/src/test/java/com/cayleywcs/monitor/MonitorWebSocketIntegrationTest.java)使用独立 H2，后者在回环随机端口执行真实升级、报警生命周期与空闲断连。真实跨进程和 Redis 脚本需由网关隔离栈验证。

## 管理员签名与公钥发布

WCS 继续处理账号密码、浏览器 Cookie、刷新与注销。管理员 JWT 可选择由 WCS 自己的 RSA 私钥签名。网关只需取 WCS 的公钥。独立部署沿用同一 [Compose](docker-compose.yml) 和 [后端配置](backend/src/main/resources/application.yml)，签名模式独立于 Web V2 开关。应用换证 `POST /system/token`、`/open/**` 和监控单次票据保留各自的认证方式。

| `CAYLEYWCS_JWT_MODE` | 新签名 | 接受的签名 | 配置要点 |
| --- | --- | --- | --- |
| `HS256`（默认） | HS256 | HS256 | 目录和 kid 留空，HS 兼容截止值为 0，公钥入口返回 404 |
| `PUBLISH` | HS256 | HS256 和本地公钥可验证的 RS256 | 设置 `CAYLEYWCS_JWT_KEY_DIR`，kid 留空，HS 兼容截止值为 0 |
| `RS256` | RS256 | RS256，另可限时接收 HS256 | 设置目录和 `CAYLEYWCS_JWT_KID`，`CAYLEYWCS_JWT_HS_ACCEPT_UNTIL` 默认为 0 |

1. 先用独立随机的 `CAYLEYWCS_JWT_SECRET` 初始化所有 WCS 节点，至少 32 个 UTF-8 字节。该值继续用于账号与角色版本摘要，迁移及轮换 RSA 密钥期间保持一致。两种 RSA 相关模式拒绝开发占位值。参见[配置示例](.env.example)和[启动校验](backend/src/main/java/com/cayleywcs/auth/JwtKeyConfiguration.java)。
2. 在仓库和镜像外准备 WCS 专用目录。直接启动传入本机绝对路径，Compose 传入宿主机绝对路径并只读映射到 `/run/cayleywcs-jwt`。未设置时 [占位目录](deploy/jwt-disabled/.gitignore) 不参与验签。放入 1 至 8 个 RSA 公钥文件 `<kid>.pub.pem`（SPKI，2048 至 4096 位，指数 65537）。kid 格式为 `wcs-[A-Za-z0-9][A-Za-z0-9_-]{0,59}`，轮换时使用新名称。[密钥加载器](backend/src/main/java/com/cayleywcs/auth/BusinessJwtKeys.java)启动时读取快照，文件变更后滚动重启。
3. 先让全部节点进入 `PUBLISH`，确认内部取钥方能从 [GET /.well-known/jwks.json](backend/src/main/java/com/cayleywcs/auth/JwksController.java) 取得相同的原始 `{"keys":[...]}`。仅精确 GET 路径免登录，禁止附加查询参数。只公布公钥参数。待所有验签方加载新公钥后，在签发节点放入活动 kid 对应的 `<kid>.key.pem`（PKCS#8，文件权限仅限服务账号），切换到 `RS256`。缺失、错配、重复或不合规的密钥配置会阻止启动。
4. 如需兼容已有 HS 会话，可设置 `CAYLEYWCS_JWT_HS_ACCEPT_UNTIL` 为绝对 Unix 秒，启动时最多允许未来 30 天。旧无 sid 令牌还受 `CAYLEYWCS_AUTH_LEGACY_ACCESS_UNTIL` 约束。已过期、验签失败或已撤销的令牌不能换算法重试。原刷新接口只接受仍有效的经典会话及配套刷新凭据，Web V2 仍通过 Cookie 轮换。切换完成后关闭 HS 窗口。滚动轮换 RSA 时先发布新旧公钥，再切换活动 kid，保留旧公钥直至旧令牌和缓存均已过期。
5. [签发服务](backend/src/main/java/com/cayleywcs/auth/JwtService.java)写入 `iss=cayley-wcs`、`aud=wcs-admin`、`token_use=access`、`jti`、`sid`、`iat`、`exp` 和本地用户、租户、角色。RSA 使用字符串 `sub` 与数值 `user_id` 一一对应。[前端会话](frontend/src/store/auth.ts)用相同的租户和用户编号定位本地工程分区，跨标签刷新还须匹配浏览器 sid。[授权服务](backend/src/main/java/com/cayleywcs/auth/AuthService.java)继续复核 Redis 和账号版本。RS256 节点对 HS 换出的监控授权另设兼容截止上限，早期节点已签发的票据也要重新检查窗口。

离线验证可在 `backend/` 运行 `mvn "-Dtest=BusinessJwtKeysTest,JwksControllerTest,RefreshTokenStageTest,BrowserAuthIntegrationTest,RsaBrowserAuthIntegrationTest" test`。覆盖[密钥边界](backend/src/test/java/com/cayleywcs/auth/BusinessJwtKeysTest.java)、[公钥发现](backend/src/test/java/com/cayleywcs/auth/JwksControllerTest.java)、[跨实例刷新与撤销](backend/src/test/java/com/cayleywcs/auth/RefreshTokenStageTest.java)及 [RSA 浏览器会话](backend/src/test/java/com/cayleywcs/auth/RsaBrowserAuthIntegrationTest.java)。[临时测试密钥](backend/src/test/java/com/cayleywcs/auth/WcsTestKeys.java)由测试独立生成。前端在 `frontend/` 运行 `node --experimental-strip-types --test tests/auth-session.test.mjs tests/web-auth-client.test.mjs` 检查工程分区及续签后的请求次数。

## 本地密码登录限流

[AuthService](backend/src/main/java/com/cayleywcs/auth/AuthService.java)先检查站点是否允许密码登录，再查询账号。[PasswordAttempts](backend/src/main/java/com/cayleywcs/auth/PasswordAttempts.java)在校验密码前向共享 Redis 预留一次尝试。`POST /login` 和 `POST /auth/v2/login` 共用同一组额度，按租户和用户 ID 识别账号。用工号、用户名或不同服务节点登录均计入该账号。查不到账号时也计失败，使用规范化名称的有限数量摘要分组，与已识别的账号隔离。

每个账号在最近 60 秒内最多允许 5 次失败或正在校验的尝试。成功只移除本次记录。普通密码错误仍按各自原协议返回。单点登录、令牌刷新和应用换证不占用该额度。

| 场景 | [HTTP 响应](backend/src/main/java/com/cayleywcs/common/exception/GlobalExceptionHandler.java) | 客户端处理 |
| --- | --- | --- |
| 额度已满 | HTTP 429，`code=429`、`errorMessage=login_rate_limited` | 等待 `Retry-After` 指示的秒数再试 |
| 限流存储不可用或确认失败 | HTTP 503，`code=503`、`errorMessage=login_rate_unavailable` | 待服务恢复后再试 |

两种拒绝均返回 `Cache-Control: no-store`、`isSuccess=false`、`data=null`，不创建会话或下发 Cookie。所有副本须连接同一 Redis。离线测试可在 `backend/` 运行 `mvn "-Dtest=PasswordAttemptsTest,SsoAccessIntegrationTest" test`，核对[额度逻辑](backend/src/test/java/com/cayleywcs/auth/PasswordAttemptsTest.java)以及[两种登录协议的拒绝响应和模式优先级](backend/src/test/java/com/cayleywcs/auth/SsoAccessIntegrationTest.java)。[测试用内存替身](backend/src/test/java/com/cayleywcs/auth/PasswordAttemptFixture.java)只在测试目录使用。

## 用户登录模式与 Keycloak 审批

[运行时策略](backend/src/main/java/com/cayleywcs/auth/LoginPolicy.java)由后端启动时读取。[同一 Compose](docker-compose.yml) 通过环境传入，保持独立部署能力。管理员登录模式与 JWT 签名算法、应用凭据、前端 V2 构建开关分别配置。旧接口之外没有独立的 WCS 自助注册入口。

| `AUTH_MODE` | 本地登录及续签 | Keycloak 登录及续签 |
| --- | --- | --- |
| `LOCAL`（版本 1 未指定模式时默认） | 允许 | 关闭 |
| `HYBRID` | 允许 | 仅已审批绑定的启用账号 |
| `SSO_ONLY` | 禁止，包括旧本地令牌和监控授权 | 仅已审批绑定的启用账号 |

显式空值、未知模式及相互冲突的旧设置会阻止启动。后两种模式使用 `KEYCLOAK_ISSUER_URI`（HTTPS 且路径以 `/realms/<realm>` 结尾）、`KEYCLOAK_CLIENT_ID`（公开客户端）、`KEYCLOAK_REDIRECT_URI`（精确注册的 HTTPS 回调地址）、`CAYLEYWCS_BROWSER_ORIGIN`（与回调同源）。`KEYCLOAK_TENANT_ID` 默认为 1，固定本次部署允许绑定的租户。旧 `CAYLEYWCS_KEYCLOAK_ENABLED` 和 `CAYLEYWCS_KEYCLOAK_ISSUER_URI` 只供迁移兼容，已迁移节点保持两项均未设置。协议要求可信 HTTPS 入口、专用共享 Redis 和共享 WCS 数据库。

### 策略版本与多实例切换

- [部署模板](.env.example)的 `AUTH_POLICY_VERSION` 首次默认为 `1`，只接受 1 至 9007199254740991 的十进制正整数，禁止空值、符号和前导零。版本大于 1 时必须显式填写 `AUTH_MODE`。Compose 将这两项原样传给后端，只有缺失才采用默认值。
- [策略表 V4](backend/src/main/resources/db/migration/V4__wcs_login_policy.sql)预置唯一记录。[登录策略服务](backend/src/main/java/com/cayleywcs/auth/LoginPolicyLedger.java)在启动时锁定该行。同版本的所有节点必须使用相同模式和启用中的 SSO 绑定。切换模式、修改启用的签发者、客户端、回调地址或租户以及回退配置时，版本都要在数据库当前版本上加 1。相同配置可同版本重启，也可推进一个版本。跳号、倒退、同版本冲突、记录丢失或损坏都会阻止启动，勿手工重建或重置记录。
- 首次升级先完成数据库备份和全部节点更新，再切换策略。切换时先将旧节点从入口摘除，首个新节点激活版本后旧节点无法访问和续签，旧节点的 `POST /auth/options` 返回 503。使用 `/auth/options` 核对模式后再恢复流量。策略读取故障同样会拒绝认证并返回 503，已签发会话仍可按原流程注销。
- 例如依次使用 `LOCAL/1 → HYBRID/2 → SSO_ONLY/3 → HYBRID/4`。切到第 3 版会永久废止之前的本地登录，切回第 4 版也必须重新输入密码。持续启用且绑定不变的 SSO 会话保留。禁用 SSO 或改变其绑定后，恢复原配置也需要重新授权登录。审批记录与业务角色仍由 WCS 管理。
- [签名与会话摘要](backend/src/main/java/com/cayleywcs/auth/JwtService.java)将本地登录代号加入服务端 HMAC，初始代号 0 保留旧格式。经典登录、V2 刷新及重试、业务访问、[待兑换监控票据](backend/src/main/java/com/cayleywcs/monitor/MonitorWsTickets.java)和[已有连接](backend/src/main/java/com/cayleywcs/monitor/MonitorWebSocketHandler.java)都会复核原会话。无 `sid` 兼容令牌还要求代号为 0 并符合原兼容时限。SSO 单独校验站点指纹与成员版本。

### 登录交付的离线预检

从 `backend/` 用 Java 25 运行 `mvn package` 生成 `target/cayleywcs-backend-0.1.0-SNAPSHOT.jar`。使用与本次发布一致的代码和配置，在可以读取实际密钥目录的 Compose 宿主机调用 `java -jar target/cayleywcs-backend-0.1.0-SNAPSHOT.jar check-login-release`。[后端入口](backend/src/main/java/com/cayleywcs/CayleyWcsApplication.java)在启动 Spring、Flyway 或数据连接前分派到[预检命令](backend/src/main/java/com/cayleywcs/auth/LoginReleaseCheck.java)。

- 标准输入为单份严格 UTF-8 JSON，最多 8 MiB，顶层只含 `service`、`model` 和 `previous`。WCS 的 `service` 固定为 `backend`，`model` 为仓根 `docker compose --profile full config --format json` 的完整 JSON 对象。渲染数据可能含凭据，仅通过受控管道传输，勿保存到仓库或日志。命令不会从当前进程环境或 JVM 参数补齐配置。
- 首次安装显式传入 `previous: null`。已运行的系统从 WCS 数据库读取当前已生效的 `policy_version`、`auth_mode`、`binding_hash`、`local_epoch` 和 `sso_epoch` 组成对象。缺失上次记录不能当作首装。预检按相同版本规则计算下一条记录，成功仅向标准输出写一行包含这五个字段的候选 JSON。失败退出码 2，标准错误只包含固定诊断。
- 管理员签名算法均需要独立的随机 `CAYLEYWCS_JWT_SECRET`。交付校验拒绝开发占位、空白、少于 32 个 UTF-8 字节和明显低复杂度的值。RSA 模式只从映射到 `/run/cayleywcs-jwt` 的唯一只读宿主目录读取签名材料，并校验公钥集、活动密钥对及兼容窗口。预检采用后端实际浏览器来源约束，启用前端 V2 时也须配置 HTTPS 来源。
- 命令不会写入策略表、发布服务或验证网络可用性。预检后保持 Compose 模型、挂载内容和配置来源一致，避免另加覆盖登录配置的启动参数。正式启动仍会在数据库事务中重新核验策略，完成后以实际生效记录为准。运行 `mvn "-Dtest=LoginReleaseCheckTest" test` 可执行[交付预检单测](backend/src/test/java/com/cayleywcs/auth/LoginReleaseCheckTest.java)。

### 接入与审批流程

1. 初次升级先运行 [Flyway V3](backend/src/main/resources/db/migration/V3__wcs_sso_members.sql) 和 V4，再以 `LOCAL` 启动全部节点。默认开启 Flyway 的服务会自动迁移。[独立安装器](backend/src/main/java/com/cayleywcs/install/FirstInstallMain.java)仍先创建 V1 基线，关闭自动迁移时须用原安装身份执行 `--migrate`，再以运行身份启动。[启动检查](backend/src/main/java/com/cayleywcs/install/DatabaseV1.java)验证迁移历史、策略列和单行记录。独立运行账号对 `wcs_login_policy` 只需要 SELECT 和 UPDATE 权限，支持启动事务加行锁。[管理员与登录接口](backend/src/main/java/com/cayleywcs/auth/SsoController.java)均使用精确 POST、JSON、无查询参数。匿名 `/auth/options` 提交 `{}` 返回 `data.mode`、`data.local` 和 `data.sso`。接口设置 `Cache-Control: no-store`。
2. 先切换到 `HYBRID`。具备 OIDC 回调能力的同源客户端向 `/auth/sso/start` 提交 `{}`，使用响应的 `data.authorization_url` 发起授权。回调后向 `/auth/sso/complete` 仅提交 `iss`、`code`、`state`。两次都使用同一份随机 32 位小写十六进制 `X-Session-Request` 和精确的 `Origin`，不带 Bearer 或 `X-Session-Sid`。[OIDC 服务](backend/src/main/java/com/cayleywcs/auth/OidcLogin.java)执行授权码交换、PKCE S256、一次性状态和身份验签。授权尝试有效期 5 分钟。代理和回调站点应避免记录含授权码的查询串。
3. 首次回调只写入[本地待审批成员](backend/src/main/java/com/cayleywcs/auth/SsoMemberships.java)，身份按租户、签发者和外部 subject 唯一。只返回 `data.status=PENDING`，不签发 WCS JWT 或刷新 Cookie。外部用户名仅供核对，不能自动关联同名 WCS 用户。
4. 管理员从可信内网直连后端，携带本租户有效 WCS 管理员 Bearer。先确保目标 WCS 用户及角色均已启用，再核实外部身份与人员归属。通过 `POST /auth/sso/members` 提交 `{}` 取得数组，选取 `id` 与 `version`。向 `POST /auth/sso/bind` 提交 `{ "id": 1, "version": 1, "user_id": 29 }` 完成显式绑定。示例中的编号应替换为实际值。每个账号只能有一个有效绑定。重复、版本冲突或目标账号不可用返回 409。越权返回 403。[站点反代](frontend/docker/nginx/default.conf.template)屏蔽三条审批路径。部署时也要将其排除在网关公开路由之外，并将 WCS 后端端口限制在可信网络。
5. 审批成功后重新发起 SSO，WCS 按本地授权签发 V2 会话。先验证至少一个已绑定管理员能够登录和管理成员，再切到 `SSO_ONLY`。此时拒绝本地旧登录、V2 密码登录和本地刷新，保留会话注销能力。切换前确认站点已部署支持运行时登录选项和回调的新页面。
6. 管理员可以向 `POST /auth/sso/disable` 提交当前 `id` 和 `version` 停用待审批或已绑定的成员，释放原账号绑定。拒绝或停用后该成员不能继续统一登录。管理员可核对身份后，向 `POST /auth/sso/bind` 提交停用记录的最新 `id`、`version` 和手工选定的 `user_id` 重新授权。已绑定成员须先停用才可更换账号。每次决策都会推进版本，重新绑定原账号也需要重新登录，旧会话、刷新凭据和监控授权不会恢复。[浏览器会话](backend/src/main/java/com/cayleywcs/auth/BrowserSessions.java)只在服务端保存成员版本、Keycloak 会话标识和站点指纹。缺少来源的旧会话按本地处理。[授权检查](backend/src/main/java/com/cayleywcs/auth/AuthService.java)在读取、续签及监控复核时检查模式、站点、当前绑定和本地账号角色版本。停用绑定后原会话不能继续访问。应用令牌和开放接口保持原协议。

在 `backend/` 运行 `mvn "-Dtest=LoginPolicyTest,LoginPolicyLedgerTest,DatabaseLoginSchemaTest,OidcLoginTest,SsoAccessIntegrationTest,MonitorTicketStageTest" test` 可验证[策略版本及代号](backend/src/test/java/com/cayleywcs/auth/LoginPolicyLedgerTest.java)、[启动结构检查](backend/src/test/java/com/cayleywcs/install/DatabaseLoginSchemaTest.java)、[监控票据](backend/src/test/java/com/cayleywcs/monitor/MonitorTicketStageTest.java)、[模式与兼容配置](backend/src/test/java/com/cayleywcs/auth/LoginPolicyTest.java)、[OIDC 协议](backend/src/test/java/com/cayleywcs/auth/OidcLoginTest.java)、[审批、并发冲突和会话隔离](backend/src/test/java/com/cayleywcs/auth/SsoAccessIntegrationTest.java)。定向测试使用临时内存库及模拟身份源。[H2 测试迁移](backend/src/test/java/db/h2/V4__wcs_h2_test_policy.java)复用 V4 SQL，仅供测试。真实 Keycloak、PostgreSQL 和网关联调单独执行。

### 单系统退出与 Keycloak 全局退出

**后台通知专用入口**　[LogoutTransport](backend/src/main/java/com/cayleywcs/auth/LogoutTransport.java) 默认关闭额外监听，普通业务和管理连接器均拒绝 `/auth/sso/backchannel-logout`。未启用回通不影响本地登录。启用时设置 `SSO_LOGOUT_TLS_PORT`、`SSO_LOGOUT_TLS_ADDRESS`（默认为回环地址，跨容器须绑定可达的私网地址）及 `SSO_LOGOUT_TLS_DIRECTORY`（只读私有目录的绝对路径）。目录内提供含本站证书及私钥的 `server.p12`、仅信任回通客户端 CA 的 `relay-ca.p12` 和两库共用的口令文件 `store.pass`。证书 SAN 需匹配网关访问的内网主机名。不得提交这些文件。缺失材料时禁止以明文替代。

专用连接器只允许无查询参数的 `POST /auth/sso/backchannel-logout`。要求客户端证书链可信，叶证书仅含客户端认证用途，主体为 `CN=cayley-apisix-logout`。由 APISIX 校验本站服务证书，本站继续校验退出事件签名。升级旧站点时先准备证书及专用网络，按节点摘流并验证新端口、普通端口拒绝和真实回通，再移除旧入口。回退前确认接收方版本匹配。见 [入口测试](backend/src/test/java/com/cayleywcs/auth/LogoutTransportTest.java)。


- 右上角“退出”只撤销当前 WCS 登录。通过 SSO 登录时，[工作台](frontend/src/layout/MainLayout.vue)另显示“退出全部系统”。[浏览器会话](backend/src/main/java/com/cayleywcs/auth/BrowserSessions.java)在 SSO 登录与刷新时返回 `data.auth_source = "SSO"`。[页面状态](frontend/src/store/auth.ts)仅用当前 WCS 会话识别按钮可见性，不保存 Keycloak 会话标识或令牌。
- 用户在[工作台](frontend/src/layout/MainLayout.vue)确认退出本次单点登录后，[页面客户端](frontend/src/api/client.ts)通过[浏览器会话模块](frontend/src/browser-session.ts)和单系统退出共用跨标签页排他锁，向 `POST /auth/sso/logout` 只提交 `{}`。同源 HTTPS 代理须保留两枚 WCS Cookie、`Origin`、`X-Session-Request`、`X-Session-Sid` 以及响应的两条 `Set-Cookie`，禁止发送 Bearer。[控制器](backend/src/main/java/com/cayleywcs/auth/SsoController.java)核对当前刷新凭据摘要、设备、会话所属身份、登录策略、账号与角色版本。密码会话返回 403，并保留原登录。
- SSO 登录成功时，后端使用高熵设备 Cookie 派生独立的 AES-GCM 密钥，加密已验证的 Keycloak ID Token。密文只写入当前 Redis 会话，绑定 WCS 会话、租户、用户、成员版本、站点和 Keycloak 会话。续签和活跃更新保留密文。退出时，WCS 先按发行者和会话标识撤销本系统同组登录，再向配置的 Keycloak `/protocol/openid-connect/logout` 发起限时 5 秒的表单 POST，只发送 `client_id`、`id_token_hint` 和 `post_logout_redirect_uri`。为 `wcs-web` 登记准确的站点源加 `/wcs/` 作为退出回跳地址。服务器不转发浏览器 Cookie、不跟随重定向。浏览器不会取得 ID Token 或跳转到 Keycloak。不得记录请求正文。
- 只有收到同一发行者和会话的已验签回通，WCS 才返回 `data.status = "NOTIFIED"`，其他应用的处理结果仍以各自回通为准。旧会话没有密文、无法安全解密、Keycloak 不可达或本次请求未收到匹配回通时返回 `LOCAL_ONLY`。[登录页](frontend/src/views/LoginView.vue)提示用户逐一确认其他系统是否已退出。两种结果都清除本次登录的两枚 Cookie 并禁止缓存。本地认证存储异常返回 503，不推断远端结果。
- 在 Keycloak 客户端上启用 Backchannel logout session required，退出通知地址指向 APISIX 私有入口，由网关转交 WCS 专用 `POST /auth/sso/backchannel-logout`。网关和普通站点均不得对外转发该路径。[站点代理](frontend/docker/nginx/default.conf.template)返回 404。内部通知仅接受 `application/x-www-form-urlencoded` 和单个 `logout_token`，不得记录请求正文。[OIDC 校验](backend/src/main/java/com/cayleywcs/auth/OidcLogin.java)从配置的发行者读取公钥，要求 RS256、本客户端单一受众、有效会话和事件标识、标准退出事件且无 nonce。签发时间最多过去 5 分钟或未来 30 秒，若有到期时间则必须有效。有效及重复通知均返回 200，非法通知返回 400，依赖不可用返回 503，禁用 SSO 返回 404。
- 同一 WCS 集群共享 Redis。撤销标记按发行者和 Keycloak 会话标识的 SHA-256 摘要区分，保留 30 天另加 1 小时时钟余量。[授权检查](backend/src/main/java/com/cayleywcs/auth/AuthService.java)阻止该会话重新签发、刷新、访问和复用监控票据。[监控 WebSocket](backend/src/main/java/com/cayleywcs/monitor/MonitorWebSocketHandler.java)在广播前和每 500 毫秒复查，拒绝或无法确认时关闭连接。不同单点登录会话、本地密码登录和应用凭据不受该撤销标记影响。
- [签名与时间测试](backend/src/test/java/com/cayleywcs/auth/OidcLoginTest.java)、[回通及跨节点撤销](backend/src/test/java/com/cayleywcs/auth/SsoAccessIntegrationTest.java)、[跨标签页互斥](frontend/tests/browser-session.test.mjs)、[页面退出测试](frontend/tests/web-auth-client.test.mjs)、[提示文案](frontend/tests/login-flow.test.mjs)、[普通站点隔离测试](frontend/tests/nginx-auth.test.mjs)记录预期行为。

### 受信管理站点

[默认 HTML](frontend/index.html)不包含管理标记。仅由运维在内网 HTTPS 管理站点的专用 HTML `<head>` 内加入 `<meta name="cayley-sso-management" content="enabled">`。不要把这一版 HTML 放入公开站点缓存。站点 API 必须与页面同源。V2 登录还需与后端的 `CAYLEYWCS_BROWSER_ORIGIN` 一致，统一登录回调也要回到同一受信页面。网关和普通 Nginx 保持原来的管理接口封锁，管理站点须单独限制网络访问，并仅把上述三条精确 POST 管理路径转发给 WCS 私网后端。采用 `VITE_BASE_API=/api/wcs` 时，管理站点去掉请求路径中的 `/api/wcs` 前缀再转发。

[顶部工具栏](frontend/src/layout/MainLayout.vue)在管理站点且[当前会话](frontend/src/store/auth.ts)的 WCS 角色为 `admin` 时显示“SSO 成员”。HTML 标记只控制显示。后端独立核验登录策略、会话、租户及管理员角色。登录后点击入口才会加载[成员列表](frontend/src/components/SsoMembers.vue)。确认签发者和外部身份 ID，手填本地用户 ID 后再次确认绑定或重新授权。也可拒绝申请或停用现有绑定。[决策逻辑](frontend/src/store/ssoMembers.ts)使用当前行版本，冲突时清空输入、重读列表，写入结果不确定时不会自动重试。关闭页面或更换登录后，待确认操作和未完成的响应不能用于下一次登录。

在 `frontend/` 运行 `node --experimental-strip-types --test tests/sso-members.test.mjs tests/nginx-auth.test.mjs` 验证[入口条件、决策流程和冲突处理](frontend/tests/sso-members.test.mjs)及[普通反向代理隔离](frontend/tests/nginx-auth.test.mjs)。

## Web V2 浏览器会话（可选）

服务端和 Web 登录开关默认关闭。使用 [Compose](docker-compose.yml) 的 `full` 配置时，`CAYLEYWCS_BROWSER_ORIGIN` 仅传给后端，留空时 V2 接口保持关闭。前端 [Dockerfile](frontend/Dockerfile) 通过同一份 Compose 的构建参数选择密码登录使用经典会话还是 Web V2。统一登录成功后始终使用 Web V2。

为所有实例设置相同的 `CAYLEYWCS_BROWSER_ORIGIN` 可开启[三个 V2 入口](backend/src/main/java/com/cayleywcs/auth/BrowserAuthController.java)。只配置一个 HTTPS 来源，包含协议、主机和可选端口，不带路径或结尾斜线。仅在可信的同源 HTTPS 站点使用。单独核对业务接口和 WebSocket 的 `CAYLEYWCS_ALLOWED_ORIGIN_PATTERNS`。各实例须共享专属 Redis、同一用户库和独立的 WCS 签名密钥。

| POST JSON 路径 | 唯一允许的请求体 | 成功行为 |
| --- | --- | --- |
| `/auth/v2/login` | 只含字符串 `user_name`、`password` | 验证本地账号、密码与有效角色后新建 V2 会话 |
| `/auth/v2/refresh` | `{}` | 校验两枚 Cookie 和最新授权，轮换刷新凭据并签发访问令牌，无需旧访问令牌 |
| `/auth/v2/logout` | `{}` | 撤销该次登录并清除两枚 Cookie，返回 `data=true` |
| `/auth/sso/logout` | `{}` | 仅当前有效 SSO 登录可用，返回 `data.status` 并清除两枚 Cookie |

- 每次请求须提供可信浏览器的 `Origin` 和新生成的 32 位小写十六进制随机 `X-Session-Request`。续签和退出还必须提供一次且仅一次的 `X-Session-Sid`，其值为原访问 JWT 中的 `sid`（46 个字符），服务端会与刷新 Cookie 中的会话标识比对。缺少、重复或不一致均返回 401，防止旧标签页使用新登录的 Cookie 续签或注销其他会话。登录时无需该头。该标识不能单独授权。上表入口拒绝查询参数、`Authorization` 头、额外字段、重复 JSON 字段及正文凭据混用。业务接口和监控取票仍须提供 Bearer。应用身份的 `/system/token` 和 `/open/**` 保持原协议。
- [BrowserSessions](backend/src/main/java/com/cayleywcs/auth/BrowserSessions.java)仅通过 `__Host-wcs-refresh`、`__Host-wcs-device` 两枚 Secure、HttpOnly、SameSite=Strict、Path=/ Cookie 交付刷新和设备凭据。登录与续签的 `data` 返回用户资料、`access_token`、`expire=15`（分钟）、`session_version=2`、`generation`、`idle_expires_at` 和 `absolute_expires_at`（Unix 秒）。响应正文不返回刷新凭据。
- V2 的 `sid` 为 `b2.` 加 43 位 Base64URL 字符。业务鉴权和监控复核共享会话、租户、用户以及账号和角色版本。原 `/refresh-token` 只接收旧 64 位会话，不能续签 V2。原 `/logout` 携带有效 V2 Bearer 可撤销服务端会话，浏览器应优先使用 V2 退出以清除 Cookie。
- 空闲期限 7 天，最长 30 天。仅下表列出的成功人工业务操作可以延长空闲期限。浏览器应合并并发续签。若续签响应丢失，20 秒窗口内用相同请求标识重试可取回同一结果。不同请求标识并发使用上一代凭据返回 409，窗口外返回 401。401 需重新登录，403 表示来源或权限拒绝，503 按 `Retry-After` 稍后重试，禁止自动重发写操作。
- 在 `backend/` 运行 `mvn "-Dtest=BrowserActivityTest,BrowserAuthIntegrationTest,BrowserSessionsTest,RefreshTokenStageTest" test`。参见[计活跃路由及结果判定](backend/src/test/java/com/cayleywcs/auth/BrowserActivityTest.java)、[控制器与过滤链回归](backend/src/test/java/com/cayleywcs/auth/BrowserAuthIntegrationTest.java)和[共享会话回归](backend/src/test/java/com/cayleywcs/auth/BrowserSessionsTest.java)。测试使用离线存储模型，真实 Redis 和代理转发需在独立验证环境另测。

### 哪些操作延长 Web V2 的空闲期

[工作台事件处理](frontend/src/utils/userActivity.ts)只识别浏览器可信点击、提交、变更和非重复 Enter 事件。每次操作最多为一个请求添加 `X-Session-Activity: user`，同一登录才能使用。没有点击后若干秒的通用宽限期。[确认弹窗](frontend/src/utils/confirm.ts)仅向确认后的下一次微任务传递标记。[工程文件读写](frontend/src/views/TaskView.vue)、[绑定匹配](frontend/src/views/BindingDetailView.vue)及[授权校验](frontend/src/views/BindingGrantView.vue)在等待前保留一次性标记，传给最终提交。页面初始化、后续自动加载、定时器和轮询不会继承它。

[服务端判定](backend/src/main/java/com/cayleywcs/auth/BrowserActivity.java)要求原始 `Origin` 唯一且等于 `CAYLEYWCS_BROWSER_ORIGIN`，操作标记和 Bearer 各一份，请求为无查询串的直接 POST，路径与 Spring 实际映射完全一致。代理应透传这两个来源与操作头，不应统一补写。仅 HTTP 200、业务 `isSuccess=true`、`code=200`、结果非空且非布尔 false 的同步响应有资格计入，空列表查询可计入。[JWT 过滤器](backend/src/main/java/com/cayleywcs/auth/JwtAuthenticationFilter.java)在响应正常写完后调用[会话服务](backend/src/main/java/com/cayleywcs/auth/AuthService.java)，复核原 V2 JWT、租户、用户、角色版本和 Redis 会话后更新空闲期限。原业务权限校验不变。提交后若记录活动失败，保留原业务结果，不补发命令。后续请求仍执行原有鉴权。操作标记只能帮助区分工作台请求，持有有效凭据的自定义客户端能够构造该标记，不能用它授予权限或证明真人在场。

| 人工业务 | 服务端覆盖范围和附加条件 |
| --- | --- |
| 应用、协议和点位 | 列表、详情、增删改，应用重置密钥，协议克隆及点位维护 |
| 绑定、字典、故障码、Webhook | 查看绑定和授权、增删改及批量授权，字典类型与项维护，故障码查询维护，订阅和投递记录 |
| 工程、参数、任务 | 工程列表、源码、保存、导入导出，参数查询保存删除，任务列表、任务协议、发布、下架和删除。启动或控制需返回已受理的运行状态，失败或中断不计 |
| 告警、看板、统计 | 历史告警、确认、清除和故障复位，看板字段选择，任务、利用率和告警统计。手动刷新与后台共用的实时状态接口始终排除 |
| 连接、采集、设备配置 | 人工连接或重连需返回 RUNNING，人工关闭、状态设置（质量 good 且无错误）、采集配置、端点列表与保存、连通性测试成功、网关配置和供电登记、历史采集查询 |
| AGV | 人工创建、升级、启用导航、导航受理和核对。发送必须返回 accepted，核对必须明确无需继续确认。只记录当次服务器受理结果，不代表设备已完成动作 |

- 无论客户端是否传标记，实时看板、实时报警、连接状态、程序运行及详情轮询、采集最新值、网关和 AGV 状态轮询、绑定预检、自动配置关联、监控取票、WebSocket 推送与心跳、会话续签、健康检查、应用换证、`/open/**`、模拟器、未知路由均不计入。服务内部定时调度、自动重连、设备通信与回调也不经过该流程。没有发起服务端业务请求的本地编辑、翻页和文件夹操作不计入。
- 验证时可对照字典页初次加载和手动点击“刷新”，二者均请求 `POST /dict/type/list`，只有后者带标记。使用同一会话后续刷新响应的 `idle_expires_at` 判断变化，`absolute_expires_at` 固定。每个成功结果独立判定，多步操作中已完成的服务器写入不随其后本地文件写入失败回滚。

### 桌面端范围

当前仓库提供 [Vue 浏览器工作台](frontend/package.json)，工程目录通过[浏览器本地文件接口](frontend/src/program/localProject.ts)访问，未发现独立桌面客户端或打包入口。后续如用桌面外壳加载工作台，建议沿用同源 HTTPS 站点和独立用户存储分区，先验证 Secure Cookie、Web Locks、退出清理、文件选择和多窗口互斥。原生客户端应另行约定系统浏览器登录和凭据安全存储，不应伪造 Origin、读取 HttpOnly Cookie 或在后台定时保活。

### Web 登录切换和验证

[页面入口](frontend/src/main.ts)首先执行[一次性回调捕获](frontend/src/sso-callback.ts)，在[路由](frontend/src/router/index.ts)读取地址前清除授权查询串，回调凭据只在当前页面内存中交给[浏览器协议模块](frontend/src/browser-session.ts)。[页面元数据](frontend/index.html)把跨页面来源信息限制为来源站点。登录后不会把授权码写入用户存储。

- [登录页](frontend/src/views/LoginView.vue)和[登录状态](frontend/src/store/login.ts)启动时请求同源 `POST /auth/options`。只有 `LOCAL` 和 `HYBRID` 显示密码输入框，只有 `HYBRID` 和 `SSO_ONLY` 显示“统一登录”。选项不可用时仅允许重试获取，禁止自动选择登录方式。
- 收到身份回调时优先完成一次性验证。首次申请停在待审批提示，获批后重新发起统一登录。成功时无论前端密码登录开关如何都使用 Web V2。[请求层](frontend/src/api/client.ts)与[会话存储](frontend/src/store/auth.ts)检查标签页状态、浏览器 sid 及租户和用户编号的一致性，沿用现有本地工程分区和监控票据。
- 将 `KEYCLOAK_REDIRECT_URI` 指向能加载本 SPA 的同源 HTTPS 路径，避免 API 前缀、查询串或哈希路由。建议使用站点的 `/sso/return` 并由站点回退到 SPA 入口。此路径在回调缺失 `state` 或 `iss` 时也会清除残留授权码并拒绝当前尝试。应用以外的代理也需透传回调参数并关闭查询串记录。[内置 Nginx](frontend/docker/nginx/default.conf.template)访问日志只记录规范化路径和请求统计，不包含查询串、原始请求行、请求头及 Referer。Nginx 错误日志不受访问日志格式控制，异常时仍可能附带原始请求，部署时应限制读取并在采集端脱敏。禁止向日志系统导出未脱敏的错误记录。
- 在 `frontend/` 执行 `node --experimental-strip-types --test tests/login-flow.test.mjs tests/web-auth-client.test.mjs tests/nginx-auth.test.mjs` 检查[登录页渲染及模式](frontend/tests/login-flow.test.mjs)、[回调、续签和账号隔离](frontend/tests/web-auth-client.test.mjs)及[站点日志和私网审批规则](frontend/tests/nginx-auth.test.mjs)。代理检查是静态验证。

[配置示例](.env.example)中的三个 `VITE_*` 变量只在前端构建阶段生效。缺省或留空时沿用原值。更新后使用 `docker compose --profile full build frontend` 重建并在部署时替换前端镜像。密码登录的会话格式与运行时登录选项、管理员 JWT 签名模式相互独立。

| 页面接入方式 | `VITE_BROWSER_SESSION_V2` | `VITE_BASE_API` | `VITE_WCS_MONITOR_PATH` |
| --- | --- | --- | --- |
| 缺省独立部署 | `false` | `/api` | `/ws/monitor` |
| 独立 HTTPS 站点的 V2 页面 | `true` | `/api` | `/ws/monitor` |
| 通过同源 HTTPS 网关接入 V2 | `true` | `/api/wcs` | `/api/wcs/ws/monitor` |

网关路径也可搭配旧版登录。部署时须在 HTTPS 入口优先把 `/api/wcs` 和监控升级请求交给网关。内置 [Nginx](frontend/docker/nginx/default.conf.template) 只代理独立部署的 `/api/` 和 `/ws/`，直接将网关前缀交给它会多出一层 `/wcs`。构建时 API 前缀应为以单个斜线开头的同源路径。构建参数会进入公开页面，禁止填入令牌或密钥。[前端构建上下文](frontend/.dockerignore)排除本地环境文件及密钥文件。

- 后端先配置 `CAYLEYWCS_BROWSER_ORIGIN`。在 `frontend/` 构建时仅当 `VITE_BROWSER_SESSION_V2=true`（小写字符串）才对密码登录启用 V2。未配置时密码登录保留旧协议。`VITE_BASE_API` 沿用同源站点后端前缀，默认 `/api`。网关部署按站点设置为 `/api/wcs`，并按上节配置 `VITE_WCS_MONITOR_PATH`。需要 HTTPS、同源请求、可用的浏览器存储和 Web Locks。开启后登录失败会提示原因，禁止自动回退旧登录。
- [登录页](frontend/src/views/LoginView.vue)经[认证入口](frontend/src/api/wcs.ts)和[请求层](frontend/src/api/client.ts)接入[浏览器会话模块](frontend/src/browser-session.ts)。仅在发送受保护请求前发现 V2 访问令牌已到期或剩余不超过 30 秒时按需续签。同一登录的并发请求共享结果，多标签借助 Web Locks 协调轮换。没有定时刷新任务，既有看板轮询可能引发按需续签，但不会延长 7 天空闲期。已经提交的业务请求不会因 401 自动重发。
- [本地状态](frontend/src/store/auth.ts)保留访问令牌和用户名。刷新和设备凭据由浏览器的 HttpOnly Cookie 管理，本地仅额外保存会话和重试标识。构建开关只影响新的密码登录，存量 V2 继续走 V2 续签和退出，旧登录保持原行为。回滚 Web 开关时，后端应在存量 V2 会话过渡结束前继续提供 V2 接口。
- [退出入口](frontend/src/layout/MainLayout.vue)先清理本地登录，再按会话版本远端注销，失败时提示。旧响应不能覆盖新账号或删除另一标签的新登录。401 仅清理对应登录，403、409、依赖故障和网络超时不会清空会话。
- 使用 Node.js 22.19 或兼容版本，在 `frontend/` 执行 `node --experimental-strip-types --test tests/auth-session.test.mjs tests/web-auth-client.test.mjs tests/browser-session.test.mjs`，再运行 `npm run type-check` 与 `npm run build`。[共享会话模块测试](frontend/tests/browser-session.test.mjs)覆盖 Cookie 交互和并发协调，[客户端回归](frontend/tests/web-auth-client.test.mjs)通过本地模拟传输验证真实请求拦截、跨账号隔离、失败保留登录和写操作不重发。真实 Cookie、代理、浏览器多标签行为需在隔离 HTTPS 站点联调。

## 管理员登录与共享会话

[登录服务](backend/src/main/java/com/cayleywcs/auth/AuthService.java)沿用 `POST /login` 和 `POST /refresh-token`。登录提交 `user_name`、`password`。原刷新接口继续要求有效的 `accessToken` 与配套的 `refreshToken`，成功后 `data` 为新 JWT 字符串。访问令牌过期后此接口仍需重新登录。旧会话的[退出入口](frontend/src/layout/MainLayout.vue)调用 `POST /logout`，携带当前 Bearer 与空 JSON 对象，撤销该次登录。其他设备的登录独立保留。[请求层](frontend/src/api/client.ts)只在当前会话未认证时清理本地登录，权限不足的 403 保持登录。

- [JWT](backend/src/main/java/com/cayleywcs/auth/JwtService.java)为新登录写入稳定的 `sid` 并校验签发方、受众、用途和到期时间。[会话存储](backend/src/main/java/com/cayleywcs/auth/RefreshTokenStore.java)按租户、用户和 `sid` 分键，保存刷新凭据摘要、版本及固定截止时间。共享 Redis 缺值时拒绝，不使用实例本地副本。身份存储故障通过 [503 响应](backend/src/main/java/com/cayleywcs/auth/SessionUnavailableException.java)提示稍后重试。
- [认证过滤器](backend/src/main/java/com/cayleywcs/auth/JwtAuthenticationFilter.java)在受保护的请求中验证当前会话。[账号查询](backend/src/main/java/com/cayleywcs/system/mapper/UserMapper.java)按 PostgreSQL 的用户与角色行版本复核授权，停用、改密、角色变更或相关数据重写后需重新登录。独立应用换证和 `/open/**` 保持原应用协议。
- 升级前确保各实例共享专用 Redis，并通过私有环境配置同一套 WCS 专用签名密钥。旧无 `sid` 令牌默认失效。如需过渡，需使用长度至少 32 字节的独立非占位密钥，并显式向 Java 后端传入 `CAYLEYWCS_AUTH_LEGACY_ACCESS_UNTIL` 为短期截止 Unix 秒，仅允许旧格式令牌在原有效期及兼容窗口内访问普通业务，不能续签或远程注销。新令牌认证失败不回退到旧协议。
- 在 `backend/` 执行 `mvn "-Dtest=RefreshTokenStageTest" test`。该[双节点模拟](backend/src/test/java/com/cayleywcs/auth/RefreshTokenStageTest.java)验证凭据隔离、退出与撤销、依赖故障和轮换的条件写入。轮换仅提供内部实现，旧客户端未启用。
- [双节点数据库集成测试](backend/src/test/java/com/cayleywcs/auth/RefreshTokenDatabaseIT.java)仅通过 `mvn "-Dtest=RefreshTokenDatabaseIT" test` 显式运行。两个服务实例在同一 JVM 中分别建立 MyBatis-Plus 和 Lettuce 连接，验证 PostgreSQL 行版本、账号与角色停启、改密、跨节点退出、Redis 过期与删除、连接中断和命令报错。两个节点读完同一版本后再同时执行真实 Lua 脚本，断言只有一方能更新且 TTL 不延长。测试不启动 HTTP 服务、后台调度和设备适配器。
- 仅使用本轮新建、独立网络、内存盘的 PostgreSQL 17 与 Redis 7.4 临时容器。将 `CAYLEYWCS_AUTH_IT_FILE` 指向仓库外的一次性 JSON 文件。`user` 和 `database` 均为 `wcs_auth_test`，允许创建随机测试库。两端仅映射 `127.0.0.1` 的不同随机高端口 `pgPort`、`redisPort`（均大于 10000），`password` 和 `redisPassword` 为分别生成的至少 32 字符随机密码，`redisRunId` 取自本轮 Redis 的 `INFO server`。测试在新库运行 Flyway，校验 Redis 实例标识后才写会话。结束或失败都须销毁本轮容器、网络及参数文件，禁止复用现有服务。
- 在 `frontend/` 执行 `node --experimental-strip-types --test tests/auth-session.test.mjs`，验证[会话失效处理](frontend/tests/auth-session.test.mjs)不会误清其他登录，再执行 `npm run type-check` 与 `npm run build`。

## 登录策略交付与摘流

[本仓交付工具](scripts/login_release.py)独立运行，使用 Python 3.10+、Java 25、Docker Compose v2 和本仓构建的后端 JAR，无须安装网关。选择独立项目名，私有环境文件写成逐行 `KEY=value`，不使用引号、变量展开、重复键或行末注释。显式设置独立随机的 `CAYLEYWCS_JWT_SECRET`。不要记录配置全文或发布审批摘要。

1. 使用 `check` 离线校验，配合 `--initial` 或 `--previous` 指定上一版五字段 JSON 文件（`policy_version`、`auth_mode`、`binding_hash`、`local_epoch`、`sso_epoch`）。仅离线模式接受文件形式的历史。
2. 使用 `plan` 从现有 PostgreSQL 本地套接字只读查询已生效策略，检查卷、连接、签名与候选版本。目标模式为 `SSO_ONLY` 时，`plan` 与 `apply` 还会核对 `wcs_sso_member` 中当前租户至少存在一名状态为 `BOUND` 且关联本地有效 `admin` 角色账号的成员，未满足时以 `missing_bound_sso_admin` 拒绝切换，防止最后一名可用管理员被锁死。已有服务不可传入自定义历史。全新空环境才可加 `--initial`。尚无策略表的旧库需先按升级流程处理。检查输出的策略与目标，保留本次 `approval`。
3. 使用同一输入、同一构建和 `apply --approval`。默认先构建镜像，再以无网络和只读方式运行镜像内的登录预检，确认策略与宿主机预检一致。校验失败时不停止原实例。旧服务的 PostgreSQL 或 Redis 连接变化须单独迁移。恢复本地入口须显式加 `--restore-local`，更换共享密钥还需 `--rotate-secret`。
4. 独立部署选择 `--standalone`，先停本地前端并安排维护窗口。已有上游改用 `--ingress-hook` 指定可信摘流程序绝对路径。程序从标准输入接收包含 `action/project/target/container` 的 JSON，完成 `drain` 或 `restore` 后以相同字段和布尔值 `ok=true` 响应。只有健康状态和策略回读通过后才恢复入口。已经摘流的异常发布须人工确认服务、数据库和策略状态，禁止自动降级。

仅切换运行时登录策略时，可以在本仓 Python 发布入口的 `plan` 和 `apply` 同时追加 `--reuse-running-images`。此选项只用于已有实例，跳过镜像构建，从当前容器读取镜像 ID 并绑定审批。先核对 `plan` 中的 `images` 与已验证的交付物，确认当前前端已包含目标模式需要的登录能力。分体部署锁定前后端，一体部署锁定单一镜像。仍会重建应用容器，执行镜像内预检、摘流和发布后核对，不拉取镜像。首次安装、预置库首次启动和离线检查不可使用。涉及源码或前端构建参数变化时使用默认构建流程。

以下示例用于独立部署的版本 2，实际参数取决于本地已生效记录。首次使用前准备好变量并核对项目名。

```powershell
$ReleaseArgs = @('--target','wcs','--project',$Project,'--env-file',$PrivateEnv,'--jar',$Jar,'--mode','HYBRID','--version','2','--standalone')
python -B scripts/login_release.py plan @ReleaseArgs
# 核对候选版本后，使用同一计划返回的审批摘要
python -B scripts/login_release.py apply @ReleaseArgs --approval $Approval
```

使用 `full` 模式。保留现有数据库和 Redis。历史专项部署脚本和直接运行 Compose 不具备此项保护，不用于本轮登录策略发布。

## APISIX 私网会话复核

[GatewaySessionTransport](backend/src/main/java/com/cayleywcs/auth/GatewaySessionTransport.java) 在独立 Tomcat 连接器上要求双向 TLS，默认关闭。本地独立登录不依赖该连接器或网关。仅在专用内网设置 `GATEWAY_SESSION_TLS_PORT`、`GATEWAY_SESSION_TLS_ADDRESS` 和 `GATEWAY_SESSION_TLS_DIRECTORY`。目录使用绝对路径，提供只读 `server.p12`、`relay-ca.p12`、`store.pass`。为会话查询单独签发服务器和客户端凭据，签发机构和密钥与 SSO 登出链路隔离。客户端证书限定 `CN=cayley-apisix-session` 及客户端认证用途，网关核对服务端主机名。

该连接器只接收 GET `/.well-known/jwks.json` 与 POST `/_cayley/session/active`，后者仅接受无正文、无 Cookie 的单个业务 Bearer。[GatewaySessionVerifier](backend/src/main/java/com/cayleywcs/auth/GatewaySessionVerifier.java) 复用本地 RS256 认证和会话状态。活动会话返回 204，失效 401，策略不允许 403，依赖不可用 503。查询不刷新登录或续期，旧授权失效时沿用业务端的安全撤销逻辑。实际业务请求仍校验权限。不要在公共网关发布会话查询地址。

离线测试见 [连接器限制](backend/src/test/java/com/cayleywcs/auth/GatewaySessionTransportTest.java) 和 [会话校验](backend/src/test/java/com/cayleywcs/auth/GatewaySessionVerifierTest.java)。三系统联测使用网关仓 `scripts/verification_stack.py --run --wms-identity --session-guard` 和三份验证 JAR。仅在临时网络运行。

## 签名密钥事件与强制重新认证

本系统可在保持登录模式和身份绑定不变时，让此前发出的人员凭据失效。使用 [登录发布脚本](scripts/login_release.py)、[Compose 配置](docker-compose.yml) 与 [发布预检](backend/src/main/java/com/cayleywcs/auth/LoginReleaseCheck.java) 核对候选。

- 日常发布省略 `AUTH_REAUTH_VERSION` 或设为 `0`。普通换钥先发布新公钥，再切换签名，保留旧公钥直到最后一张旧令牌的有效期与允许时钟偏差都过去。
- 旧签名密钥泄露时，先在可信入口停信对应密钥并隔离仍接受该密钥的节点。备好仅信任新钥的签名材料。在下一次单独发布中显式保持原 `AUTH_MODE` 和身份提供方绑定，将 `AUTH_POLICY_VERSION` 提高一版，并将 `AUTH_REAUTH_VERSION` 设为该新版本号。首次安装、跳版、同时切换模式或修改绑定会被拒绝。
- [登录策略](backend/src/main/java/com/cayleywcs/auth/LoginPolicy.java)和[持久化账本](backend/src/main/java/com/cayleywcs/auth/LoginPolicyLedger.java)在同一事务推进本地与 SSO 会话代次。已生效的同版副本重复启动不会再次清退。该系统此前的人员登录和刷新链需重新认证，含新钥签发的旧会话。此操作不清除机器凭据，不销毁身份提供方自己的会话。SSO 还需在身份提供方撤销相应会话或强制重新验证身份。
- 后续正常发布恢复标记为 `0`，保留已推进的代次和新钥。回退应用不得还原旧公钥或降低策略版本。运行 [账本测试](backend/src/test/java/com/cayleywcs/auth/LoginPolicyLedgerTest.java)和[发布预检测试](backend/src/test/java/com/cayleywcs/auth/LoginReleaseCheckTest.java)，上线前另验跨节点读取、续签、重新登录和机器互调。
