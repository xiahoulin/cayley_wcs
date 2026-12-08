# CayleyWCS — 仓库控制系统

凯利智飞 WCS（Warehouse Control System），定位于 **WMS（上位业务）↔ 设备（下位 PLC/堆垛机/输送线等）** 之间，负责多协议设备通讯、连接治理、任务调度与实时监控。架构对齐 [CayleyWMS](../cayley_wms/)。

> 设计与里程碑详见计划：`C:\Users\<user>\.claude\plans\wcs-1-java-spring-wms-opc-mossy-hinton.md`（或团队内同步副本）。

本地 `tmp/` 中的资料解析结果及临时工具依赖不入库；文档图片、字体（包括 WOFF2）由 Git LFS 管理，克隆后使用 `git lfs pull` 获取资源。

## 生产首装（PostgreSQL 17，Flyway V1）

在发布包内构建 WCS 后端 JAR。打包器的 [存储准备脚本](../cayley_robot_package/cayley_web_packager/scripts/first-install/prepare_storage.py) 生成专属卷、Compose 项目名和安装 UUID。Compose 先加载本项目基础文件，再依次加载 [WCS 生产配置](../cayley_robot_package/cayley_web_packager/scripts/first-install/wcs/compose.production.yml) 和存储脚本生成的 `storage.compose.yml`，所有后续 Compose 命令复用同一项目名与文件列表。先只启动 `postgres redis`，待存储检查通过后再执行首装。新 PostgreSQL 集群初始化维护库 `postgres`，启用 TCP SCRAM 认证。生产覆盖文件禁用模拟器及业务进程内 Flyway。

准备独立的安装库账号（`CAYLEYWCS_INSTALL_DB_USER`，默认 `postgres`，可建库建角色）、运行库账号（`CAYLEYWCS_DB_USER`，默认 `cayleywcs_runtime`）和现场管理员。安装、运行库口令由私有部署环境的 `CAYLEYWCS_INSTALL_DB_PASSWORD`、`CAYLEYWCS_DB_PASSWORD` 注入，后端另需独立的 `CAYLEYWCS_JWT_SECRET`。已有运行角色必须可登录且无角色成员关系或特权；新建运行角色的口令最少 12 个字符。现场管理员口令使用隐藏输入或标准输入的一行，至少 12 个字符，最多 72 个 UTF-8 字节，独立加盐 BCrypt 存储。[登录校验](backend/src/main/java/com/cayleywcs/auth/PasswordService.java) · [登录表单](frontend/src/views/LoginView.vue)

从 WCS 目录执行以下命令，将尖括号替换为发布配置中的值。自定义库名时同步设置 Compose 的 `CAYLEYWCS_DB_NAME`。使用加固 JAR 时，镜像需包含对应架构和版本的 guard，并传入 `--guard`。

```text
python ../cayley_robot_package/cayley_web_packager/scripts/first-install/wcs/install.py --postgres-container <容器> --java-image <本机镜像> --jar <发布JAR> --database <新库名> --install-id <存储UUID> --admin-login <现场账号>
```

[独立迁移入口](backend/src/main/java/com/cayleywcs/install/FirstInstallMain.java) 在私有随机临时库单独运行 Flyway，然后依据[生产基线](backend/src/main/java/com/cayleywcs/install/FirstInstallBaseline.java)核对 PostgreSQL V1、管理域和[逐值字典](backend/src/main/resources/first-install/wcs-v1-dictionary.tsv)。直接注册一个 `tenant_id=1` 管理员并核对权限，最后事务更名发布。数据库所有者、安装 UUID、目标库和运行角色匹配时重跑只读退出；其他同名数据库（含空库）均拒绝。看到 `WCS_FIRST_INSTALL_OK` 或 `WCS_ALREADY_INITIALIZED` 后才启动 `--profile full` 的前后端。运行账号仅获业务 DML 及序列权限，安装身份与迁移历史只读。后续升级需由库所有者单独执行 Flyway 并向运行账号授予新增业务对象权限。

临时库名以 `cayley_wcs_new_` 开头。安装抛错会回收本次创建的临时库，断电时可能残留。管理员可从维护库查询 `pg_database` 的 `datname`、`pg_get_userbyid(datdba)` 和 `shobj_description(oid,'pg_database')`，将 `staging` 标记里的安装 UUID、目标库及运行角色与部署记录核对。重试会新建临时库，已发布目标不参与清理；失去标记的库应保留供人工核对。

[隔离验收](../cayley_robot_package/cayley_web_packager/scripts/first-install/wcs/verify.py) 在新的内部网络启动 PostgreSQL 17、Redis 7.4 和带 Java 25、Node 的 WCS 镜像。传入 `--jar`、`--java-image` 后，校验全表、13 类 63 项字典、首次与重启后的真实 HTTP 登录、存量库拒绝和安装标识冲突。镜像需提前载入本机。

[PostgreSQL V1](backend/src/main/resources/db/migration/V1__wcs_postgresql_baseline.sql) 直接建立结构和审定的产品字典。后续从 V2 开始写入同一 Flyway 目录，由库所有者通过 `FirstInstallMain --migrate <数据库> <安装角色>` 运行。旧 Flyway 库会被拒绝。H2 基线只在测试资源中加载。

## 容器自恢复与 JVM 运行时加固（2026-12-04）

[docker-compose.yml](docker-compose.yml) 全量服务（`postgres`、`redis`、`backend`、`frontend`）统一默认 `unless-stopped`（后端可通过 `CAYLEYWCS_BACKEND_RESTART` 覆盖），后端显式对齐 `/health` 健康检查、`ulimits.core: 0`（抑制大体积原生 core dump，保留文本 `hs_err`）、前后端 `json-file` 日志轮转（单卷 20m × 5），默认 `JAVA_TOOL_OPTIONS` 包含 `-XX:+ExitOnOutOfMemoryError -XX:ErrorFile=/tmp/hs_err_pid%p.log -XX:TieredStopAtLevel=1`（默认仅启用 C1 编译器以降低 C2 原生崩溃风险）。[.env.example](.env.example) 同步对齐默认变量，健康主机如需恢复完整 C2 优化可通过 `CAYLEYWCS_JAVA_OPTIONS` 覆盖去掉 `-XX:TieredStopAtLevel=1`。

## WMS 数字大屏设备状态

WMS 每次提交当前仓库绑定的应用 ID，通过应用令牌 JSON 接口 [POST /open/device/display-status](backend/src/main/java/com/cayleywcs/openapi/DisplayStatusController.java) 查询设备。业务体 `{"appIds":[12,13]}` 每批最多 256 个 ID。WCS 取调用方应用授权和请求 ID 的交集，返回 AGV、堆垛机、传感器状态。已绑定车辆或旧传感器可读取归属的共享网关。空授权集合返回空数组。

[状态投影](backend/src/main/java/com/cayleywcs/openapi/impl/DisplayStatusServiceImpl.java) 输出应用名称、设备类型、状态、最近观测毫秒时间及简短说明。RM 接入的 AGV 采用机器人自身通信反馈，堆垛机采用连接心跳与有效设备故障码，传感器采用采集轮次和网关过期阈值。AGV 有有效站点反馈时附上站点，堆垛机有列层反馈时附上当前位置。`scopeAppId` 是请求内的授权归属，`appId` 是展示设备。接口只读取现有反馈。[令牌及状态回归](backend/src/test/java/com/cayleywcs/openapi/DisplayStatusTest.java)

`CAYLEYWCS_DISPLAY_DASHBOARD_USER` 采用 `租户ID:用户ID`，读取该用户当前 WCS 看板勾选的点位与其采集值。其他租户或未保存选择的应用沿用 WCS 看板默认字段。使用 `CAYLEYWCS_DISPLAY_ONLY_GRANTS` 可按 `租户ID:上位应用ID:设备应用ID` 为大屏单独授权，多个条目用逗号分隔。该授权适用于大屏设备状态、点位与任务状态的只读接口。[点位投影](backend/src/main/java/com/cayleywcs/openapi/DisplayPointProjection.java) · [大屏专用授权](backend/src/main/java/com/cayleywcs/openapi/DisplayOnlyGrants.java)

AGV 的新鲜反馈按级别投影。仅有设备警告时返回 `warning` 和警告码，设备错误或严重故障优先返回 `fault`。通信失联与反馈过期单独显示。[设备状态投影](backend/src/main/java/com/cayleywcs/openapi/impl/DisplayStatusServiceImpl.java)

[POST /open/program-task/display-active](backend/src/main/java/com/cayleywcs/openapi/DisplayStatusController.java) 以应用令牌读取当前 TASK，业务参数为所选仓库绑定的 `appIds`，每批最多 256 项。任务须归属该调用方，且运行快照的步骤包含获准查看的设备应用。返回任务名称、运行 ID、当前步骤、运行阶段和故障提示。WMS 带设备上下文的派工仍按发起仓读取其对应的任务状态。[运行投影](backend/src/main/java/com/cayleywcs/openapi/DisplayActivePrograms.java)

实时看板、连接监控与采集配置按十进制展示 AGV 数值，长数值可换行。距目标的剩余距离截取两位小数，点位单位为空时显示米（m）。[状态点展示格式](frontend/src/utils/statePoints.ts)

## 传感器 SSE 推送与现场档案（2026-11-30）

WCS 负责 DR164 采集，上位应用通过 [`POST /open/sensor/stream`](backend/src/main/java/com/cayleywcs/openapi/SensorStreamController.java) 订阅每轮全量快照。正常轮询目标周期为 2 秒，实际耗时取决于应答和重试。

- 该路径从 [ApplicationTokenFilter](backend/src/main/java/com/cayleywcs/openapi/ApplicationTokenFilter.java) 的 JSON 信封中排除（信封会整段缓冲，流不 flush），令牌由控制器显式校验，`SecurityConfig` 同时放行 `/error`。
- 帧格式：`event: ready`（可订阅网关、轮询间隔）→ `event: cycle`（`gatewayId/cycleId/startedAt/finishedAt/connectionState/quality/measurements`，`ambient` 为红外环境温度诊断值）→ 15 秒心跳注释帧。`measurements` 每项含 `value/unit/quality/raw/receivedAt`。
- 推送由 [SensorStreamBroadcaster](backend/src/main/java/com/cayleywcs/telemetry/stream/SensorStreamBroadcaster.java) 完成：每订阅者 8 帧有界队列，满则丢最旧；单线程排空；断连即移除。不补发、不另建缓存——每帧是全量快照，丢帧由下一帧覆盖。
- 授权：只读遥测按**应用级绑定**判定（[BindingService.isGranted](backend/src/main/java/com/cayleywcs/binding/impl/BindingServiceImpl.java)），可见网关为「自身或已授权应用」作为网关应用、归属车辆或旧传感器应用；连接建立时固化，改授权需重连。

现场默认 FC03 档案采用振动 Unit 1 `0x003A×13`、噪声 Unit 2 `0x0000×1`、红外 Unit 3 `0x0000×2`。振动整帧连续 3 次失败时，已确认其他通道能应答或仅启用了振动通道，才切换到厂商手册的四段读法。红外档案默认 r1 目标温度和 −20～100 ℃，r0 环境温度为诊断值。[寄存器与兼容档案](backend/src/main/java/com/cayleywcs/telemetry/profile/SensorProfile.java)

总线串行发送，帧间隔 120 ms，现场单帧超时 3000 ms。各通道先读一遍，之后重试失败帧，噪声取当轮三次成功读数的中位数。单帧未收到数据时按事务号隔离迟到应答，TCP 断开后退避 3–5 秒。通信失败记录空值和故障质量。全组连续 3 轮都未应答时进入通信中断状态。[轮询实现](backend/src/main/java/com/cayleywcs/telemetry/polling/SensorPollingService.java) · [现场协议与手册](docs/shared-sensor-gateway.md)

状态设置和看板按通道读取最新观测，过期上限由轮询周期和单帧重试预算计算。红外在供电未知或预热阶段展示已收到的温度与质量，业务有效值保持为空。任务读取和 SSE 按完成轮次发布，12 个业务指标名与持久化表结构保持一致。[看板组件](frontend/src/components/StructuredSensorValue.vue) · [真实 TCP 回归](backend/src/test/java/com/cayleywcs/agv/SensorBusIntegrationTest.java)

端点维护：新增 [`wcs_device_endpoint`](backend/src/main/java/db/migration/V37__device_endpoints_and_temperature_range.java)（`ref/host/port/timeout_ms`，唯一键含租户）与 [`/endpoint/list|save|delete|test`](backend/src/main/java/com/cayleywcs/device/endpoint/DeviceEndpointController.java)。[DeviceEndpoints](backend/src/main/java/com/cayleywcs/adapter/readonly/DeviceEndpoints.java) 改为**端点表优先、部署配置兜底**，租户由所属应用带出，不再维护 `<ref>.tenant-id`；V37 同时把红外下限从 `>= 0` 放宽到 `>= -50 ℃`（现场量程 -20~100 ℃）。

现场只读探针为 [`SensorLiveReadTest`](backend/src/test/java/com/cayleywcs/agv/SensorLiveReadTest.java)。启用探针前先停止同一网关的轮询，确保一条总线只有一个主站在发请求。

回归：`SensorProfileTest`/`SensorProfileFieldMapTest`/`SharedGatewayPointsTest`/`SensorBusIntegrationTest`/`SensorStreamIntegrationTest`/`DeviceEndpointsTest`/`ArchitectureConventionsTest`/`ReconcileAuthTest`/`ApplicationTokenIntegrationTest` 全绿（隔离库 `cayleywcs_test`）。采集档案页维护端点地址和端口，按所选协议测试连通性，保存档案时先写端点再写网关。WMS 侧 [`CayleyWcsSensorStream`](../cayley_wms/backend/src/main/java/com/cayleywms/wcs/adapter/cayley/CayleyWcsSensorStream.java) 已按此接口订阅。实施计划与自审见 [`docs/plans/2026-11-30-sensor-sse-and-endpoint-plan.md`](docs/plans/2026-11-30-sensor-sse-and-endpoint-plan.md)。

## 仙工导航暂停与恢复（2026-11-18）

[协议适配器](backend/src/main/java/com/cayleywcs/adapter/ProtocolAdapter.java)通过 [ExecutionPause](backend/src/main/java/com/cayleywcs/adapter/ExecutionPause.java)声明动作的暂停与恢复能力。[仙工直连](backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)和 [RM 适配器](backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)支持导航。空数据区 `3001` 暂停当前任务。新鲜 `1020` 显示原路径处于状态 3，并且 `1005` 确认底盘停稳后，[任务树](frontend/src/views/TaskView.vue)显示「已暂停」。`3002` 继续原任务，经过到站确认后继续下一个步骤。参见[仙工 NetProtocol L v1.2.1 第 63–64 页](https://github.com/seer-robotics/Robokit_TCP_API_py/blob/master/robotkit-netprotocol-l-1.2.1.pdf#page=63)。

[任务运行时](backend/src/main/java/com/cayleywcs/program/impl/ProgramServiceImpl.java)在暂停期间保留节点、参数和应用占用，冻结当前导航的到站计时。暂停或恢复的结果待确认时显示设备反馈，仍可请求恢复或停止。已确认结束的动作在当前步骤完成后暂停程序。顶升及未声明设备暂停能力的协议在当前动作结束后暂停程序。

[任务编排](frontend/src/views/TaskView.vue)的 RM 顶升节点使用「高度(mm)」数字框，允许 0～60 mm，可输入小数。[高度转换](frontend/src/program/liftHeightInput.ts)在编辑界面与协议值之间换算，例如 60 mm 保存为 `height: 0.06`。打开已有工程时显示对应的毫米数。旧高度表达式在填写固定高度前继续生效。

## 程序步骤停止（2026-11-18）

任务编排顶部横幅按运行结果显示。执行失败和服务中断为红色，已停止为橙色，开始运行为蓝色，执行完成为绿色。[任务编排页面](frontend/src/views/TaskView.vue)

WCS 编排使用唯一 TASK 根节点，可选上位调用应用和任务协议。每个设备步骤指定实际执行设备，TASK 可跨设备执行，也可只处理数据。任务发布时保存程序步骤、程序默认参数和点位映射。调用时从绑定的当前协议读取点位。开放接口提供设备和任务目录、受理、步骤与故障查询及暂停、恢复、停止。未选任务的 WMS 巷道沿用原直派报文。两条入口共用业务号认领，H5U 由现有设备执行器统一下发。[TASK 定义与发布](backend/src/main/java/com/cayleywcs/program/TaskPublicationController.java) · [TASK 开放接口及直派入口](backend/src/main/java/com/cayleywcs/openapi/OpenProgramController.java) · [对接方案与验收](docs/plans/2026-12-03-task-root-openapi-wms.md)

TASK 编辑页通过 `/program/task/contract/stacker` 读取上位协议的堆垛机点位。WMS 可以将八点请求传给仅编排 AGV 的任务。库存对账使用实际搬运回执。[TASK 参数设置](frontend/src/program/TaskRootSettings.vue)

TASK 发布授权覆盖该版本冻结的设备步骤，包括子程序中的读取和执行。任务调用方通过本任务查询和控制已受理的运行，设备直派仍按设备授权绑定校验。写入前继续核对租户、设备状态、当前协议及运行占用。[任务发布](backend/src/main/java/com/cayleywcs/program/TaskPublicationService.java) · [设备写入校验](backend/src/main/java/com/cayleywcs/task/TaskExecutionService.java)

同一租户内的 WCS 应用编码唯一，比较时忽略大小写和两端空格。供 WMS 调用的 TASK 应在「任务编排」填写对外任务编码、调用应用和入参协议。保存工程后，进入侧栏下方的「任务发布」操作。[应用编码约束](backend/src/main/resources/db/migration/V41__unique_application_code.sql)

### 任务发布

[任务发布列表](frontend/src/views/TaskPublicationView.vue)（`/#/task-publication`）由管理员维护。可按状态或关键字筛选草稿、已发布和已下架任务。列表显示最近保存的任务名称、任务编码、调用应用及任务协议。「编辑」打开对应工程，「发布」生成对外版本，「下架」停止受理新作业。编排中的修改需保存并重新发布才对调用应用生效，已受理的作业保留自己的程序步骤、参数和运行结果。任务发布记录与协议维护分开管理。

[TASK 根节点](frontend/src/program/TaskRootSettings.vue)与发布列表使用同一套[名称解析](backend/src/main/java/com/cayleywcs/program/TaskProtocolNames.java)。选择上位应用的 HTTP 设备协议时，直接展示协议管理中的名称，保存稳定的协议 ID。独立任务参数协议以调用应用和协议编码识别。参数协议名称和点位均可修改，已有任务按当前定义读取。需要保留原有参数协议时，在[任务参数点位](frontend/src/program/TaskProtocolManager.vue)中复制并填写新的编码。

[管理接口](backend/src/main/java/com/cayleywcs/program/TaskPublicationController.java)使用 `POST /program/task/list|publish|withdraw|delete`。列表返回的 `managementToken` 随操作提交，过期时刷新后重新确认。[删除逻辑](backend/src/main/java/com/cayleywcs/program/impl/TaskManagementServiceImpl.java)仅清理所选任务的全部发布版本、参数、运行记录、可确认归属的设备作业及服务端工程文件。仍在运行、占用待核对或被其他工程引用时会阻止删除。共享协议、其他工程及设备审计保留。[V42](backend/src/main/resources/db/migration/V42__retired_task_keys.sql)保留业务号摘要和历史版本上限，防止任务删除重建后旧派工再次生效。

[本机工程清理](frontend/src/program/localProject.ts)核对 `steps.xml` 中的工程 ID，再删除当前浏览器已登记副本的 `program.js` 和 `steps.xml`。非空目录及其余文件保留。权限不足或无法确认归属时，发布列表保留「重试清理」入口。旧版浏览器记录仅包含最近选择的目录。其他电脑和手工导出的文件由持有人管理。

验证覆盖[工程与发布生命周期](backend/src/test/java/com/cayleywcs/program/ProgramLocalStorageTest.java)、[协议选择](frontend/tests/task-protocol-picker-ui.mjs)和[隔离浏览器端到端流程](scripts/task_publication_browser_test.py)。

2026-12-03 正式前后端已部署 `task-32377f83`，数据库已迁移至 V40。[正式部署记录](../cayley_wms/docs/reviews/2026-12-03-wms-wcs-deploy-32377f83/README.md)

`POST /protocol/h5u/align` 使用稳定的设备协议 ID 对齐上位 HTTP 与 H5U 的 8 个请求点和 14 个反馈点。先预览差异，提交时同时携带双方的并发校验值。任一方在预览后被修改，都须重新预览。[H5U 点位对齐](backend/src/main/java/com/cayleywcs/protocol/impl/H5uHttpAlignment.java)

按该方案，当前节点不支持的中途控制会在本节点成功收尾后、下一节点开始前按请求顺序生效。H5U 堆垛机的边界暂停、恢复和停止，以及三笔命令连续到达时后继节点的启动次数，已列入验收条件。

任务编排点击「停止」后锁住当前步骤的后续下发。已下发的动作由适配器执行停止，在取得两次新鲜停稳反馈后结束程序、保留停止节点并解除占用。设备拒绝停止时显示原生错误码，停稳未确认时保留待核对记录。仅执行 JS、读取或等待应用的程序可以直接结束，等待中的程序不会取消其他程序当前的动作。

- [停止契约与下发顺序](backend/src/main/java/com/cayleywcs/adapter/ExecutionStop.java)、[步骤执行](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)、[运行控制](backend/src/main/java/com/cayleywcs/program/impl/ProgramServiceImpl.java)及[任务编排页面](frontend/src/views/TaskView.vue)共用停止结果。
- [仙工直连](backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)通过 [SRC 命令通道](backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationSession.java)发送空数据区 `3003`，校验 `13003`。用 `1020`、`1005`、`1027` 确认导航终态、底盘和机构停稳，可在途中取消。`3003` 定义见[仙工 NetProtocol L v1.2.1 第 65 页](https://github.com/seer-robotics/Robokit_TCP_API_py/blob/master/robotkit-netprotocol-l-1.2.1.pdf#page=65)。[RM 适配器](backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)使用辅助连接传递本次动作请求编号，由 RM 取消导航或顶升并确认停稳。
- [通用适配器](backend/src/main/java/com/cayleywcs/adapter/AbstractProtocolAdapter.java)复用已发布协议上的 `cmd_Stop` 内部请求点位。按设备合同填写地址、原生类型和点位约束 `stop_value`。设备合同要求停止后写复位值时可填写 `stop_reset_value`，复位后再次确认停稳。[点位校验](backend/src/main/java/com/cayleywcs/protocol/contract/PointContractValidator.java)会校验配置及类型。协议需提供任务状态和故障反馈。设备未配置停止指令时，已下发动作的停止结果标为未确认。[内存仿真](backend/src/main/java/com/cayleywcs/adapter/sim/SimAdapter.java)内置停止行为。
- 回归覆盖[真实 SRC 报文](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java)、[HTTP 停止点位](backend/src/test/java/com/cayleywcs/adapter/PointMessageTransportTest.java)和[输送线程序停止](backend/src/test/java/com/cayleywcs/program/ProgramRuntimeIntegrationTest.java)。

## 礁盘RM适配器（2026-11-17）

历史运动占用已改为按**当前物理空闲**核对：直连曾去CP18、随后经RM或其他运动协议到AP0/AP12，不再要求回到CP18才能释放。新建[ExecutionIdleFeedback](backend/src/main/java/com/cayleywcs/adapter/ExecutionIdleFeedback.java)及`ProtocolAdapter.executionIdle()`统一只读抽象，[公共适配器](backend/src/main/java/com/cayleywcs/adapter/AbstractProtocolAdapter.java)复用各传输的状态/故障点位；[仙工](backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)与[RM](backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)按真实导航、速度及机构反馈实现。[ConnectionManager](backend/src/main/java/com/cayleywcs/connection/ConnectionManager.java)要求两次递增来源时间戳的有效空闲样本（间隔至少200ms，反馈最多6秒），订阅缓存不能冒充新采样。

刚下发或刚超时的指令有 2 秒受理观察期。仙工报告到站完成时，当前站点仍须与车端目标一致。车辆在两个站点之间取消导航时，WCS 可根据有效定位、空的剩余路径和连续停稳反馈回收历史占用。

在任务编排页再次点击**运行程序**，WCS 在当前程序执行到仙工 AGV 节点时，核实上次已结束运行的指令、回执、配置和设备归属，并将软件占用原子交给本次运行。车况预检在交接后执行。若仍遇障，本次运行显示本设备故障码库的名称、编号和建议，后续点击继续沿最初的导航记录核对。仙工 1050 上报的 `52200` 表示机器人被阻挡；1006 是查询阻挡状态的接口号。若只有阻挡信号，则显示阻挡原因。车辆仍在导航或尚未确认空闲时，保留设备互斥，直到确认停稳后才允许新导航。若车端仍执行旧导航，WCS 只在历史受理记录、路线和车端原生任务号均能确认归属时发送一次取消，并在确认停稳后执行新导航。车辆有障碍、急停、实时故障或任务归属不明时，运行结果显示具体原因。现场 SRC 未上报原生任务号时，已取消并停稳的导航也可回收。如果车仍保留相同路线、已停稳且故障和障碍均已解除，[任务编排页](frontend/src/views/TaskView.vue)会提供**取消当前导航并重跑**。操作员核对设备和目标站点后确认，WCS 在 60 秒有效期内复验占用、连接和路线，再执行取消与重跑。取消应答不确定时，后续点击会重新读取车况。对应的模拟器回归见 [AgvNavigationIntegrationTest](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java)。

实施、回归、Docker保留校验及实车AP12空闲后退休旧CP18记录的证据见[跨协议历史占用核对](docs/deployments/2026-11-17-motion-idle-reconciliation.md)。

[ProgramNavigationReconciler](backend/src/main/java/com/cayleywcs/program/ProgramNavigationReconciler.java)统一供程序与手动导航入口使用；[ProgramProtocolExecutor](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)也为普通运动协议自动核对已结束运行的历史应用占用和执行记录。手动导航和开放接口仅核对历史占用。管理端显式重跑按上述规则处理；当前运行、其他程序的在途任务、未停稳、故障、缺失或陈旧反馈及配置身份变化仍会拦截。原失败结果保留，只退休旧锁，不重发旧动作、不把历史失败改成成功。仙工额外读取已确认的1027只读机构状态，顶升运动/急停/故障时禁止释放；1027不新增为对外业务协议，既有协议/任务映射保留。验证入口：[test_motion_idle.ps1](scripts/test_motion_idle.ps1)，使用独立PostgreSQL/Redis/MQTT并清理自己的容器。

RM故障反馈显式标记`faults_known=false`时，[RobotManagerAdapter](backend/src/main/java/com/cayleywcs/adapter/rm/RobotManagerAdapter.java)将故障状态判为未知，避免不完整反馈被当成无故障；原有WCS应用故障字典及原仙工应用配置保持。新增定向回归见[RobotManagerPlatformConnectionTest](backend/src/test/java/com/cayleywcs/adapter/RobotManagerPlatformConnectionTest.java)。

与RM统一精简[主布局](frontend/src/layout/MainLayout.vue)：全部业务页去掉重复页面标题、说明和页码区，直接展示功能操作；侧栏菜单、缓存标签页和编辑弹框标题保留。WCS 侧栏底部移除宣传文案。

本次双系统更新、配置保留和后台浏览器验证见[部署记录](docs/deployments/2026-11-17-rm-faults-layout.md)。

修复RM导航到位后因仙工回执附带`create_on`而报4225：RM保存完整原始回执，业务结果仅返回定义字段；WCS的[RmProtocolCatalog](backend/src/main/java/com/cayleywcs/adapter/rm/RmProtocolCatalog.java)在适配器边界投影响应，兼容旧RM记录及新增诊断信息。必填和类型校验保持，已有节点输入/返回映射及历史失败记录不改动。见[问题证据与验证](docs/deployments/2026-11-17-rm-action-response.md)。

平台连接已与目标机器人状态解耦：仅HTTP发证、TCP认证和心跳决定WCS到RM的连接；通过RM的`status`读取已有设备状态，不在建连或WCS轮询中触发实车查询。AGV离线时平台仍显示通信正常，机器人连接单独展示，旧位置和故障反馈不标为有效；离线动作及任务显式读取返回`RM_DEVICE_OFFLINE`。连接配置统一为RM平台IPv4、HTTP/TCP端口及目标机器人ID，禁止使用容器名称。实现与验证见[平台连接/IP配置](docs/deployments/2026-11-17-rm-platform-connection.md)，新增[7项真实HTTP/TCP回归](backend/src/test/java/com/cayleywcs/adapter/RobotManagerPlatformConnectionTest.java)。

新增 `robot_manager` 适配器及“礁盘AGV RM”应用，通过RM的HTTP令牌和TCP会话连接指定机器人，提供独立采集、导航、顶升协议。导航节点直接填写站点（如AP0），顶升按用户提供的6073报文限制原生高度0～0.06；两种动作均等待到位或原生错误。采集复用现有采集配置、点位展示和故障码解析。RM负责机器人动作互斥及不确定动作核对，结束的WCS调用不再残留第二层占用；原仙工应用的数据与绑定保留；空闲后退休历史占用统一使用上述规则。

源码、接口和使用入口见 [RM对接说明](docs/robot-manager-integration.md)。已完成148项相关WCS测试及WCS→RM→仙工模拟器导航/顶升闭环，前后端Docker已更新；原有8个程序、设备协议和参数配置保留，本任务5个测试程序及记录已清理。实车连接暂未成功，没有进行实车运动验收。

## 共享网关看板布局修复（2026-11-17）

[DashboardDeviceCard](frontend/src/components/DashboardDeviceCard.vue) 将普通数值的 52px 高度限制限定在标量展示，结构化指标分组按内容自然撑开，保留卡片外层滚动，避免振动、噪声及红外温度相互遮挡。[StructuredSensorValue](frontend/src/components/StructuredSensorValue.vue) 同时允许指标网格在窄区域内收缩。Docker 仅更新前端，后端、数据库和设备配置保持原样；1000/1920/2560px 窗口下分组边界、12 项指标、横向溢出和滚动可见性校验通过。证据见 [部署与回归](docs/deployments/2026-11-17-gateway-layout.md)。

## 单应用共享传感器网关（2026-11-17）

[使用与兼容说明](docs/shared-sensor-gateway.md)：DR164 下三个传感器合并为一个共享网关应用，周期轮询完成后统一返回 `vibration`、`noise`、`infrared_temperature` 三个结构化逻辑点位。振动 10 项、全部原始值/质量/接收时间及原网关历史继续保留。V35 新增兼容关联，旧任务/协议/参数保持原身份，新旧节点共用网关连接和占用锁。状态设置与看板复用 [StructuredSensorValue](frontend/src/components/StructuredSensorValue.vue)，通信和各指标质量分别显示。轮询下限 2000ms，串行请求间隔至少 250ms，不声称硬件同步采样。

新增 [V35迁移](backend/src/main/java/db/migration/V35__shared_sensor_gateway.java)、[创建器](backend/src/main/java/com/cayleywcs/telemetry/SharedGatewayProvisioner.java)、[点位组装](backend/src/main/java/com/cayleywcs/telemetry/profile/SharedGatewayPoints.java)、[隔离验证脚本](scripts/test_shared_gateway.ps1) 和 [部署脚本](scripts/deploy_shared_gateway.ps1)。实施进展见 [日志](.logs/2026-11-16-shared-gateway-merge.md)。

本次 216 项相关后端用例、前端类型检查/构建及 15 项后台浏览器回归通过。前后端于 2026-11-17 00:12:40 JST 更新重启，V35，保留原有程序、参数及历史。测试容器和后台标签页已清理；现场网关端点待配置，AGV 通信中断状态单独记录。见 [部署证据](docs/deployments/2026-11-17-shared-gateway.md)。
## 应用采集配置与统一适配器计划（2026-11-16）

[三传感器共享网关应用手册预核对](docs/plans/2026-11-16-shared-gateway-manual-feasibility.md)：已核对本机 WTVB01-485 1021X、噪声 V1.1、红外 V1.2 和 DR164 V1.0.1 手册。可合并为一个网关应用、POLL 一轮读取、三个逻辑采集结果；保留现有 12 个测量指标、各自质量和接收时间。手册未提供跨设备同步触发/锁存，不能宣称同一物理时刻采样；地址/串口统一、红外寄存器版本和振动连续读块仍需实物确认。合并实现见下方共享网关说明。

采集来源现在由数据库显式保存，入口位于“应用管理”和“连接监控”的 **采集配置**。弹框固定当前应用，按所属协议配置启用、轮询/订阅方式、500～3600000ms 间隔，以及采集点位和当前用户的看板展示。导航下发等设备动作不能加入周期采集；清空采集范围后重连也不会自动重新加入。协议点位继续共用原来的增删改查，字段、类型、地址和约束只有一份定义。

- [适配器契约](backend/src/main/java/com/cayleywcs/adapter/CollectionContract.java) 与 [SPI](backend/src/main/java/com/cayleywcs/adapter/ProtocolAdapter.java)：`collectionCapability / planCollection / configureCollection / collect` 分别声明能力、编译计划、重载订阅、采集反馈。绑定使用协议 ID、只读操作和点位 ID；HTTP 地址、MQTT 主题、PLC 地址及仙工功能号由各适配器解释，调度器不解析功能号。
- [V34 迁移](backend/src/main/resources/db/migration/V34__application_collection_bindings.sql)：新增 `wcs_collection_binding`、`wcs_collection_binding_point` 和应用采集初始化/刷新标记。[初始化迁移](backend/src/main/java/com/cayleywcs/collection/CollectionMigrationRunner.java) 保留旧设备、协议和程序身份，仅补齐仙工 1050 独立实时故障协议、建立旧采集范围的默认绑定；已有程序、参数、输入/返回映射和用户展示配置继续保留。
- [采集服务](backend/src/main/java/com/cayleywcs/collection/impl/CollectionServiceImpl.java)、[控制器](backend/src/main/java/com/cayleywcs/collection/CollectionController.java)、[运行时](backend/src/main/java/com/cayleywcs/collection/CollectionRuntime.java)：管理员 `POST /collection/configuration {appId}`、`POST /collection/save`。按租户校验协议与点位归属、只读能力、展示范围及配置 epoch；保存后重载计划。采集值以 `point:<点位ID>` 标识，独立协议中的同名字段不会覆盖；保留唯一字段和主协议字段的旧业务别名。
- MQTT 按当前计划更新订阅主题，保留任务请求的应答通道；共享 DR164 网关改为一个应用、POLL 整轮读取六个块后返回三个逻辑点位（振动十项、噪声、红外温度）；旧传感器应用仅保留兼容引用。数据过期阈值跟随采集周期，接收时间使用实际设备反馈时间。
- [配置弹框](frontend/src/components/CollectionConfigPanel.vue) 和 [共用点位编辑器](frontend/src/components/ProtocolPointEditor.vue) 复用蓝橙灰样式。展示选择仍保存在 `wcs_dashboard_point_selection`，旧字段名可兼容读取；未加入采集的点位明确显示“未加入采集”。[配置说明](docs/application-collection.md) 包含表关系、适配器职责、故障反馈和更新限制。
- [隔离验证](backend/src/test/java/com/cayleywcs/agv/UnifiedCollectionIntegrationTest.java)、[MQTT 验证](backend/src/test/java/com/cayleywcs/adapter/CollectionMqttTransportTest.java)、[容器测试脚本](scripts/test_unified_collection.ps1)、[后台界面验证](scripts/unified_collection_ui_check.py) 覆盖来源筛选、迁移保留、热重载、同名字段隔离、传感器共享采集、实时故障解除、点位维护及原导航程序。[部署脚本](scripts/deploy_unified_collection.ps1) 只替换 WCS 前后端，逐行摘要核对已有配置，保留 PG/Redis 容器、挂载、端口和运行资源；[本次记录](docs/deployments/2026-11-16-unified-collection.md)。
- 本次后端 54 项、界面夹具 13 项及部署后独立后台浏览器验证通过；22:51:46/47（Asia/Tokyo）完成最终前后端重启。保留 6 个应用、8 个程序及其参数，旧配置行摘要一致；测试修改恢复后采集范围/周期及看板字段顺序一致，导航记录 327→327，3 个测试容器和临时开发服务器均已清理。

## 无应用占用记录的历史导航自动核对（2026-11-16）

修复旧 CP18 导航已接收、未核对，而程序应用占用已释放时，重新运行仍直接报待核对锁的问题。[导航核对器](backend/src/main/java/com/cayleywcs/program/ProgramNavigationReconciler.java) 增加独立导航记录核对路径，[导航发送](backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java) 在程序与连接监控的手动入口统一使用；不再依赖历史程序占用记录存在。

自动核对必须唯一关联当前配置的最近指令，距最后下发或回执至少 2 秒，没有其他应用占用或设备任务；对实时导航、定位、速度、机构及故障读取两次，间隔至少 200ms，要求同一连接、来源时间戳递增、状态稳定、停稳且无错误/致命故障。当前完成目标与当前位置不一致、仍在导航、多条未核对记录、配置不符或刚收到回执时继续保留锁；当前位置不必匹配旧 CP18。只更新旧记录的核对时间，不把旧程序改为成功，不重发旧指令，不释放当前程序自身的应用占用。

- [仅核对接口](backend/src/main/java/com/cayleywcs/device/agv/AgvNavigationController.java)：管理员 `POST /agv/navigation/reconcile {appId}`，与自动路径共用检查，仅核对旧记录，不发送 3051；保留租户隔离。常规 `/send` 仍由用户手动操作或启动程序触发。
- [程序核对事件](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) 保存核对证据；[导航回归](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java) 覆盖孤立 CP18 记录、程序与手动新导航、仅核对接口、刚接收保护及运动/目标/配置/多指令拒绝。
- [隔离验证及清理脚本](scripts/test_orphan_navigation.ps1) 的 11 项全部通过，测试容器已删除；[部署脚本](scripts/deploy_orphan_navigation.ps1) 于 18:56:12（Asia/Tokyo）更新重启，后端镜像 `cayley_wcs-backend:orphan-navigation-20261116`，前端保持当前镜像。无需数据库迁移，不改程序、协议和设备配置。结果见 [定向验证](docs/deployments/orphan-navigation-20261116/checks.json)、[测试清理](docs/deployments/2026-11-16-orphan-navigation-test-cleanup.json)、[部署回执](docs/deployments/2026-11-16-orphan-navigation-receipt.json) 和 [变更记录](docs/deployments/2026-11-16-orphan-navigation.md)。
- [现场核对结果](docs/deployments/orphan-navigation-20261116/production-reconciliation.json)：通过仅核对接口确认车辆 `task_status=0`、CP18、`is_stop=true` 且速度为零，旧 CP18 指令已核对；待核对记录 1→0，导航记录总数 40→40，没有下发新导航或重跑旧程序。

## 导航执行与配置修改保护分离（2026-11-16）

修复仙工导航程序下发前报“应用关联的程序仍在运行，请停止程序后修改协议配置（409）”：导航发送曾复用协议修改检查，将当前程序自身误判为配置修改冲突。[应用保护](backend/src/main/java/com/cayleywcs/application/ApplicationConfigurationService.java) 拆分 `assertDispatchAllowed` 与 `assertIdle`；[导航服务](backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java) 的正常发送仅使用下发检查，保留应用占用、历史导航锁、设备任务和任务号检查。当前程序拥有的应用占用允许执行；协议/点位编辑仍检查全部活动程序引用，节点之间的等待期也不能修改配置。

- [导航回归](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java) 增加 REPEAT 三次 AP0/AP12 往返案例，真实 HTTP、SRC TCP 模拟器及 JS 引擎完成 6 条导航，并断言其他发送者、其他运行和协议编辑被正确拦截；保留接收后等待到站、原生拒绝码、发送前释放及丢回包锁定验证。
- [运行脚本](scripts/test_navigation_dispatch_guard.ps1) 使用任务独占的临时 PostgreSQL/Redis，与 [程序节点之间配置保护](backend/src/test/java/com/cayleywcs/protocol/CurrentProtocolMaintenanceTest.java) 共 7 项通过。[结果](docs/deployments/navigation-dispatch-guard-20261116/checks.json)、[清理回执](docs/deployments/2026-11-16-navigation-dispatch-guard-test-cleanup.json)。模拟器只监听本机，不向实车下发动作。
- [部署脚本](scripts/deploy_navigation_dispatch_guard.ps1) 更新后端并保留当前前端镜像和全部运行配置，18:42:35（Asia/Tokyo）完成重启，后台及前端 API 代理健康，9 张配置表摘要保持；[部署回执](docs/deployments/2026-11-16-navigation-dispatch-guard-receipt.json) 与 [变更记录](docs/deployments/2026-11-16-navigation-dispatch-guard.md)。无需数据库迁移或手动释放占用；本次现场失败发生在发送前，应用占用已自动释放。

## 本机保存同名冲突修复（2026-11-16）

本机目录保存通过 `/program/save` 的 `storage: "local"` 显式使用本机工程模式。新工程的后台运行副本按程序 ID 放在内部 `.runtime/<ID>/`，不再用本机目录或程序名判断后台冲突；因此不同本机目录可以保存同名程序，包括默认的“新程序”。已有工程继续使用原 ID 和后台路径，更名、重复保存均原位更新，保留步骤、子程序引用、参数和输入/返回映射。本机 JS/XML 文件仍以程序名建文件夹；同一目录内另一个工程的同名文件继续保护，不会覆盖。

- [后台工程保存](backend/src/main/java/com/cayleywcs/program/ProgramProjectService.java)、[页面保存入口](frontend/src/views/TaskView.vue)。不传 `storage` 的旧接口保留原目录保存与冲突检查；不涉及数据库迁移。
- [真实 PostgreSQL 定向验证](backend/src/test/java/com/cayleywcs/program/ProgramLocalStorageTest.java)、[隔离库运行及清理](scripts/test_local_program_storage.ps1)：6 项通过，包含真实 HTTP 同名保存、重复/更名、旧工程参数和引用保留、回滚、租户隔离及保存后实际 JS 执行。[后台结果](docs/deployments/local-storage-collision-20261116/backend-checks.json)。
- [无头浏览器保存验证](scripts/local_program_directory_check.py) 增加本机模式契约断言，`WCS_LOCAL_SAVE_REPORT_TAG` 可指定报告目录。[页面验证](docs/deployments/local-storage-collision-20261116/checks.json)。浏览器文件句柄和 JS/XML 读写使用临时 OPFS，原生选择器使用替身，不占用桌面输入，不修改正式业务数据。
- [前后端部署脚本](scripts/deploy_local_program_storage.ps1) 沿用当前 Docker 配置并保留数据库、Redis、挂载与资源分配。前后端已更新为 `cayley_wcs-*:local-storage-collision-20261116`，18:03:42（Asia/Tokyo）完成容器重启；[部署回执](docs/deployments/2026-11-16-local-storage-collision-receipt.json)、[部署后页面 22 项](docs/deployments/local-storage-collision-20261116/deployed-checks.json)、[7 个现有工程只读核对](docs/deployments/local-storage-collision-20261116/deployed-readonly.json)、[测试环境清理回执](docs/deployments/2026-11-16-local-storage-test-cleanup.json)、[变更记录](docs/deployments/2026-11-16-local-storage-collision.md)。

## 应用维护弹框固定上下文（2026-11-16）

扫描全部28个 Vue页面、组件与布局后，状态设置、采集配置、已有协议编辑、指定应用范围的新建协议、点位及故障码维护统一固定当前应用，用名称文本展示，不再放可选或禁用的重复应用下拉框。采集配置从传感器进入时，当前传感器和所属车辆分开显示名称，保存仍使用原父车辆 ID。应用编辑、密钥结果和导航也显示已捕获的应用名称。

- [统一应用名称组件](frontend/src/components/ApplicationContext.vue)、[连接监控](frontend/src/views/ConnectionView.vue)、[采集配置](frontend/src/components/AgvCollectionPanel.vue)、[协议维护](frontend/src/views/ProtocolView.vue)、[故障码](frontend/src/views/FaultCodeView.vue)、[应用维护](frontend/src/views/ApplicationView.vue)、[导航](frontend/src/components/AgvNavigationPanel.vue)。
- 通用接入车辆、全局新建协议、复制的目标应用、任务节点应用、绑定关系和 Webhook 作用域属于业务选择，继续保留。看板展示编辑、点位值设置和匹配详情原已固定上下文，继续使用。[扫描清单](docs/deployments/application-context-20261116/scan.json)。
- [定向浏览器验证](scripts/application_context_dialogs_check.py) 使用隔离 API 数据核对固定上下文、保存 ID 与必要选择控件；不向正式系统提交配置、密钥或导航操作。[部署后验证](docs/deployments/application-context-20261116/deployed-checks.json)、[变更说明](docs/deployments/2026-11-16-application-context.md)、[部署回执](docs/deployments/2026-11-16-application-context-receipt.json)。前端镜像为 `cayley_wcs-frontend:application-context-20261116`，后台、数据库和 Redis 保持原容器。

## 程序保存到本机目录（2026-11-16）

任务编排的“保存目录”和工程设置中的“本机保存目录”调用浏览器原生文件夹选择器，在本机所选位置按程序名创建工程文件夹，保存 `program.js`、`steps.xml`。首次保存没有本机目录时先弹选择器；取消或拒绝写入不会提交保存。后续保存直接更新同一文件，浏览器按程序 ID 记住目录；刷新页面后恢复，权限失效时重新授权。界面已删除容器目录树、新建分类目录和 `~/wcsdata/agv-script/` 默认路径。

任务编排在后台检查恢复目录的写入权限。点击保存时，已确认授权的目录直接使用，权限尚未确认时立即打开文件夹选择器，可以重新选择原目录。选择窗口等待支持取消，30 秒超时后恢复编辑并保留草稿。见 [本机工程存取](frontend/src/program/localProject.ts) 和 [目录等待测试](frontend/tests/localProject.test.mjs)。

- [本机目录与文件写入](frontend/src/program/localProject.ts)：File System Access API、IndexedDB 目录句柄、同名工程保护、JS/XML 配对检查及双文件失败恢复。本机路径和句柄不发送到服务器；浏览器只能显示选中文件夹的名称，不能取得完整 Windows 路径。
- [任务编排页](frontend/src/views/TaskView.vue)：本机选目录及保存；后台仍保留运行副本，既有 ID、步骤、参数、映射和运行记录继续使用。导入仍通过本机文件选择器，导出保留 ZIP 下载；程序更名保存到新名称文件夹，不自动删除旧本机文件夹。
- 本机保存需要支持该 API 的浏览器（如 Chrome/Edge）和 localhost/HTTPS。原生选择器必须由用户点击触发，浏览器可能要求允许写入；不支持时提示改用合适浏览器或导出。依据 [Chrome 官方说明](https://developer.chrome.com/docs/capabilities/web-apis/file-system-access) 和 [showDirectoryPicker 文档](https://developer.mozilla.org/en-US/docs/Web/API/Window/showDirectoryPicker)。
- [独立后台验证脚本](scripts/local_program_directory_check.py) 覆盖首次/重复保存、目录持久化、取消、拒绝、磁盘错误、回滚及跨工程覆盖保护。运行在临时无头浏览器中，选择器使用 API 替身，文件读写使用真实 `FileSystemDirectoryHandle` 和临时 OPFS；未操作 Windows 弹框、桌面输入或正式业务数据。[验证结果](docs/deployments/local-program-directory-20261116/deployed-checks.json)。
- [前端部署脚本](scripts/deploy_frontend_local_directory.ps1) 仅更新前端；[部署回执](docs/deployments/2026-11-16-local-program-directory-receipt.json) / [变更与验证记录](docs/deployments/2026-11-16-local-program-directory.md)。前端镜像 `cayley_wcs-frontend:local-program-directory-20261116`，后端、数据库及 Redis 保持原容器，无数据库迁移。

## 当前协议与点位（2026-12-04）

每份设备协议有固定的所属应用和协议 ID。修改名称或点位后直接保存，后续查询和调用使用当前定义。系统不再保存协议的业务版本或历史点位快照。如需保留一份旧配置，请先在[协议管理](frontend/src/views/ProtocolView.vue)选择「复制协议」，选定目标应用，再编辑副本。副本拥有独立的标识和点位，不会自动替换原应用已选协议。需要切换时在[应用管理](frontend/src/views/ApplicationView.vue)明确选择。

- [协议保存](backend/src/main/java/com/cayleywcs/protocol/impl/ProtocolServiceImpl.java)校验点位约束和完整性。[应用配置维护](backend/src/main/java/com/cayleywcs/application/ApplicationConfigurationService.java)校验已生效的授权、采集及运行占用。设备在执行或仍待核对时，相关修改会被拒绝。编辑冲突要求刷新，不产生可恢复的历史版本。
- [V43 迁移](backend/src/main/java/db/migration/V43__current_protocol_points.java)把数据库内可确认归属的旧引用转成当前协议 ID，保留设备作业结果、任务发布记录和程序运行记录。[TASK 协议迁移](backend/src/main/java/db/migration/CurrentTaskProtocolMigration.java)把同一上位应用、同一编码的自定义参数协议归并为最后保存的定义。旧本机 XML 或 ZIP 工程如仍携带修订引用，请从已迁移的 WCS 工程重新导出。找不到原工程时，按实际设备重新选协议并核对点位映射。系统不会猜测旧引用对应的设备。
- [浏览器回归](frontend/tests/task-protocol-picker-ui.mjs)覆盖当前协议改名、复制后独立编辑、应用主动切换、TASK 入参选择及保存到本机、失效引用提示。[真实接口发布回归](scripts/task_publication_browser_test.py)覆盖单独的任务发布、下架和清理。[Nginx 浏览器验收](scripts/current_protocol_nginx_browser.py)在隔离数据库副本上验证复制、编辑和 TASK 保存，[结果](docs/deployments/2026-12-04-current-protocol-nginx.json)包含静态资源和镜像指纹。
- [执行者占用](backend/src/main/java/com/cayleywcs/program/ProgramExecutionOwner.java)区分并行 WCS 实例与已退出进程。[重启后核对 RM 原动作](backend/src/main/java/com/cayleywcs/program/RecoveredRmOperation.java)只读取原操作，不恢复丢失的 JS 执行栈。[WMS 直派查询](backend/src/main/java/com/cayleywcs/task/DirectTaskFeedback.java)返回当前异常段、期限和实物核对状态。[业务终态](backend/src/main/java/com/cayleywcs/program/ProtocolTerminalView.java)在严重故障或异常截止证据落库后即可查询。停机应答未到时，设备仍保留占用，实物状态显示待核对。
- [统一协议超时与异常恢复](docs/plans/2026-12-04-agv-obstacle-recovery.md)已接入[协议取值与操作时限](backend/src/main/java/com/cayleywcs/adapter/ProtocolTimeout.java)、[连续异常判断](backend/src/main/java/com/cayleywcs/adapter/ProtocolRecovery.java)及编排执行。协议管理维护默认值，WMS 原协议直派在受理时取目标设备协议，编排可仅覆盖本步骤。正常进度不触发整单超时。应用及端点不再设置设备超时。实施及隔离验证见[回归与现场签收](docs/plans/2026-12-06-protocol-timeout-verification.md)，未发布正式环境。
- [V44 配置迁移](backend/src/main/java/db/migration/V44__protocol_timeout.java)从所属协议对应的旧应用和端点取值。执行[只读迁移预览](scripts/qa/protocol-timeout-preflight.sql)可列出候选值和冲突。[连接源码盘点](docs/plans/2026-12-06-wcs-connection-timeouts.md)和[边界复审](docs/plans/2026-12-06-wcs-timeout-boundary-review.md)保留为设计依据。


## 礁盘 WCS 前端落地（2026-11-15）

已按上述 Figma 的蓝橙灰方案更新登录和全部 13 个业务页面：原始 WMS Logo、礁盘 WCS 品牌、统一按钮/字段/表格/状态标签/维护弹框，侧栏不含 Workspace 区域。顶部菜单标签保留页面状态，实时看板固定；关闭未保存的任务页会确认。任务树直接显示节点图标、层级线、实际执行位置、暂停/失败/完成状态和循环次数；工程保存、JS/XML、导入导出、独立协议、参数作用域及运行控制保留现行业务。

- [主布局与缓存标签](frontend/src/layout/MainLayout.vue)、[菜单定义](frontend/src/layout/navigation.ts)、[统一样式](frontend/src/styles/theme.css)。
- [设计资源组件](frontend/src/components/DesignIcon.vue) 使用 Figma 导出的真实资源，[资源清单](frontend/src/assets/design/manifest.json) 与 [字体许可](frontend/src/assets/fonts/LICENSE.txt) 随源码保存；[导出来源清单](docs/design/industrial-prototype-20261115/implementation-assets.json)。
- [统一确认弹框](frontend/src/components/ConfirmDialog.vue)、[确认状态](frontend/src/utils/confirm.ts)、[弹框键盘/焦点管理](frontend/src/directives/modal.ts)、[分页控件](frontend/src/components/TableFooter.vue)、[分页工具](frontend/src/utils/pagination.ts)。报警历史使用后台分页。
- [任务编排](frontend/src/views/TaskView.vue)、[参数维护](frontend/src/views/ParameterView.vue) 与 [应用维护](frontend/src/views/ApplicationView.vue)；其他菜单见 [页面目录](frontend/src/views/)。维护使用弹框，任务节点使用右侧编辑区。
- [部署脚本](scripts/deploy_frontend_design.ps1) 沿用当前 Compose 覆盖文件，仅替换前端；[隔离回归环境及清理回执](scripts/ui_regression_environment.py)、[程序与参数回归](scripts/industrial_ui_regression.py)、[独立无头浏览器回归](scripts/industrial_ui_browser_regression.py)、[设计资源下载](scripts/download_design_assets.py)。

本轮首次部署的 Docker 前端为 `cayley_wcs-frontend:industrial-ui-20261115`，访问端口 **5186**。本轮无数据库迁移，后端、PostgreSQL、Redis 保持原容器，保留设备及任务数据。类型检查和构建通过，24 项 JS 测试、13 项真实后端隔离回归通过。桌面复查被用户停止后，已在独立无头 Chromium 完成剩余视觉与功能回归：123 项浏览器检查全部通过，未再操作桌面鼠标、键盘或窗口焦点；覆盖登录/13 菜单、维护弹框、4 种窄屏宽度、参数及任务编辑/运行、JS/XML 导入导出、维护 CRUD、正式页面只读核对。补齐故障码弹框内错误提示及字典必填校验。4 个测试容器、专用网络和临时开发服务均已清理，正式配置前后一致。见 [部署与回归记录](docs/deployments/2026-11-15-industrial-ui.md) 与 [后台回归证据](docs/deployments/industrial-ui-20261115/background/README.md)。

## WCS 工业风界面原型（2026-11-15）

顶部标签已参考当前 WMS 接入原型的 55 个业务画面：按菜单打开顺序保留、切换与关闭，实时看板固定，切回任务编排保留选中节点等演示状态，维护仍使用弹框。已实际检查点击交互；见 [标签交付回执](docs/design/industrial-prototype-20261115/tabs-receipt.json) 与 [新版预览](docs/design/industrial-prototype-20261115/reefplex-tabs-task.png)。

原型品牌已按 WMS 统一：应用名称“礁盘WCS”，使用 WMS 原始 Logo、蓝 `#2F9AF4`、橙 `#F5A623` 与浅灰底色；全部侧栏移除 Workspace/工厂选择区域，登录与统一控件规范同步。见 [品牌更新回执](docs/design/industrial-prototype-20261115/reefplex-brand-update.json)。

已制作 [Figma 可点击原型](https://www.figma.com/proto/J5NEBzrPnnq1SMtmapc6DO?node-id=5-390&starting-point-node-id=5%3A390&scaling=scale-down&content-scaling=fixed)，覆盖现有 13 个业务模块、登录及维护流程，共 112 个画面，其中 56 个维护、详情和确认弹框。按用户补充，新增/编辑使用覆盖原业务页的弹框；任务节点继续在右侧编辑，工程与映射操作使用弹框。程序树增加类型图标、层级线、运行/暂停/失败高亮、循环进度及完成/跳过标记。

统一配色、字体、按钮、输入、标签、表格和弹框规范与逐页自检回执见 [设计交付说明](docs/design/industrial-prototype-20261115/README.md)。原型阶段只交付设计；后续前端实现与部署见上节。

节点编辑补充：已将原型中的名称输入与程序树名称对齐，明确“节点名称（程序树显示）”和类型的区别，去除 REPEAT 等类型重复文案，修正选中步骤编号；[修正回执](docs/design/industrial-prototype-20261115/node-name-fix-receipt.json)。

## 清理自动验收数据（2026-11-15）

仙工应用中仅保留真实设备 `#23 SEER_AGV_01`；`#39 NAV_ACCEPT_a712bd04`、`#40 NAV_ACCEPT_db056297` 为导航验收模拟器，已连同11个 `JS_ACCEPT_*` 编排验收应用清理。删除其23个自动验收程序、27条运行、384条任务及关联协议、日志、回调投递和生成工程文件；既有 `PALLET_SIM`、WMS、三传感器、7个人工程序及 `test_param` 保留，真实AGV的299项故障码配置保留。

本次只做定向数据库/工程文件维护，WCS前后端及数据服务未重启，没有发运动指令。保留记录及正式工程文件逐项核对一致，另移除两个已退出的导航模拟器容器；回调配置及登录会话保持。范围与回执见 [清理记录](docs/operations/2026-11-15-test-application-cleanup.md)。

## 实时故障与应用故障码（2026-11-15，V32/V33）

适配器 SPI 新增 [FaultFeedback](backend/src/main/java/com/cayleywcs/adapter/FaultFeedback.java) / `readFaults`，统一返回原始编码、设备原生类别、采样时间与质量。标准适配器读取响应点 `status_ErrorCode`（自定义响应点可标记约束 `fault_codes: true`）；仙工使用独立的 1050 实时告警查询；未提供故障反馈的适配器明确返回不支持。通信错误、缺失及过期数据不当成无故障。

[故障码维护](frontend/src/views/FaultCodeView.vue) 改为按应用配置，支持严重故障、故障、警告、提示及资料来源。所有设备故障的名称、级别、信息及建议只由应用故障码表解析；设备原始描述和导航失败状态不再自动构造故障。未配置编码仅提示待配置，作业状态显示未知。[解析器](backend/src/main/java/com/cayleywcs/faultcode/FaultCodeResolver.java)、[报警同步](backend/src/main/java/com/cayleywcs/alarm/impl/AlarmServiceImpl.java) 和 [看板故障显示](frontend/src/utils/deviceFaults.ts) 共用此规则。

[V32](backend/src/main/resources/db/migration/V32__application_fault_codes.sql) 将旧协议故障定义关联到应用；重复定义优先当前协议，其余原始行保留。依据用户提供的仙工手册正文整理 [299 个编码](backend/src/main/resources/faults/seer-manual-20261115.tsv)：Fatal 23、Error 190、Warning 86，[V33](backend/src/main/java/db/migration/V33__seer_manual_fault_codes.java) 通过 [导入器](backend/src/main/java/com/cayleywcs/faultcode/SeerFaultCatalog.java) 填入现有仙工应用，新建仙工应用也初始化；已有人工定义和删除记录不被覆盖。53107/53108/53110 的同码多义及弃用、版本删除标记保留供人工核对，未使用2017旧表覆盖本车含义。

看板独立显示通信、作业、实时故障及配置中的处理建议。新的有效空故障集合会清除活动报警并恢复当前空闲/运行/暂停等状态，历史报警与导航失败记录保留。详见 [故障接入说明](docs/device-fault-feedback.md)。本次前后端编译构建，不运行测试。

前后端 Docker 已于 19:02:48（Asia/Tokyo）更新重启，数据库迁移至V33；原环境、端口、资源、数据卷和设备配置保留，PostgreSQL/Redis未重启，见 [部署记录](docs/deployments/2026-11-15-live-faults.md)。

## 看板独立设备作业状态（2026-11-15）

看板卡片分别显示“通信”“作业”“故障”。[作业状态判定](frontend/src/utils/deviceOperation.ts) 读取适配器已采集的有效反馈：堆垛机、输送线和提升机使用任务状态，堆垛机另看实际轴速度；自动门使用门状态；仙工 AGV 使用 1020 导航任务状态和 1005 实际速度。实时故障统一按应用配置解析，见上节；DR164传感器使用测量质量显示采集中、部分采集、预热中或测量超量程。作业状态不使用应用占用、程序运行记录、下发值或 WCS 的工作模式推断。

判定读取全部反馈，不受看板点位选择影响。失联、反馈缺失、过期或未支持的设备语义显示“未知”，不把通信正常等同于设备空闲；悬停作业标签可查看判定依据。详细范围见 [看板说明](docs/dashboard-and-application-adapters.md)。首次作业标签变更只改前端；后续实时故障接入增加1050采样，不增加运动指令。

前端已通过类型编译和生产构建，Docker 于 18:36:23（Asia/Tokyo）更新重启，原后端、数据卷及设备配置保留，见 [部署记录](docs/deployments/2026-11-15-operation-state.md)。

## 统一通信状态文案（2026-11-15）

看板设备角标、连接监控及 AGV/传感器通信状态共用 [连接状态映射](frontend/src/utils/connectionLabels.ts)，不再按适配器分别命名。`RUNNING` / `ONLINE` 统一显示“通信正常”，`DISCONNECTED` / `OFFLINE` 显示“通信中断”，其他状态使用“正在连接、连接已建立、正在重连、连接失败、通信已关闭、通信异常、通信已停用、通信未配置”等通信术语。看板连接统计也改为“通信正常”。

仅调整显示文案，后台状态码、通信判据和设备任务/运动点位保持独立。涉及 [看板卡片](frontend/src/components/DashboardDeviceCard.vue)、[看板统计](frontend/src/views/DashboardView.vue)、[连接监控](frontend/src/views/ConnectionView.vue) 及 [AGV/传感器标签兼容入口](frontend/src/utils/agvLabels.ts)。按用户要求构建部署，不运行测试。

前端 Docker 已于 18:29:34（Asia/Tokyo）更新重启，后端、数据库、端口及数据卷保持原样，见 [部署记录](docs/deployments/2026-11-15-communication-labels.md)。

## 手动导航自动核对历史占用（2026-11-15）

连接监控点击“发送导航指令”时，遇到旧失败/取消/中断程序的占用，会先调用与程序重跑共用的 [历史导航核对器](backend/src/main/java/com/cayleywcs/program/ProgramNavigationReconciler.java)。核对原导航记录、运行时间范围、配置代次，并读取两次新鲜、同连接、相隔至少 200ms 的空闲停稳且无故障反馈；通过后确认旧导航记录、释放旧应用占用，再处理本次用户手动请求。旧运行的失败状态和错误码保留，追加 `manualNavigationReconciled` 事件，手动响应另含 `reconciliation` 信息。

真正运行中的任务、仍在导航/未停稳、失联、故障或记录/配置不匹配继续阻断。仅在新的明确下发请求中核对，不因恢复连接或重启设备而自动重发历史动作。实现：[导航服务](backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java)、[占用识别](backend/src/main/java/com/cayleywcs/program/ProgramApplicationLease.java)、[程序执行器](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)。按用户要求，本次跳过测试编译并部署，不运行功能/模拟器测试。

当前 WCS 前后端已重启，新后端于 18:11:23 启动，原数据、工程卷和设备配置保留；[部署回执](docs/deployments/2026-11-15-manual-navigation-reconcile.md) 记录 Docker 旧容器退出异常的定向恢复及未执行测试的范围。

## 导航途经点与到站等待（2026-11-13）

导航到 AP12 的现场记录显示，途中 `target_id` 为 LM22，`unfinished_path` 为 `["LM22","AP12"]`。原逻辑只匹配最终站点且共用 60 秒协议预算，导致车辆仍在行驶时误报 `AGV_NAV_UNCONFIRMED`。[导航跟踪器](backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java) 现在以匹配的未完成路径终点关联本次导航，途经点变化继续等待；成功仍要求最终目标、定位、完成状态和持续停稳全部满足，不把旧到站或途中停靠当成功。

[协议执行器](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) 将 `timeoutMs` 的应用/下发预算与 `navigationTimeoutMs` 到站等待分开。后者默认为 0，持续等待到位或设备报错；可在 [编程页](frontend/src/views/TaskView.vue) 设置 0～86400000 毫秒上限。旧程序无需改写，已有 60000 毫秒下发参数不再中止整段导航。按本次用户要求不运行测试，只编译部署并重启 Docker。

当前 Docker 前后端已于 19:15:18 更新并重启，数据、工程卷及设备配置保留，见 [部署记录](docs/deployments/2026-11-13-nav-path-wait.md)。

## JS/XML 程序工程（2026-11-13，V31）

任务编排改为顶部文件栏、左侧可展开程序树、右侧节点编辑栏。先选择节点类型，填写应用/独立协议、条件或 JS 语句，再添加、移动、删除节点，最后运行程序。运行步骤和引用子程序直接在同一棵左树高亮，右侧提供暂停、恢复、停止和完成/错误提示；移除本页运行实例列表、单次参数覆盖和重复运行树。

工程现在保存到用户选择的本机目录，含实际执行代码 `program.js` 和保存步骤的 `steps.xml`；容器 `~/wcsdata/agv-script/` 仅作后台运行副本，不再作为页面默认保存目录。支持本机目录选择、导入文件对/ZIP/文件夹、导出工程及查看 JS；源程序原位修改，无需程序版本。旧程序 ID、节点、参数及运行历史保留，运行时仍冻结当前程序与子程序，支持 10 个并发任务。Docker 使用独立 `cayleywcs-program-data` 持久卷。

实现：[工程编解码器](backend/src/main/java/com/cayleywcs/program/ProgramProjectCodec.java)、[工程服务](backend/src/main/java/com/cayleywcs/program/ProgramProjectService.java)、[V31 路径迁移](backend/src/main/resources/db/migration/V31__program_project_path.sql)、[浏览器验收](frontend/tests/program-project-ui.mjs)。使用及格式见 [程序工程说明](docs/program-projects.md)，实施前设计与审核见 [方案](docs/program-project-plan.md)。

当前 Docker 前后端已更新，29 个旧程序及设备配置/历史数据保留；16 项 JS、25 项 Java、25 项浏览器验收和容器重建持久性检查通过，见 [部署记录](docs/deployments/2026-11-13-program-projects.md)。

## REPEAT 重复方式（2026-11-13）

[任务编排页](frontend/src/views/TaskView.vue) 的 REPEAT 节点改为两个选项：**一直重复**，持续执行子节点并支持暂停、恢复和停止；**重复几次**，输入 1～1000000 的整数，执行指定次数后继续后续节点。新节点默认重复 1 次，不再要求填写 UNTIL 条件。[节点模型](frontend/src/program/model.ts) 使用 `repeatMode=forever/count` 与 `repeatCount`；[后端校验](backend/src/main/java/com/cayleywcs/program/ProgramJson.java) 和 [JS 运行时](backend/src/main/resources/program/runtime.cjs) 同步支持两种模式。一直重复每轮让出 100ms，显式重复模式按每轮限制执行步数，保留内部脚本和 WHILE 的失控保护。

既有定义和历史记录保留：旧 `UNTIL true` 显示为重复 1 次，`UNTIL false` 显示为一直重复，其他旧条件继续按原语义执行；用户选择新模式后才替换原条件。无需数据库迁移。操作与数据结构见 [JS 引擎说明](docs/js-program-engine.md)，浏览器验证见 [REPEAT 验收脚本](frontend/tests/repeat-modes-ui.mjs)。当前 Docker 前后端已于 18:27:12 更新；16 项 JS、18 项 Java 和 18 项浏览器检查通过，见 [部署记录](docs/deployments/2026-11-13-repeat-modes.md)。

## 仙工独立协议与节点选择（2026-11-13，V30）

历史导航因通信中断失败后，用户**手动重新运行**时会先自动核对旧占用：原运行已结束、导航记录及配置属于原运行，并且两次新鲜反馈确认无任务或原导航已结束、定位有效且持续停稳，即解除旧导航锁和应用占用，执行本次新运行。原失败状态/错误码保留，新运行通过 `applicationReconciled` 事件记录核对证据。设备仍执行、通信失败、配置变化或记录不匹配则继续阻断，并显示实际核对原因。不会因恢复连接而自动重发动作。实现：[协议执行器](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)、[状态判据](backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java)、[运行事件桥](backend/src/main/java/com/cayleywcs/program/impl/ProgramServiceImpl.java)；[恢复后重新运行说明](docs/deployments/2026-11-13-navigation-reconcile.md)。

状态采样 4222 现在保留失败 API、请求序号及超时/断流/格式错误分类，显示在节点错误中并写入 `protocolFailure` 证据。首次连接和自动重连均须取得新鲜、合法的状态反馈后才进入 `RUNNING`；TCP 握手成功不再重置重试预算。看门狗与协议读写使用同一应用互斥锁，避免采样中途关闭连接。实现位于 [查询会话](backend/src/main/java/com/cayleywcs/adapter/seer/SeerQuerySession.java)、[仙工适配器](backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)、[连接管理器](backend/src/main/java/com/cayleywcs/connection/ConnectionManager.java) 和 [协议执行器](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)；[状态失联调查及部署记录](docs/deployments/2026-11-13-sampling-recovery.md) 区分已验证的软件缺陷与尚未定位的现场首次失联原因。

导航已明确失败/取消并确认停稳后，自动解除本次导航锁与应用占用，保留失败记录，用户修改参数后**手动重新运行**；不自动重发。由 [到站跟踪器](backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java) 判断本次终态，[协议执行器](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) 再核对空闲后释放。结果不明的历史占用在重新运行时按上文核对；无法确认才返回 `APPLICATION_RECONCILIATION_REQUIRED` 和占用运行 ID。正常运行之间仍串行等待，等待超时为 `APPLICATION_WAIT_TIMEOUT`，不误报协议已发送后超时。[此前失败释放修复记录](docs/deployments/2026-11-13-navigation-failure-release.md)。

导航到站采样兼容仙工 API 1050 告警中的 `code/desc/dateTime/timestamp` 等元数据，按数字告警键返回应用原生错误码；不再把合法的 52701 告警误报为协议 4222。数字告警键缺失、`code` 与数字键冲突或类型异常仍拒绝采样，不能授权导航。修改位于 [仙工适配器](backend/src/main/java/com/cayleywcs/adapter/seer/SeerTcpAdapter.java)；[Java TCP 集成测试](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java) 与 [Docker 导航验收](scripts/seer_navigation_acceptance.py) 通过 [SRC 模拟器](scripts/seer_navigation_simulator.mjs) 覆盖“3051 受理成功后目标不存在”的完整流程。31 项相关测试、14 项隔离 Docker 检查通过，见 [告警采样修复记录](docs/deployments/2026-11-13-navigation-sampling.md)。本次只更新后端代码，无数据库迁移；按用户要求不做全量数据库备份、不重复排查已解决的 JVM 问题。

导航任务在发送前被旧导航锁、车辆忙碌或配置校验拦截时，会释放**本次运行**的应用占用；旧导航记录和锁保持原样。[导航服务](backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java) 通过内部回调通知 [协议执行器](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) 已进入持久下发登记阶段，从此保留结果不确定时的占用，避免把丢失回执误当成未发送。真实 TCP 模拟器覆盖拦截、重新运行和回执丢失，处理及部署记录见 [导航占用修复](docs/deployments/2026-11-13-navigation-admission.md)。

该修复已部署当前 Docker 后端，41 项相关测试和 62 项数据/配置/运行检查通过。按用户授权核对停稳后解除指定旧 CP18 锁与 AP0 失败运行占用，保留 25 个程序、8 条参数、设备配置和历史结果；本次未发送现场导航。[白名单验收证据](docs/deployments/2026-11-13-navigation-admission-evidence.json)。

**JVM 崩溃已解决（2026-11-13，用户确认）**。此前运行在 13:02、14:36 再次发生 JVM C2 原生崩溃；Java 25/OpenJ9 候选在旧内核正式部署后也发生过原生崩溃，不能把更换 JRE 视为已验证的修复。限时睿频实验已结束并恢复原方案。随后经用户授权完成 **WSL 2.4.13 → 3.0.5 / Linux 6.18.58.1** 升级，9 个持久卷已备份，原 13 个服务已恢复，WCS 73 项数据/配置/运行检查通过。新内核下两套 JVM 均通过 22 项编排及 13 项导航模拟检查、10 任务 180 秒并发；正式环境连续观测 **602.2 秒、111 轮**健康及新鲜设备反馈全部通过，无 OOM/自动重启。用户确认 WSL 升级后崩溃不再出现，故障任务已完成；具体底层缺陷尚未定位。[WSL 维护记录](docs/deployments/2026-11-13-wsl-maintenance.md) 与 [维护验收结果](docs/deployments/2026-11-13-wsl-maintenance-evidence.json)、[跨运行时调查](docs/deployments/2026-11-13-jvm-cross-runtime.md) 与 [实验结果](docs/deployments/2026-11-13-jvm-cross-runtime-evidence.json) 保留失败证据及验证边界；原两次故障见 [部署后退出记录](docs/deployments/2026-11-13-navigation-admission.md#后续退出与恢复asiatokyo) 和 [复发证据](docs/deployments/2026-11-13-jvm-recurrence-evidence.json)。

任务节点现在**先选择应用，再选择该应用下的独立协议**。仙工的 3051 导航、1020 导航状态、1004 定位、1005 速度各自维护当前点位与返回字段；3051 原生返回仅为 `ret_code/err_msg`。导航节点内部持续查状态，保持 `waiting_navigation` 和当前步骤高亮，到位才完成，故障按原生错误码返回。五项到站信息放在“节点完成信息（WCS 判定）”，与协议原生返回分开映射。

导航节点的“目标站点”现在直接填写 `AP0`，无需引号或 JSON，由现有仙工适配器生成原生请求；`=task.station` 表达式和旧引号写法兼容。[站点输入转换](frontend/src/program/stationInput.ts) 保持数字站点为字符串，重开旧节点直接显示站点名。[任务页](frontend/src/views/TaskView.vue) 同时说明：`task.xxx` 自动创建本次运行参数，后续节点共享；`system.xxx` 须先登记同名且类型匹配的持久系统参数。映射即时记录，切换节点不丢最后一个输入；引用子程序仍通过 CALL 输入/输出传参。验证入口：[站点输入与映射浏览器测试](frontend/tests/seer-station-input-ui.mjs)，只在浏览器内存中模拟保存，不修改现场程序。

该输入调整已更新当前 Docker 前端，后端及数据库保持原实例和 V30；14 项站点输入检查、15 项独立协议界面检查及 25 项数据/配置保留检查通过，见 [站点输入部署记录](docs/deployments/2026-11-13-station-input.md)。

[功能定义](backend/src/main/java/com/cayleywcs/adapter/seer/SeerFunctionCatalog.java) / [独立协议服务](backend/src/main/java/com/cayleywcs/device/agv/SeerProtocolService.java) / [服务实现](backend/src/main/java/com/cayleywcs/device/agv/impl/SeerProtocolServiceImpl.java) 管理四个功能；应用选用的协议用于后台监控，不限制任务节点选择其他所属独立功能。新建仙工应用自动创建四份协议，打开连接只发状态查询。旧的只读应用迁移后继续禁用导航。

[V30 数据迁移](backend/src/main/java/db/migration/V30__seer_independent_functions.java) 追加独立协议，保留历史组合协议、发布快照和运行记录，迁移程序的版本引用、参数映射及嵌套节点。旧组合读取转为三项独立查询组成的 BLOCK，保留原节点结果访问方式；原设备地址、任务/系统参数和未确认导航锁不变。迁移前后定义保存在 `wcs_seer_split_audit`，旧协议默认隐藏，可勾选“显示已拆分的历史组合协议”查看。

验证入口：[迁移与自定义点位保留测试](backend/src/test/java/com/cayleywcs/agv/SeerIndependentMigrationTest.java)、[真实 TCP 导航/独立查询测试](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java)、[JS 迁移结果映射测试](backend/src/test/js/runtime.test.cjs)、[只读浏览器验收](frontend/tests/seer-independent-ui.mjs)。部署详情见 [V30 部署记录](docs/deployments/2026-11-13-seer-functions.md)。

V30 当时的 Docker 前后端部署记录：19 应用 / 32 协议 / 546 点位 / 32 发布版本；24 个程序中 3 个完成引用与输出迁移，8 条参数不变。Java 108 项通过、1 项可选实车测试跳过，JS 12 项、浏览器 15 项、PostgreSQL 副本保留 223 项和部署保留 248 项通过。未发送实车运动，现场验证由用户手动进行。

## JS 任务编排（2026-11-12）

任务队列已替换为 **JS 节点树程序**：[实施计划与自审](docs/js-orchestration-plan.md)、[运行语义 / API / 迁移 / 资源配置](docs/js-program-engine.md)。[后端程序服务](backend/src/main/java/com/cayleywcs/program/impl/ProgramServiceImpl.java) 为每任务分配一个 Java 平台线程和独立 Node.js 进程，最多 10 个；[JS 引擎](backend/src/main/resources/program/runtime.cjs) 支持 SET、IF/ELSEIF、WHILE、WAIT、REPEAT、嵌套 CALL/SCRIPT，暂停恢复保留执行栈。同应用完整协议互斥，返回码与输出参数可追溯。

[任务编排页](frontend/src/views/TaskView.vue) 提供节点树、应用→独立协议两级下拉及动态参数、当前步骤高亮、运行控制和完成提示；[参数设置页](frontend/src/views/ParameterView.vue) 维护程序默认参数和租户系统参数。协议执行复用原有 PLC 握手，仙工导航验证实际到站；读协议支持传感器。系统参数写入用版本 CAS，程序/子程序在启动时冻结快照。

旧队列调度器、任务链编排与策略、自动重试、旧队列 UI 和派工 API 已删除；历史协议调用记录及其对账/统计保留。升级使用 [V28](backend/src/main/resources/db/migration/V28__js_program_runtime.sql)，不自动重放旧任务或重启中断的运行。仅支持单个活动后台。Docker 默认 8GiB / 4 CPU，JVM Xmx2g，10 个 JS 堆各 128MiB，Hikari20；详情及现场 C2 事故边界见上文运行说明。**2026-11-13 已按用户指令更新当前 Docker 前后端并升级 V28**，原数据卷、设备配置和历史业务记录保留，见 [部署验收记录](docs/deployments/2026-11-13-js-program.md)。

测试：[JS 控制流](backend/src/test/js/runtime.test.cjs)、[程序与真实 sim 集成](backend/src/test/java/com/cayleywcs/program/ProgramRuntimeIntegrationTest.java)、[V27→V28 升级](backend/src/test/java/com/cayleywcs/program/ProgramMigrationTest.java)、[仙工真实 TCP 导航](backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java)、[隔离 HTTP 验证脚本](scripts/program_engine_smoke.py)。

验证结果见 [JS 编排验收记录](docs/js-program-verification.md)：后端 401 项（391 通过、10 项可选外部依赖跳过），JS 11 项、浏览器 8 项、隔离 PostgreSQL/Docker HTTP 12 项通过；10 个独立 JS 进程实测内存 759.1–805.5MiB。验证范围与已知限制详见记录。

当前 Docker 部署验收：34 项数据/配置保留检查、21 项模拟 HTTP 检查、8 项实际浏览器检查通过；10 个平台线程和 10 个 Node 进程驱动不同模拟应用，60 秒各完成 37 轮协议交换，最多同时占用 10 个应用，内存 919.2–1070.1MiB，无 OOM/重启。可重跑入口为 [部署模拟验收脚本](scripts/program_engine_deployment_acceptance.py)，只新建独立 sim 应用，结束后关闭测试连接并保留编排与运行历史。实测证据见 [部署结果 JSON](docs/deployments/2026-11-13-js-program-evidence.json)。现有 AGV 的周期断线早于本次升级；JVM 崩溃随后经 WSL 升级处理，并按用户确认关闭，见上文维护记录。

**V29 导航闭环部署记录（后续已由 V30 拆分独立协议）**：当时导航执行节点的返回字段改为 3051 原生回执 2 项 + 明确标注来源的 WCS 到站结果 5 项；41 个整车状态字段保留在“读取应用状态”。[到站跟踪器](backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java) 用新鲜的 1020/1004/1005/1050 查询核对本次任务、完成状态、站点、停稳及原生故障，期间保持 `waiting_navigation` 和当前节点高亮；旧同目标完成状态不算新任务成功。[输出合同](backend/src/main/java/com/cayleywcs/program/ProgramProtocolSchema.java) 按操作给出字段来源，[V29](backend/src/main/resources/db/migration/V29__agv_navigation_response.sql) 仅新增可空的原始回执列。官方资料版本与判据见 [导航说明](docs/seer-agv-navigation.md)。

V29 当时的 58 项后台定向测试、12 项部署后真实 TCP 验收、39 项原数据与配置保留检查通过，浏览器确认 7/41 字段区分及等待节点高亮。新增 [跟踪器测试](backend/src/test/java/com/cayleywcs/agv/SeerNavigationTrackerTest.java)、[V28→V29 测试](backend/src/test/java/com/cayleywcs/agv/NavigationResponseMigrationTest.java)、[TCP 模拟器](scripts/seer_navigation_simulator.mjs) 与 [HTTP 验收脚本](scripts/seer_navigation_acceptance.py)。两次验收留下 2 个关闭连接的 `NAV_ACCEPT_` 应用和历史；当时共 19 应用 / 20 协议 / 390 点位 / 20 发布版本。详情见 [部署记录](docs/deployments/2026-11-13-seer-arrival.md) 与 [证据 JSON](docs/deployments/2026-11-13-seer-arrival-evidence.json)；没有下发实车运动。

程序模块索引：

| 文件 | 职责 |
|---|---|
| [ProgramService](backend/src/main/java/com/cayleywcs/program/ProgramService.java) / [ProgramController](backend/src/main/java/com/cayleywcs/program/ProgramController.java) | 程序、运行、参数 POST 接口 |
| [ProgramServiceImpl](backend/src/main/java/com/cayleywcs/program/impl/ProgramServiceImpl.java) | 10 线程、子进程、冻结快照、运行控制与事件桥 |
| [ProgramRepository](backend/src/main/java/com/cayleywcs/program/ProgramRepository.java) | 持久化、参数 CAS、重启中断恢复 |
| [ProgramApplicationLease](backend/src/main/java/com/cayleywcs/program/ProgramApplicationLease.java) | 应用独占及现场核对后释放 |
| [ProgramProtocolExecutor](backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) | 协议目录、PLC 握手、AGV 到站、读取与原生错误码 |
| [ProgramJson](backend/src/main/java/com/cayleywcs/program/ProgramJson.java) / [ProgramReferenceGuard](backend/src/main/java/com/cayleywcs/program/ProgramReferenceGuard.java) | 节点校验、运行/定义引用删除保护 |
| [前端节点模型](frontend/src/program/model.ts) / [浏览器验收](frontend/tests/program-engine-ui.mjs) | 节点树与参数绑定、实际 UI 操作验证 |

以下历史提交记录、旧里程碑及架构图中涉及队列/任务链的说明仅作演进记录，以本节和 JS 引擎说明为当前行为。

2026-11-12 版本提交覆盖点位合同与开放接口、应用协议归属、统一监控看板、仙工导航和连续采集及资源删除保护。提交验证共 411 项后台测试（401 通过、10 项可选 PostgreSQL 用例跳过），前端类型检查、构建及 8 项点位编辑测试通过；历史验收中的现场设备地址已脱敏，部署配置和凭据保留在仓库外。源码注释仅精简过程标记，执行逻辑保持原样。

## 应用、协议与点位归属（2026-11-12）

仙工 AGV 新增应用级 IP 维护及站点导航下发：[`应用编辑页`](frontend/src/views/ApplicationView.vue) 维护 `conn_params.ip`，[`导航窗口`](frontend/src/components/AgvNavigationPanel.vue) 位于连接监控中。协议类型仍为 `tcp`，[`仙工连接设置`](backend/src/main/java/com/cayleywcs/adapter/seer/SeerConnectionSettings.java) 和 [`导航会话`](backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationSession.java) 在应用适配器内处理地址及 API 3051 报文。V3 合同保留状态点位并增加导航目标、下发成功两点；[`导航服务`](backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java) 提供版本、租户、管理员权限、车辆空闲检查及持久请求去重。[`V27`](backend/src/main/resources/db/migration/V27__agv_navigation_command.sql) 仅新增下发记录表，历史导航引用同样禁止删除。下发成功不代表到站，结果未知不自动重发；后续下发需核对车辆并解除锁定。操作、接口、限制及测试入口见 [`仙工站点导航说明`](docs/seer-agv-navigation.md)。

当前层级为 **WCS 分配 AppID → 应用专属协议（可多份）→ 协议点位**。应用先注册，随后维护自己的协议；完整定义保存后自动更新当前配置。跨应用复用通过复制独立协议完成，不能直接引用其他应用协议。AppID 沿用平台生成的应用 `id`，既有凭据及开放接口的 `app_id` 不变。[`ApplicationView`](frontend/src/views/ApplicationView.vue) 展示 AppID 和所属协议入口；[`ProtocolView`](frontend/src/views/ProtocolView.vue) 按应用筛选、创建、复制与维护点位。

[`V25`](backend/src/main/java/db/migration/V25__application_owned_protocols.java) 增加协议 `app_id` 和应用、协议、点位、发布版本的复合外键。共享旧协议按应用拆分，保持原生配置并同步固定的任务、链和授权引用；无明确引用的旧配置标记为只读历史模板，保留全部记录，使用前须复制到应用。AGV 与三传感器创建入口先注册应用、再维护所属协议；当前完整协议保存后自动就绪。详细说明与验收见 [`应用协议层级说明`](docs/application-protocol-ownership.md)，测试入口为 [`归属约束`](backend/src/test/java/com/cayleywcs/protocol/ApplicationProtocolOwnershipTest.java)、[`共享协议迁移`](backend/src/test/java/com/cayleywcs/protocol/ApplicationOwnedProtocolMigrationTest.java) 和 [`PG 升级演练`](scripts/postgres_migration_rehearsal.py)。

Docker 数据已按维护指令清除全部无归属历史模板及关联记录；清理完成时六个应用共保留 6 份协议、123 个点位、6 个发布版本。随后仙工导航升级新增一份本应用协议及不可变快照，保留原状态版本用于追溯，导航升级完成时共 **7 份所属协议、168 个点位、7 个发布版本**，应用仍为六个，历史模板目录为空。2026-11-13 JS 部署验收完整保留这些原记录，另外保留 11 个已关闭连接的 `JS_ACCEPT_` 模拟应用及其独立协议/测试历史；验收后总计 17 个应用、18 份协议、300 个点位、18 个发布版本。清理范围、备份和业务保留验证见 [历史协议清理记录](docs/operations/2026-11-12-history-protocol-cleanup.md)；导航升级见 [站点导航说明](docs/seer-agv-navigation.md)。

应用和协议的删除现由 [`ResourceDeletionService`](backend/src/main/java/com/cayleywcs/application/ResourceDeletionService.java) 及其[事务实现](backend/src/main/java/com/cayleywcs/application/impl/ResourceDeletionServiceImpl.java) 执行实际删除。应用连同全部所属协议、点位、发布版本、故障配置、令牌、看板偏好和运行记录一起清理；单独删除协议会清理其全部点位与版本。任何任务、任务链或授权引用（包含历史任务、撤销授权和软删除记录）均拒绝删除；正在选用的协议、未关闭连接、任务号占用、共享采集依赖及待投递回调同样受保护。前端在确认框说明清理范围，并显示具体阻止原因。

[`V26`](backend/src/main/resources/db/migration/V26__resource_lifecycle_guard.sql) 新增单行生命周期锁，不改动既有业务数据。[`ResourceLifecycleGuard`](backend/src/main/java/com/cayleywcs/common/support/ResourceLifecycleGuard.java) 让 PostgreSQL 中普通引用写入共享锁、删除独占锁，防止“检查后新增引用”；仅在提交后清理对应的故障、采集和 AppKey 重放缓存，Redis 暂时不可用时由独立的 [`AppKeyReplayCache`](backend/src/main/java/com/cayleywcs/application/security/AppKeyReplayCache.java) 后台重试，不依赖旧签名过滤器是否启用，不清空其他应用或用户登录缓存。延迟到达的采集、日志、告警和回调入队也会重新核验归属。验证入口为 [`ResourceDeletionTest`](backend/src/test/java/com/cayleywcs/application/ResourceDeletionTest.java) 与支持 **V25→V26** 的 [`PG 升级演练`](scripts/postgres_migration_rehearsal.py)；规则和部署证据见 [安全删除说明](docs/application-protocol-deletion.md)。

## 点位合同与 HTTP 对接（2026-10-13）

协议点位支持新增、修改、删除，明确设备模板、请求或响应方向、业务或内部用途、逻辑与原生类型、必填规则及取值约束。协议直接原位维护，完整定义保存时直接更新当前点位，保留原配置需先复制协议。上下游绑定由 [`ProtocolContractService`](backend/src/main/java/com/cayleywcs/protocol/contract/ProtocolContractService.java) 逐项核对两方向字段及约束。原生地址和 Modbus 字节序属于设备映射，类型别名通过 [`PointTypeRegistry`](backend/src/main/java/com/cayleywcs/adapter/PointTypeRegistry.java) 归一；未知类型、无损映射失败、非 1 缩放及 OPC UA UInt64 明确拒绝。

HTTP 任务只接收 `appId/taskNo/priority/wmsRef/payload`，所有设备点位放在 `payload`；任务链每段同样使用点位对象。管理端点位读写也使用 `payload`，运维写入要求维护模式且无活动任务、遗留设备任务号或物理动作。业务任务号保持原值，原生设备号由 [`TaskExecutionService`](backend/src/main/java/com/cayleywcs/task/TaskExecutionService.java) 持久分配并占用至设备完成清理，所有入口共享同一设备号分配器。

[`DeviceExecutionCoordinator`](backend/src/main/java/com/cayleywcs/connection/DeviceExecutionCoordinator.java) 协调设备写入、取消、连接轮询和配置切换；任务保留来源、绑定和所用协议 ID，执行前重新校验当前点位。已被设备受理的任务撤权后安全收尾。完成响应在清反馈前持久保存为 `result={quality,capturedAt,payload}`；后续任务不会覆盖该结果。输送线与提升机另有持久化清理阶段，实际反馈空闲后才完成并释放设备号。公共查询使用 [`TaskPublicView`](backend/src/main/java/com/cayleywcs/task/TaskPublicView.java) 与 [`OpenPublicViews`](backend/src/main/java/com/cayleywcs/openapi/OpenPublicViews.java) 的固定字段，快照点位异常返回质量 `bad` 和空点位。

前端 [`ProtocolView`](frontend/src/views/ProtocolView.vue)、[`PointConstraintsEditor`](frontend/src/components/PointConstraintsEditor.vue)、[`BindingMatchDetails`](frontend/src/components/BindingMatchDetails.vue) 提供原位保存、独立复制、两方向匹配差异和约束维护；连接监控、任务页及看板统一展示点位对象。

逻辑类型和协议原生类型使用 [`PointTypeSelect`](frontend/src/components/PointTypeSelect.vue) 的完整基础类型、数组类型下拉列表，选中 BOOL 时不会过滤掉其他类型。[`pointTypes`](frontend/src/utils/pointTypes.ts) 提供中文说明；原生选项依照后台支持范围，另提供别名与固定长度数组的手动声明入口，既有声明在编辑和查看时保留原值。前端构建、类型检查及当前 Docker 浏览器的选择、保存、重开验证通过，见 [`类型选择验证证据`](docs/reviews/2026-10-13-point-type-selector-evidence.json)；模拟接口页面流程入口为 [`protocol-contract-ui.mjs`](frontend/tests/protocol-contract-ui.mjs)。

读写依照方向、用途和驱动流程处理，协议点位无需维护独立物理访问权限。对外请求用于参数写入，响应用于反馈采集；内部任务号读回、心跳、确认和清零由驱动显式执行。管理读取只开放业务响应，管理写入只开放业务请求且要求维护模式和设备空闲；应用授权、版本及类型校验继续生效。数据库 [`V20`](backend/src/main/java/db/migration/V20__remove_point_rw.java) 删除旧字段和废弃字典，清理发布快照时保留版本编号、历史指纹、绑定、任务和时间。对应验证见 [`PointRwRemovalMigrationTest`](backend/src/test/java/com/cayleywcs/protocol/PointRwRemovalMigrationTest.java)、[`AdapterPointDirectionTest`](backend/src/test/java/com/cayleywcs/adapter/AdapterPointDirectionTest.java) 与 [`本次部署联调证据`](docs/reviews/2026-10-13-rw-removal-evidence.json)。

协议点位已取消分组配置，新增、编辑、查看和管理接口不再携带分组字段；方向和用途继续用于匹配与驱动读写。数据库 [`V21`](backend/src/main/java/db/migration/V21__remove_point_group.java) 删除分组列、废弃字典及发布快照中的分组属性，保留原生地址中的 `From_WCS` / `To_WCS` 路径、版本身份、历史指纹和业务数据。验证入口为 [`PointGroupRemovalMigrationTest`](backend/src/test/java/com/cayleywcs/protocol/PointGroupRemovalMigrationTest.java) 和支持明确目标版本的 [`升级演练脚本`](scripts/postgres_migration_rehearsal.py)。本次最近后台39项、前端16项流程、实际PG副本19项迁移检查通过；Docker中的13项浏览器流程与9项真实HTTP到OPC UA验证通过，堆垛机任务102052完成且结果采集有效。见 [`分组移除验收`](docs/reviews/2026-10-13-group-removal-evidence.json) 与 [`V20到V21升级演练`](docs/reviews/2026-10-13-group-removal-migration-evidence.json)。

V17/V18/V19 分别增加点位与发布快照、任务版本及原生号预约、旧任务和链段的审计迁移。原请求、业务时间和终态保留；未知来源和冲突历史记录暂停等待核对，旧协议不会自动发布。升级演练见 [`PostgreSQL 证据`](docs/reviews/2026-10-13-postgres-migration-evidence.json)。协议仿真入口见 [`PROTOCOL_SIMULATION.md`](scripts/PROTOCOL_SIMULATION.md)，六类真实网络及 UInt64 边界见 [`传输证据`](docs/reviews/2026-10-13-transport-test-evidence.json)；执行与恢复集成用例见 [`TaskPayloadExecutionIntegrationTest`](backend/src/test/java/com/cayleywcs/task/TaskPayloadExecutionIntegrationTest.java)。正式 HTTP 上位到 OPC UA 堆垛机合同见 [`开放 API 文档`](docs/礁盘工业WCS开放API接口文档.docx)。

HTTP上位到OPC UA堆垛机和WMS完整业务的可重跑脚本为 [`http_stacker_business_e2e.py`](scripts/http_stacker_business_e2e.py)，WMS侧入口为 [`wcs-e2e.ps1`](../cayley_wms/scripts/wcs-e2e.ps1)。操作员须显式提供测试密码、仓库外工作目录和独立数据前缀，库区编码也使用该前缀，便于保留旧资料并建立新的仿真仓库；脚本仅连接已知容器内Milo仿真端点，按发布、固定版本、匹配授权、下发/查询、入库/整托移库/出库及回调实例采集分阶段验证。私有应用凭据和原始业务响应留在仓库外，测试数据保留。PostgreSQL复本演练脚手架见 [`POSTGRES_MIGRATION_REHEARSAL.md`](scripts/POSTGRES_MIGRATION_REHEARSAL.md)。

连接服务退出仅关闭传输，保留 `desired_state=open`，启动后按当前协议恢复连接；管理端关闭和配置切换仍明确保存关闭意图。故障失败任务保留设备号，专用复位确认故障清除及物理空闲后才释放，重试重新预约设备号。连接读取、状态列表及关闭按当前账户固定归属过滤。

点位合同初次实施验收见 [`2026-10-13-protocol-point-contract-evidence.json`](docs/reviews/2026-10-13-protocol-point-contract-evidence.json)，包含业务过账、重复回调、重启、管理API及前端证据。删除独立物理访问配置后的最新后台报告329通过、4可选PG门禁跳过、零失败，包含六协议真实网络11项；实际PG V19→V20副本19项检查通过，见 [`本次升级演练`](docs/reviews/2026-10-13-rw-removal-migration-evidence.json)。

## 技术栈

| 层 | 选型 |
|---|---|
| 后端 | Java 25 · Spring Boot 4.0.6 · MyBatis-Plus 3.5.16 · PostgreSQL 17 · Redis 7.4 · Flyway · springdoc |
| 工业驱动 | Apache PLC4X（OPC UA/Modbus/S7）· Paho（MQTT）· WebClient（HTTP）· Netty（TCP）· Eclipse Milo（仿真器）｜ M2/M3 引入 |
| 前端 | Vue 3 · Vite · TypeScript · vue-router · axios（精简手写 UI，工业橙主题，无第三方组件库）｜ M6 引入，M14 补齐全部管理页 |

## 端口（避开 WMS 的 20011/5174/5432/6379）

| 服务 | Host 端口 | 容器内 |
|---|---|---|
| backend | 20021 | 20021 |
| frontend（M6） | 5184 | 80 |
| PostgreSQL | 5433 | 5432 |
| Redis | 6380 | 6379 |

- Swagger：`http://127.0.0.1:20021/swagger-ui.html`
- 本地测试账号：`admin / 1`

## 后端分层（`com.cayleywcs`）

| 包 | 职责 |
|---|---|
| `common.api` | 统一响应 `ApiResponse` / 分页 `PageData`·`PageSearch`·`PageSupport`（小表内存切片，大表可用数据库 COUNT + LIMIT/OFFSET）/ `IdRequest` |
| `common.exception` | 全局异常处理 `GlobalExceptionHandler` + `WcsException` + `ErrorCode` |
| `common.security` | `CurrentUser` |
| `config` | 安全/CORS、OpenAPI、`SchedulerConfig`（4 线程核心定时池 + Webhook/监控各单线程池）、`WcsMetrics`/`WcsRequestMetricsFilter`/`WebhookBacklogMetrics`（固定标签指标） |
| `auth` | 管理端 JWT 登录链路；预留 APISIX/Keycloak flag |
| `system` | 当前用户、用户/角色（登录用） |
| `health` | 健康检查 `/health` |
| `dict`（M1） | 数据字典：协议类型等枚举单一事实源 |
| `protocol`（M1） | 协议表 + 协议点位/字段映射 |
| `application`（M1） | 应用信息表、稳定 app_id/app_key、密钥重置；每个应用固定归属 |
| `openapi` | 对接应用 `POST /system/token` 颁发 7200 秒 access_token；开放业务采用 `app_id/app_key/access_token/request_id/data` JSON 封装，返回 `errcode/errmsg/request_id/timestamp/data`。逐次校验应用状态、密钥、固定归属和设备绑定权限；管理端 JWT 与回调签名独立。业务接口：`/open/task/*`、`/open/alarm/query`、`/open/snapshot` 与**共享采集网关只读** `/open/sensor/latest`、`/open/sensor/history` |
| `binding` | 应用绑定授权：`wcs_app_binding`(HTTP上位→已实现下位，完整点位合同及方向校验、禁自绑定) CRUD + **按应用整批授权**(`grant`/`grantedDownstreamIds`) + 下发越权判定(`isAllowed`/`assertAllowed`) + 只读遥测的应用级授权(`isGranted`/`grantedIds`，不钉点位合同) |
| `faultcode`（M1） | 故障码表 + 解析（未维护走统一兜底） |
| `connection`（M2/M12） | 连接治理：线程池 + 信号量 + 60s 超时回收 + 看门狗重连；**单机自愈**（M12）：`open/close` 落 `desired_state`（用户意图）、看门狗 rearm（FAILED+desired=open 冷却后重入重连 / desired≠open 释放槽）、`ConnectionRecoveryRunner`（启动+周期对账把 desired=open 未连应用拉起）、建连成功防御复位 `cmd_ResetFault=0`；`ManagedConnection` 保留连接建立时的只读点位列表与名称索引，重复名称取首项 |
| `adapter`（M2） | 常规协议适配器 SPI + 独立应用适配器（`ApplicationAdapterProvider` / `ApplicationAdapterCatalog`），在应用层选择仙工帧或 DR164 共享采集，不注册设备专用协议类型 |
| `dashboard` | [看板服务](backend/src/main/java/com/cayleywcs/dashboard/impl/DashboardServiceImpl.java)：已发布点位与缓存状态、按租户/账号/应用保存展示选择、当前协议、应用配置及点位集合校验 |
| `device`（M8/M9） | **设备类型 SPI**：`DeviceHandler`/`AbstractDeviceHandler`（advanceGuarded 故障闸+传输异常放弃、claim 占位、bumpStall 死等检测、payload 取值）/`DeviceHandlerRegistry`，按 `wcs_application.device_type` 路由（未知类型：保存时拒绝 + 运行期报警不静默）；实现：`task/StackerHandshakeStateMachine`(stacker/palletizer)、`device/conveyor`(输送线)、`device/lift`(电梯)、`device/autodoor`(自动门)。新增设备类型零改引擎，接入见 `docs/device-handler-template.md` |
| `task` | 设备协议调用记录、原生任务号和堆垛机握手状态机；无队列调度器；保留历史对账 |
| `program` | JS 任务树、10 个独立运行线程/进程、应用占用、运行快照/事件、参数 CAS 和 POST 管理接口 |
| `monitor`/`alarm`（M5） | WebSocket 实时推送 + 报警生命周期；`MonitorPusher` 使用 Spring 配置的 JSON 序列化器；管理端经 `POST /monitor/ws-ticket` 用 Bearer JWT 换一次性 30 秒握手票据，`/ws/monitor` 校验票据与 Origin，并在 JWT 到期时关闭连接 |
| `stats`（M11） | 运行统计：任务状态与故障码 SQL 聚合、完成任务时长按原逐行毫秒规则流式求均值；报警窗口查询只返回 TOP；连接日志按 JDBC 游标重放。多语句统计入口使用只读 `REPEATABLE_READ` 快照，保留 H2/PG 口径 |
| `webhook`（M13） | **主动回调（游标 outbox，崩溃安全）**：`WebhookScanner`（每 webhook×每源 keyset 游标 (last_update_time,id) 扫 task/alarm/chain 终态→分类事件→scope 匹配→插投递，游标推进到已处理最后一行）+ `WebhookDeliveryWorker`（HMAC 签名头 ts+nonce+sha256(body) POST，指数退避超 max-attempts 置 failed，SSRF：scheme+host allowlist+禁重定向；停机/中断后不启动本轮后续投递）+ `WebhookService/Controller` CRUD/投递查询 |
| `simulator`（M3/M9） | 堆垛机 OPC UA 仿真服务端（profile `simulator`）；**通用内存仿真** `DeviceSim`/`AbstractDeviceSim`/`DeviceSimRegistry`/`DeviceSimFactory`（按 device_type 建模）+ Stacker/Conveyor/Lift/AutoDoor 四种设备态；`SimulatorController` 故障注入/复位/快照按类型透传 |

## 文档

- **仙工 AGV 只读状态与三传感器连续采集（2026-11-12）**：[接入说明](docs/agv-readonly-telemetry.md)、[实施与验证日志](.logs/2026-11-12-agv-readonly-telemetry-implementation.md)。使用 `tcp` 协议与独立的 `seer_agv` / `dr164_sensor` 应用适配器，1004/1005/1020 状态缓存；独立四读块连续采集、12 指标、供电预热、6 秒陈旧、每网关 60 轮存储队列与 30 天历史；[V22](backend/src/main/resources/db/migration/V22__agv_continuous_telemetry.sql) 新增网关/最新值/历史表。三外设默认 Unit ID 80/1/2，红外 0x0000、暂定 0–600℃，目标 2 秒轮询、请求间隔 ≥250 ms。导航与其他运动写入尚未开放，传感器不创建 WCS 任务。新 API、服务、字段和测试路径均见接入说明。

- **现有 Docker 部署（2026-11-12）**：后端 `agv-navigation-20261112`、前端 `agv-navigation-20261112-ui1`，数据库 V27，发布配置在仓库外 `20261112-agv-navigation` 目录。仙工应用已启用 V3 状态与导航合同（协议 40、发布版本 18、45 个点位），IP 在应用界面维护，其他五个应用配置保留；见 [导航使用说明](docs/seer-agv-navigation.md) 和 [部署证据](docs/operations/2026-11-12-agv-navigation-evidence.json)。本次只替换前后端容器，PostgreSQL、Redis 容器和数据卷不变，沿用 Temurin 25.0.5+8 和完整 C2 编译。AGV 及三传感器仍分别使用通用 TCP 的 `seer_agv`、`dr164_sensor` 应用适配器；DR164 未配置时显示“待配置采集端点”。原有 [安全删除规则](docs/application-protocol-deletion.md) 继续生效。21:04 JST 曾再次发生 C2 编译线程崩溃，当时尚未关闭；故障在 2026-11-13 WSL 升级及用户确认后按已解决关闭，历史证据见 [复发证据](docs/deployments/2026-11-12-jvm-c2-recurrence-evidence.json) 与 [JVM 事故处理](docs/deployments/2026-11-12-jvm-c2.md)。初次接入见 [AGV 部署记录](docs/deployments/2026-11-12-agv-readonly.md)。
- **JVM 编译验证**：[后台 Dockerfile](backend/Dockerfile) 固定 JRE 版本和摘要，并使用 Node 检查 `/health`；[MyBatis C2 探针](scripts/jvm_c2_probe.py) 校验实际打包依赖的第 4 层编译和结果；[OpenJ9 探针](scripts/jvm_openj9_probe.py) 配合 [通用 JIT 参数/SQL 用例](scripts/jvm/MyBatisJitProbe.java) 验证另一套优化编译器。两者均不是事故的确定性复现器，不能用短期通过替代根因证明；OpenJ9 正式部署失败后，源码默认仍保留 Temurin，最新调查见 [跨运行时记录](docs/deployments/2026-11-13-jvm-cross-runtime.md)。
- **当前应用数据清理（2026-11-12）**：[清理与验证记录](docs/operations/2026-11-12-application-cleanup.md)。按用户要求保留 `PALLET_SIM`、`WMS-MAIN`、`SEER_AGV_01` 和振动/噪声/红外温度三个传感器，共 6 个应用；其余 19 个应用及关联任务、链、授权、独占协议、旧令牌和占用计数已在同一事务中删除。正式备份已完整恢复到 PG17 副本复验，28 项保留数据校验通过；WCS Redis 缓存已清空，后台已重启清除内存缓存。原发布镜像、现场端点与 V24 结构沿用。

- **统一应用与状态设置**：AGV v2 的 40 个业务状态点位与 3 个诊断报文点位，以及振动/噪声/红外温度三个独立应用的 10/1/1 个测量点位，统一在 [连接监控](frontend/src/views/ConnectionView.vue) 查看。三个传感器共用一个 DR164 TCP 采集器，独立启停。业务反馈只读，业务命令按维护模式、物理空闲、任务占用、当前协议及配置是否已变化判定是否允许设置；所有条件后台复验。实现、V23、接口与测试入口见 [接入说明](docs/agv-readonly-telemetry.md#应用点位与状态设置)。
- **实时看板与应用适配器（2026-11-12）**：[DashboardDeviceCard](frontend/src/components/DashboardDeviceCard.vue) 根据实际点位显示两列有边框网格，长数组/文字自动换行，400px 高卡片内滚动；右上“看板展示编辑”支持中文点位复选，选择按账号和应用保存，状态移至应用名称同一行。[pointLabels](frontend/src/utils/pointLabels.ts) 保留人工维护的中文名，并为旧 PLC 自动别名提供中文说明。[V24](backend/src/main/resources/db/migration/V24__application_adapters_and_dashboard.sql) 将 `seer_tcp` / `sensor_gateway` 归并为通用 TCP，应用管理独立选择报文适配器；[应用适配器目录](backend/src/main/java/com/cayleywcs/adapter/ApplicationAdapterCatalog.java) 校验协议、设备类型和方向。API、结构、迁移与测试见 [实现说明](docs/dashboard-and-application-adapters.md)，执行及验收见 [本次日志](.logs/2026-11-12-dashboard-adapters.md)。
- **点位状态面板与逐点设置**：[`PointStatePanels`](frontend/src/components/PointStatePanels.vue) 将 AGV 状态按定位/运动/导航展示为卡片，传感器按测量项目分区；界面分区不引入协议点位分组字段。可写卡片旁提供“设置”，[`PointValueEditor`](frontend/src/components/PointValueEditor.vue) 按数值、布尔、枚举、文字、数组类型打开编辑窗口；只读项展示权限，暂不允许设置时说明原因。命令值不冒充设备反馈。[`statePoints`](frontend/src/utils/statePoints.ts) 负责类型校验、无损 64 位整数、数据过期和自动门互斥联动；断线或撤权禁用提交，协议或应用配置变化取消旧编辑。验证入口：[`8 组纯函数测试`](frontend/tests/state-points.test.mjs)、[`独立页面夹具`](frontend/tests/state-panels-fixture.mjs)（仅回环监听，无设备转发）及 [`本次日志`](.logs/2026-11-12-state-panels.md)。
- **状态窗口显示密度**：[状态窗口](frontend/src/views/ConnectionView.vue) 随视口铺开、四周保留 8px，点位区域占满剩余高度；[卡片](frontend/src/components/PointStatePanels.vue) 保持分组与内容顺序，最小宽度 220px、内边距 6/10px、间距 6px，数值字号 19px。实际 1280×720 页面为每行 5 个点位，同屏完整卡片由前版 12 个增至 19 个，首卡高度约 155→113px；数据、权限及设置入口保留。构建、类型检查与当前 Docker 页面验收见 [进一步紧凑布局日志](.logs/2026-11-12-state-panels-dense.md)；前次扩大窗口记录见 [紧凑布局日志](.logs/2026-11-12-state-panels-compact.md)。
- **AGV 看板中文术语**：[`agvLabels.ts`](frontend/src/utils/agvLabels.ts) 集中维护设备枚举及连接、采集、存储状态的中文说明；[状态设置](frontend/src/views/ConnectionView.vue) 使用协议点位中文名称并显示原字段编码。实时看板的 AGV 状态同步使用“状态采集中”等术语；解释边界见 [接入说明](docs/agv-readonly-telemetry.md#看板中文术语)。

- **仙工 AGV 运动与三传感器连续监测对接方案（2026-11-12）**：[`docs/plans/2026-11-12-agv-motion-sensor-integration-plan.md`](docs/plans/2026-11-12-agv-motion-sensor-integration-plan.md)。依据当前任务/协议/连接源码、`seer-agv-operator` 和三传感器说明书，首期采用单车、单执行实例，WCS 直连 SRC 站点导航与 DR164 单连接串行采集；明确 AGV 专属执行/恢复策略、协议模板、质量与工况、数据表、POST 接口和阶段验收，预留到站采集。只读与连续监测软件模块已实施并部署；导航闭环和到站采集尚未实施。
- **协议点位与统一 payload 改造计划（2026-10-13）**：[`docs/plans/2026-10-13-protocol-point-contract-plan.md`](docs/plans/2026-10-13-protocol-point-contract-plan.md)，包含点位维护、请求/响应方向、跨协议类型匹配、绑定版本治理、WMS 联动及真实协议仿真验收；已完成实施，当前状态见本文点位合同说明与对应验收证据。
- **系统架构与任务优先级**：[`架构说明`](docs/architecture/wcs-system-architecture.md)、[`高清架构图`](docs/architecture/wcs-system-architecture.png)、[`矢量架构图`](docs/architecture/wcs-system-architecture.svg)。覆盖当前HTTP接入、单进程后台模块、多设备驱动、多协议适配、监控回调和存储；说明优先级在同设备待派工队列中的生效条件，以及在飞任务和任务链的边界。当前Docker配置读取和19项现有测试验证见 [`核验记录`](docs/reviews/2026-10-13-architecture-priority-evidence.json)。
- **堆垛机任务执行时序**：[`时序说明`](docs/architecture/stacker-task-sequence.md)、[`PNG原图`](docs/architecture/stacker-task-sequence.png)、[`SVG原图`](docs/architecture/stacker-task-sequence.svg)。依据当前HTTP到OPC UA堆垛机实现说明异步受理、调度、参数写入、执行及完成确认、结果先保存、清零空闲和终态通知；图嵌入正式开放API文档的下发单任务一节，核验见 [`时序图文档验证`](docs/reviews/2026-10-13-stacker-sequence-document-evidence.json)。
- **堆垛机故障回传与原始OPC UA核查**：[`实际实验报告`](docs/reviews/2026-10-13-wms-stacker-fault-report.md)、[`机器证据`](docs/reviews/2026-10-13-wms-stacker-fault-evidence.json)及[`原始协议对照`](docs/reviews/2026-10-13-stacker-opcua-conformance.md)。当前Docker WMS到真正Milo OPC UA的48项号码逐项传递通过，补测多故障、数组末槽、执行中故障和恢复过账；WMS只接收首个任务故障码并跳过实时报警。实测确认正常复位48被判失败、PLC心跳冻结不告警，任务号原生类型与反馈枚举仍有协议差异，当前不能认定完全符合原始资料。原连接已恢复，测试业务数据保留。
- **《礁盘工业WCS开放API接口文档》**：[`docs/礁盘工业WCS开放API接口文档.docx`](docs/礁盘工业WCS开放API接口文档.docx)。按当前 WMS API 文档版式编写，依据当前代码和联调数据说明令牌获取、六个开放业务接口、回调、数据模型、相关枚举和错误码。说明文字中的字段采用中文在前、空格后接英文标识的形式；字段表、接口路径和调用实例保留原始标识。下发单任务一节新增当前堆垛机时序图，文字、真实目录页码及逐页排版验证见 [`最新文档验证`](docs/reviews/2026-10-13-stacker-sequence-document-evidence.json)。
- 应用令牌实现：[`ApplicationTokenService`](backend/src/main/java/com/cayleywcs/openapi/ApplicationTokenService.java)、[`ApplicationTokenFilter`](backend/src/main/java/com/cayleywcs/openapi/ApplicationTokenFilter.java)，迁移 [`V16__open_application_token.sql`](backend/src/main/resources/db/migration/V16__open_application_token.sql)。原逐请求 AppKey 签名不再作为开放接口认证入口。
- 定向验证：[`ApplicationTokenIntegrationTest`](backend/src/test/java/com/cayleywcs/openapi/ApplicationTokenIntegrationTest.java) 与既有 `ReconcileAuthTest` 验证真实 HTTP 令牌生命周期、身份不匹配和设备授权边界。
- Docker 部署、WMS 联调、令牌重启持久性及文档字段验证见 [`2026-10-12-open-api-token-integration-evidence.json`](docs/reviews/2026-10-12-open-api-token-integration-evidence.json)，执行记录见 [当日联调日志](.logs/2026-10-12-wcs-application-token-integration.md)。

- **WCS 优化方案（审核修订版，2026-09-29）**：[`docs/optimization-proposal-2026-09-29.md`](docs/optimization-proposal-2026-09-29.md)（分页/索引/统计/监控优化边界；补齐活动报警 WS 帧、WS 握手访问控制、调度池绑定、停机中断和统计快照约束；实施与验收记录见同日 `.logs/2026-09-29_wcs-optimization-implementation.md`）。

优化实施进度：A 的任务/报警/链列表改为数据库 COUNT + LIMIT/OFFSET，入口使用只读 `REPEATABLE_READ`；[`DatabasePaginationTest`](backend/src/test/java/com/cayleywcs/common/api/DatabasePaginationTest.java) 与 [`PageSnapshotPostgresTest`](backend/src/test/java/com/cayleywcs/common/api/PageSnapshotPostgresTest.java) 分别验证固定分页和 PG 并发快照。B 的 [`V15__optimization_indexes`](backend/src/main/java/db/migration/V15__optimization_indexes.java) 根据隔离库 10 万行执行计划添加派工及单应用连接日志索引，PG 并发建索引使用会话级 Flyway 锁，H2 使用等效普通索引。C 的统计按 SQL 聚合和流式读取，由 [`StatsWindowEquivalenceTest`](backend/src/test/java/com/cayleywcs/stats/StatsWindowEquivalenceTest.java) 及可选真实 PG 快照、游标测试覆盖。D 的看板采用单飞轮询、WS 完整帧/seq/过期检测、12 秒无帧主动重连、票据握手及断线恢复；真实握手与报警生命周期由 [`MonitorWebSocketIntegrationTest`](backend/src/test/java/com/cayleywcs/monitor/MonitorWebSocketIntegrationTest.java) 验证。E/F 的调度分池、Webhook 中断处理、连接点位名称索引由定向测试覆盖。G 的指标通过需 JWT 的 `/actuator/metrics` 查询，积压每分钟采样；[`WcsMetricsIntegrationTest`](backend/src/test/java/com/cayleywcs/config/WcsMetricsIntegrationTest.java) 覆盖端点权限与指标生成。后端全套测试、前端构建、真实 PG/Redis 冒烟与 OPC UA 仿真联调通过；生产数据规模、深页和长游标负载仍需在部署前评估。
- **Postman 联调集合**：`docs/CayleyWCS-WMS-Loop.postman_collection.json`（包含应用令牌获取、公共 JSON 封装、独立任务号与状态查询）。
- **《礁盘工业WCS使用功能说明书》**：`docs/礁盘工业WCS使用功能说明书.docx`（参考 WMS 说明书结构，按代码梳理全部模块/接口/数据表 + 业务逻辑图/握手时序/连接状态机）。
- 生成器（python-docx + PIL，同 WMS 套路）：`docs/manual_assets/build_wcs_manual.py`，运行即重建文档与图（`docs/manual_assets/rendered/*.png`）；点位表字段已同步V20，移除旧读写字段。

## 数据库

Flyway 迁移位于 `backend/src/main/resources/db/migration/`：

| 文件 | 内容 |
|---|---|
| `V1__wcs_schema.sql` | 全部表：认证、`wcs_dict_*`、`wcs_protocol`/`wcs_protocol_point`、`wcs_application`、`wcs_fault_code`、`wcs_task`、`wcs_alarm`、`wcs_connection_log`、`wcs_message_log` |
| `V2__seed_dict_and_admin.sql` | 管理员 admin/1 + 协议类型/方向/任务/连接状态等字典种子 |
| `V3__seed_stacker_protocol.sql` | 堆垛机标准协议(6.18 修订版) + 27 点位(DBW0–182) + 故障码 1–48 种子 |
| `V4__seed_pallet_opcua_app.sql` | **礁盘工业码垛机** OPC UA 协议(NodeId 寻址 `ns=3;s="WCS_Task"."<组>"."<字段>"`) + 应用 + 点位/故障码(克隆自 6.18)。适配器 `StackerOpcUaAdapter`(PLC4X OPC UA + WCS_Heart 主动心跳) |
| `V5__seed_opcua_sim_app.sql` | **码垛机OPCUA仿真** 协议+应用(`PALLET_SIM`)，指向内置 Milo 仿真器(`ns=2;s=WCS_Task.<组>.<字段>`)，用于无硬件 OPC UA 联调 |
| `V6__seed_app_binding.sql` | **应用绑定授权表** `wcs_app_binding`(上位侧→下位侧)。dispatch 越权防护依赖此表（建表时含自绑定种子，V8 已清除） |
| `V7__seed_wms_upstream_app.sql` | **上位 WMS 主系统** 应用(`WMS-MAIN`,`direction=upstream`,`ak_wms_main`) + 授权它指挥全部下位设备，作为「上位侧应用指挥下位侧应用」的示例 |
| `V8__app_centric_binding.sql` | **去除自绑定**：删除全部 `upstream==downstream` 行。绑定语义保持「上位侧→下位侧」但**不按 direction 锁方向**（任意应用皆可任一侧，含「下位→下位」），仅禁止自指 |
| `V9__device_type_and_task_version.sql` | **M8**：`wcs_application.device_type`（默认 stacker；字典 `device_type` 十项，agv/shuttle 预留电量语义）+ `wcs_task.version` 乐观锁列；存量订正（PALLET01/PALLET_SIM→palletizer，upstream 应用→none）在本迁移内完成，不改历史文件 |
| `V10__seed_conveyor_lift_door.sql` | **M9**：输送线/电梯/自动门三套 `sim` 协议 + 点位 + 故障码 + 仿真应用（`CONVEYOR_SIM`/`LIFT_SIM`/`DOOR_SIM`，各带 `device_type`）+ WMS-MAIN 上位授权 |
| `V11__task_chain.sql` | **M10**：`wcs_task_chain` 链表（chain_no 幂等唯一索引 + version 乐观锁 + upstream_app_id 下发者 + segments JSON）；`wcs_task` 加 `chain_id/seq_no/retry_count/max_retry` + `(chain_id,seq_no)` 唯一索引；`wcs_application` 加 `work_mode`（normal/paused/maintenance）/`dispatch_strategy`（priority/fifo）；三组字典 |
| `V12__failure_policy.sql` | **M11**：`wcs_application` 加 `failure_policy`（manual 转人工/auto_retry 自动重试，上限=任务 `max_retry`>0 ? 任务级 : 应用 `max_retry`——该列自此承担任务重试默认上限语义）+ `task_stale_seconds`（在飞停滞超时，0=关）；字典 + `task_type=charge` 充电预留 + message_log 时间索引 |
| `V13__desired_state.sql` | **M12**：`wcs_application` 加 `desired_state`（open/closed，用户连接意图，重启后 `ConnectionRecoveryRunner` 据此自动恢复）+ 字典 |
| `V14__webhook_and_sign_v2.sql` | **M13**：`wcs_webhook`（订阅：url/secret/event_types/scope_app_ids）+ `wcs_webhook_cursor`（每源独立 keyset 游标）+ `wcs_webhook_delivery`（投递记录，唯一键 webhook×event×biz 幂等）+ `wcs_application.min_sign_version`（签名 v2 灰度强制） |
| `V15__optimization_indexes.java` | **优化**：PostgreSQL `CREATE INDEX CONCURRENTLY` 部分/覆盖索引（待派工优先级、单应用状态变更日志）；H2 等效前缀索引。PG 失败遗留的无效同名索引可在重试时重建，Flyway 使用 `spring.flyway.postgresql.transactional-lock=false` |
| [`V20__remove_point_rw.java`](backend/src/main/java/db/migration/V20__remove_point_rw.java) | 删除点位旧读写字段和对应字典，清理已发布点位快照，保留发布身份及所有其他定义；读写由方向、用途及驱动决定 |
| [`V24__application_adapters_and_dashboard.sql`](backend/src/main/resources/db/migration/V24__application_adapters_and_dashboard.sql) | 设备专用协议分类归并为 TCP，应用保存独立报文适配器；新增按租户/账号/应用隔离的看板点位选择表，点位、发布身份和业务记录保留 |
| [`V25__application_owned_protocols.java`](backend/src/main/java/db/migration/V25__application_owned_protocols.java) | 应用拥有协议；新增复合外键约束，拆分共享旧协议并保留业务引用，无引用旧协议作为只读历史模板保留 |
| [`V36__h5u_stacker_simulator_contract.java`](backend/src/main/java/db/migration/V36__h5u_stacker_simulator_contract.java) | 将内置回环 `PALLET_SIM` 升级为西安理工汇川 H5U 协议。保留点位 ID 和历史发布快照。有在飞任务、占用或固定授权的应用保留原发布版本。 |
| [`V36_1__explicit_h5u_application_adapter.java`](backend/src/main/java/db/migration/V36_1__explicit_h5u_application_adapter.java) | 为已选用汇川 OPC UA 快照的堆垛机应用显式选择 `h5u_stacker`，推进应用配置代次。复用原协议、快照、点位和故障表。 |

## 西安理工汇川 H5U 堆垛机

[`MiloOpcUaTransport`](backend/src/main/java/com/cayleywcs/adapter/opcua/MiloOpcUaTransport.java) 将写入请求编码为仅含数值的 `DataValue`（掩码 `0x01`）。Milo 0.6.14 需要使用 `StatusCode.GOOD` 作为构造参数，编码器才会省略状态字段。实机 H5U 接受纯 `Int16` 心跳值，携带额外状态字段时返回 `Bad_WriteNotSupported`。[写入编码回归](backend/src/test/java/com/cayleywcs/adapter/opcua/MiloOpcUaTransportEncodingTest.java)

下位堆垛机应用显式选择「汇川 H5U 堆垛机适配器」。[`H5uStackerAdapterProvider`](backend/src/main/java/com/cayleywcs/adapter/plc4x/H5uStackerAdapterProvider.java) 按应用选择驱动。[`MiloOpcUaTransport`](backend/src/main/java/com/cayleywcs/adapter/opcua/MiloOpcUaTransport.java) 提供 OPC UA 会话、证书、批量读写和订阅，驱动负责设备的心跳、任务号与故障反馈。通用 OPC UA 应用从常规提供器使用 PLC4X。

协议类型为 OPC UA。[`H5uStackerContract`](backend/src/main/java/com/cayleywcs/adapter/plc4x/H5uStackerContract.java) 定义 `stacker` 模板第 2 版的 12 个命令点（D100–D111）和 15 个状态点（D150–D170）。[`H5uStackerOpcUaAdapter`](backend/src/main/java/com/cayleywcs/adapter/plc4x/H5uStackerOpcUaAdapter.java) 建立单会话，按 150 ms 将状态区加入同一个订阅。六个速度、测距点使用 OPC UA Float，D170 为单个 Int16 故障码。已定义的 47 个报码在 [H5U 故障表](backend/src/main/resources/stacker/h5u-fault-codes.tsv) 中维护，含义留空的正数报码以原值产生「未配置设备码」报警。

[`StackerHandshakeStateMachine`](backend/src/main/java/com/cayleywcs/task/StackerHandshakeStateMachine.java) 先批量检查联机自动、无故障和任务空闲，再依次写取放位、货口、任务号、任务类型。PLC 任务状态 0、1、2 对应确认位 1、0、2。PLC 确认回到空闲后，清零除 `WCS_Heart` 之外的命令点。两端心跳每 5 秒交替。PLC 心跳连续 15 秒未变判为通讯断开。转库的命令值为 3、反馈值为 4，移动的命令值为 4、反馈值为 3。

执行中读到 D170 非零时，WCS 将任务置为失败，并保留 PLC 原始报码。界面通过 [`POST /alarm/reset-fault`](backend/src/main/java/com/cayleywcs/alarm/AlarmController.java) 发出 `cmd_ResetFault` 脉冲。汇川 H5U 的活动报警以 D170 有效反馈为准。复位仍报码或 PLC 失联时保留报警，反馈为 0 后解除。按任务用途使用的坐标和出入库货口须落在工作簿值域内。WCS 沿用未使用命令参数可填 0 的做法，工作簿未说明这一用法。

在「应用管理 → 编辑应用 → OPC UA 连接设置」维护服务地址 `endpoint`、请求超时 `requestTimeoutMs`（默认 5000 毫秒）、安全策略和任务号编码。[`连接设置表单`](frontend/src/components/H5uConnectionFields.vue) 将参数保存在应用的 `conn_params` 中。

现场接入时，在真实堆垛机应用下复制 `PALLET_SIM` 当前协议和故障表，用 PLC Browse 得到的 NodeId 替换仿真地址，校验当前定义后在应用中选用该协议。生产默认使用 `Basic256Sha256` 签名加密。在连接设置的证书字段中维护容器内 PKCS#12 路径 `opcuaKeyStore`、口令环境变量名 `opcuaKeyStorePasswordEnv`、密钥别名 `opcuaKeyAlias`（默认 `wcs`）、客户端 URI `opcuaApplicationUri` 和信任目录 `opcuaTrustDirectory`。容器运行环境提供证书文件和口令，PLC 信任客户端证书。现场任务号默认使用 1–32767。PLC 确认按 16 位字解释任务号后，可用 `uint16_bits` 设置 1–65534。保存已打开且空闲的堆垛机连接参数后，WCS 按原连接意图重新连接。

## 无硬件 OPC UA 联调（Milo 仿真服务端）

```powershell
docker compose up -d postgres redis
cd backend
mvn spring-boot:run "-Dspring-boot.run.profiles=local,simulator"   # 启动 Milo OPC UA Server：opc.tcp://127.0.0.1:4840/cayleywcs/stacker
```

在连接监控页打开 **堆垛机 OPC UA 仿真（`PALLET_SIM`）**，或调用 `POST /connection/open`。[`OpcUaStackerSimulator`](backend/src/main/java/com/cayleywcs/simulator/OpcUaStackerSimulator.java) 的 `ns=3` 对应 H5U，可运行程序协议节点，验证任务号、握手和故障报警。使用 `POST /simulator/inject-fault {"appId":999001,"code":56}` 注入报警，再对 `PALLET_SIM` 执行解除报警。历史仿真协议继续使用 `ns=2` 与仿真 ID `999002`。

> `docker logs -f cayleywcs-backend` 可查看取放地址、货口、任务号、任务类型、确认位的 OPC UA 写入顺序。H5U 原生任务号 65534 表示为 Int16 值 −2，WCS 业务结果仍为 65534。日志省略周期性心跳写入。
>
> 看当前寄存器值用 `POST /simulator/snapshot {"appId":999001,"code":0}`（code 必填）；看历史逐字段用 `POST /audit/message-log/list {"appId":<设备id>,"limit":40}`。

> 注：jsonb 字段(`conn_params`/`data_format`/`payload`)用 `Map<String,Object>`（Spring Boot 4 = Jackson 3，避免与 MyBatis-Plus Jackson 2 的 `JsonNode` 跨版本冲突）；PLC4X 连接非并发安全，读写已在 `Plc4xAdapter` 串行化。

JSON 字段（`data_format`/`conn_params`/`payload` 等）以 text 存储，由 MyBatis-Plus `JacksonTypeHandler` 序列化，PG 与 H2 测试双兼容。

## 本地运行

```powershell
# 1) 起依赖
docker compose up -d postgres redis
# 2) 起后端（local profile；联调加 simulator）
cd backend
mvn spring-boot:run "-Dspring-boot.run.profiles=local"
```

完整容器编排（pg `5433` + redis `6380` + backend `20021` + frontend `5184` 四容器）：

```powershell
Copy-Item .env.example .env          # 可选，缺省走 compose 默认值
docker compose --profile full up -d --build
```

[Compose](docker-compose.yml) 启动前端前会等待后端镜像自带的 [`/health` 检查](backend/Dockerfile) 通过。前端重启策略为 `unless-stopped`，后端异常退出最多重试 3 次（`on-failure:3`）。

直接批量启动已有容器时，[nginx](frontend/docker/nginx/default.conf.template) 通过 Docker DNS 动态解析后端服务名，缓存有效期为 10 秒。后端尚未上线时仍能访问前端首页；后端上线或更换 IP 后，新的 API 请求和 WebSocket 握手会转到当前地址。`/api/` 转发时去掉前缀，`/ws/` 保留路径。已打开的看板连接由[前端重连逻辑](frontend/src/views/DashboardView.vue)恢复。

- 后端容器默认带 **`simulator` profile**（`SPRING_PROFILES_ACTIVE`）——内置 Milo OPC UA 仿真器随后端同进程启动（容器内 `127.0.0.1:4840` 自连），开箱即可跑 Postman 下发闭环。
- 对接**真实 PLC** 时关掉仿真器：`.env` 设 `CAYLEYWCS_BACKEND_PROFILES=`（置空）后重建。
- 验证：`GET http://127.0.0.1:20021/health` → `UP`；前端 `http://127.0.0.1:5184`；账号 `admin/1`。

## 进度

| 里程碑 | 状态 | 说明 |
|---|---|---|
| M0 脚手架 | ✅ 完成 | 认证(JWT,admin/1)、健康、Flyway(V1-V3)、Docker 骨架、全局异常处理；编译+H2 上下文通过 |
| M1 配置中台 | ✅ 完成 | dict/protocol/protocol_point/application(双向 AppKey)/faultcode CRUD + 故障码解析；堆垛机协议+点位+0-27 故障码种子；`SchemaSeedTest` 通过 |
| M2 适配器+连接池 | ✅ 完成 | 适配器 SPI(Adapter/Factory/Template/Strategy)+ 连接治理(信号量/线程池/60s 超时回收/看门狗/状态机)；适配器实现：**OPC UA/Modbus TCP/S7(Apache PLC4X)、MQTT(Paho v5)、HTTP(JDK)、TCP(Socket)、loopback**；`ConnectionManagerTest` 通过 |
| M3 仿真器+审计 | ✅ 完成 | 审计落库(连接事件→`wcs_connection_log`、手动读写→`wcs_message_log`)；**内存堆垛机仿真器**(sim 适配器) `StackerSimEndToEndTest` 通过；**Milo OPC UA 线上仿真服务端**(`OpcUaStackerSimulator`，profile `simulator`)已落地——真·OPC UA 端到端联调通过(PLC4X→Milo：连接/心跳/读状态/写命令/三段握手/注故障) |
| M4 任务调度 | ✅ 完成 | `wcs_task` CRUD + **堆垛机三段握手状态机**(检查→下发→执行确认→等待→完成确认→清零) + 任务引擎(设备级单飞@Scheduled) + `/open/task/dispatch`(AppKey,幂等)；`StackerHandshakeTest`(完成+故障失败)通过 |
| M5 监控+报警 | ✅ 完成 | 报警生命周期(产生/确认/清除/历史+去重) + **故障码→报警联动**(轮询故障边沿→查故障表→报警,未维护走兜底) + 连接断开/恢复联动 + **WebSocket 实时推送**(`/ws/monitor` 连接快照/槽位/活动报警)；`AlarmFlowTest` 通过 |
| M4/M5 协议对齐加固 | ✅ 完成 | ① 故障码数组扫描：`detectFaultEdge` 支持 `ARRAY[1..60] OF INT`(真实PLC)与标量(仿真)双模式，多码边沿检测逐个发事件；`StackerHandshakeStateMachine` 新增 `readFirstFaultCode` 数组感知读取 + `doCheck` 改用 `hasActiveFault`。② 任务下发顺序对齐 6.18 协议：地址(排/列/层)→货口→任务号→**最后写任务类型**。③ 故障复位：新增 `ConnectionManager.resetFault`(写 `cmd_ResetFault` 1→0 电平握手) + `POST /alarm/reset-fault` 接口 + 仿真器 `handleResetFault`。26 用例全绿。 |
| M6 Vue 前端 | ✅ MVP 完成 | Vue3+Vite+TS 精简脚手架(reefplex 风)：登录 + **协议管理/应用管理(AppKey)/授权绑定/绑定明细/连接监控/实时看板(WebSocket)** 6 页；`npm run build` 通过。其余页(字典/故障码/任务/报警中心/统计/Webhook)于 M14 补齐 |
| M7 测试/文档 | ✅ 基本完成 | 架构约束+接口契约测试(全 POST+JSON/Service 接口+impl/Mapper)、前端 Dockerfile+nginx 模板+compose frontend 服务、父级 `cayley_project` 注册表登记。allinone 单容器镜像列为可选项 |
| M8 内核重构 | ✅ 完成 | **设备类型 SPI**（`device` 包，stacker/palletizer 首个 handler，`DispatchRequest` 加 `payload` 通用参数）+ **并发地基修复**（调度池 `spring.task.scheduling.pool.size=4`、tick 只扇出 worker 池防慢设备饿死全局、`wcs_task.version` 乐观锁防取消/推进丢失更新）+ **确认步重入修复**（`doConfirmExecute` 按 `status_TaskNum` 归属核对续推，防崩溃/冲突窗口活锁）+ **开放接口越权补齐**（`OpenAccessGuard`：query/snapshot 须自查或绑定授权，`appId` 缺省收敛为授权集）+ 仿真注册表泛化（`DeviceSim`/`DeviceSimRegistry`）。V9 迁移 |
| M8 对抗审查加固 | ✅ 完成 | 5 镜头×2 反驳者多智能体审查后修复：① **cancel 竞态占位提交**——执行确认（不可回滚设备写）前先以乐观锁 `claim` 落库赢版本，管理端取消赢了则本步废弃、设备零写入；② **传输/生命周期异常不落终态**——连接拆除/读写超时/停机中断只放弃本步下轮续推（原 catch-all 会把执行中任务误判 FAILED），配合引擎**优雅停机**（先 `awaitTermination` 再放行连接销毁）；③ 重入归属核对改**等值匹配**（含 0==0，task_no 无数字不再误判）；④ **复位防护**：确认前回读命令区任务号不符→回退重写参数（防 PLC 复位后以清零坐标起动）；等待完成期间 `status_Task` 回 0 连续 3 轮→判失败（防无限空转饿死队列）；⑤ 越权可见集**按租户过滤**（`grantedDownstreamIds(upstream, tenant)` 与 `isAllowed` 口径一致）；V9 字典种子补 not-exists 守卫（棕地防重复） |
| M9 新设备类型·仿真先行 | ✅ 完成 | 设备类型 SPI 泛化落地：`AbstractDeviceHandler` 提炼 `advanceGuarded` 模板（故障闸+传输异常放弃+M8 全部加固复用）；新增 **输送线/电梯/自动门** 三种 handler（`device/conveyor|lift|autodoor`，各自步枚举+claim占位+死等检测，任务参数走 `payload`）；仿真泛化 `AbstractDeviceSim` + Conveyor/Lift/AutoDoor 内存态 + `DeviceSimFactory` 按类型建模，`SimAdapter`/`SimAdapterProvider`/`SimulatorController` 全部按 device_type 透传（保留堆垛机门面向后兼容）；V10 三设备 sim 种子 + 上位授权绑定。接入指南 `docs/device-handler-template.md`（穿梭车/机械手/打包机留模板） |
| M10 智能任务编排 | ✅ 完成 | **一对多任务链**（`wcs_task_chain` 独立表 + materialize-on-bind：段定义存链行 JSON，编排器选中设备后才物化子任务，`app_id` 保持 NOT NULL 不破幂等/对账/索引）+ **多对多候选组选机**（idle_first 空闲优先→最少积压→全忙等待 / round_robin 无状态取模）+ **可配派工策略**（priority/fifo 按应用路由）+ **队列管理**（`/task/pause-app|resume-app`(work_mode 停新派工在飞跑完)、`/task/reprioritize`、`/task/retry`）+ 开放接口 `/open/chain/dispatch`（**每段全量绑定授权**，chain_no 幂等）/`/open/chain/query`（按下发者收敛）；管理端 `/chain/{list,detail,cancel}`（级联取消）。并发立法：引擎唯一推进者/编排器只插子行改链行消费已提交终态/管理 API 全走 version；物化前先赢链行版本（claim 模式），段严格串行无 hold-and-wait 不死锁。V11 迁移 |
| M11 设备维护与统计 | ✅ 完成 | **失败处理策略**：`failure_policy=auto_retry` 时 `TaskRecoveryScheduler` 退避（`cayleywcs.task.retry-backoff-ms`）后自动重派独立任务（`resetForRetry` 原语，乐观锁保护）；链段重试由编排器在链级挂钩（同一原语，chain_id 判空天然分工），耗尽才链 failed 转人工。**在飞停滞检测**：`task_stale_seconds`>0 时 last_update_time 停滞超时 → 判 failed+报警(-4)——引擎每步 save 都 touch，停滞时长即无进展时长（连接断开引擎不推进，天然覆盖设备失联）。**统计三接口**（`stats` 包，Java 聚合）+ **报文留存清理**（`MessageLogCleaner` 每日 cron 按 `message-log-retention-days` 清理，connection_log 供统计重放不清）。维护语义（work_mode 停新派工/在飞跑完/选机排除）已在 M10 落地，本期补 failure/stale 维度。V12 迁移 |
| M12 高可用·单机自愈 | ✅ 完成 | **期望态持久化**：`ConnectionManager.open` 入口先落 `desired_state=open`（用户意图非执行结果，建连失败只影响实际态+报警）、`close` 先落 `closed` 防被自动拉起；`ApplicationService.updateDesiredState` 只更该列。**启动/周期恢复**：`ConnectionRecoveryRunner`（ApplicationRunner 后台线程启动恢复 + `@Scheduled` 对账，扫 `desired=open && !isOpen` 逐个 try-open，槽满报警不阻断）。**看门狗 rearm（F4）**：FAILED+desired=open 距上次失败超 `reconnect-rearm-cooldown-ms`(默认60s) → retryCount 清零回 DISCONNECTED 重入重连（保连接实例与轮询 worker，续跑靠 M11 再收养）；FAILED+desired≠open → 释放槽位（防 FAILED 永久占槽）。**重入收尾**：建连成功防御写 `cmd_ResetFault=0`（清崩溃遗留复位脉冲）。职责边界：恢复器只处理**不在连接表**的应用，看门狗只处理表内 FAILED，以 isOpen 互斥不重复建连。双机热备设计见 `docs/ha-active-standby-design.md`（仅文档：Redis 租约+fencing/appId 分片/接管流程/脑裂防护）。V13 迁移 |
| M13 系统对接增强 | ✅ 完成 | **Webhook 主动回调**（免轮询）：游标 outbox（`WebhookScanner` keyset 游标扫 task/alarm/chain 终态→投递记录；`WebhookDeliveryWorker` HMAC 签名 POST+指数退避+SSRF 防护），管理端 `/webhook/**` CRUD。**签名 v2**（`AppKeySigner.signV2` body 纳签闭合篡改边界，`min_sign_version` 按应用灰度强制）。**OpenAPI 分组**（open 组仅 `/open/**`）+ 第三方对接文档 `docs/open-api-guide.md`（AppKey 申请→v1/v2 签名→dispatch→webhook 验签→对账算法→错误码）。ERP/其他厂商系统对接 = 注册 upstream 应用 + 此文档。V14 迁移 |
| M14 前端管理补齐 | ✅ 完成 | 6 个管理页随后端能力落地：**任务队列**(`TaskView` 任务/链两 tab、取消/重试/改优先级/暂停恢复派工、链段下钻)、**报警中心**(`AlarmView` 活动/历史、确认/清除/故障复位)、**运行统计**(`StatsView` 汇总卡+设备利用率条+报警TOP+失败故障码TOP，设备/时间窗过滤)、**故障码**(`FaultCodeView` 按协议维护)、**Webhook**(`WebhookView` CRUD+事件勾选+作用域+投递记录排障)、**数据字典**(`DictView` 类型/项两级 CRUD)；应用管理加 **device_type** 选择（联动 M8/M9 设备类型 SPI）；实时看板增强设备类型/工作模式(维护/暂停)标注 + 进行中任务链面板。`api/wcs.ts` 扩展全部接口封装、路由/菜单补齐。`npm run build` + `vue-tsc --noEmit` 均通过；**活后端端到端冒烟 27/27**（Postgres17+Redis 容器，Flyway V1–V14 干净迁移→登录→开连接→输送线仿真派工执行至 completed→webhook 订阅+投递记录 outbox→注故障报警联动+ack→统计出数），冒烟发现并修复 2 处前端状态字面量错配：报警确认态后端为 `ack`（非 `acked`）、webhook 投递成功态后端为 `ok`（非 `delivered/success`） |
| M13 对抗审查加固 | ✅ 完成 | 4 镜头审查后修复：① **游标全精度化**——`watermark_millis` 毫秒截断致亚毫秒行反复重扫，改 `watermark_time timestamp(6)` 全精度；② **滞后窗口（P2 丢事件）**——事务「先取 now 后延迟提交」的低 lut 行会越过游标被永久跳过，改为只处理 `lut<=now-lag`(默认2s)，行「稳定」lag 后才投递；③ **游标起点=订阅时刻（P2 洪泛）**——新 webhook 从 `create_time` 起投递，不回放全部历史（顺带消除测试跨类串扰）；④ **v2 body 有界读（P1 OOM）**——签名校验读 body 加 `max-body-bytes`(默认1MB)上限，超限拒；⑤ v2 摘要改**原始字节** SHA256（非 UTF-8 转换往返）；⑥ keyset (last_update_time,id) 索引；⑦ 链旁路下发(upstream=0)广播给订阅者；⑧ SSRF 纵深 `block-private-hosts`（opt-in 封私网/环回）；⑨ @Scheduled 加 initialDelay 防启动首拍串扰 |
| M12 对抗审查加固 | ✅ 完成 | 4 镜头审查后修复：① **worker 不打回 FAILED（P1）**——`pollOnce` 只监控 RUNNING/CONNECTED，否则 FAILED 连接被 worker 每轮打回 DISCONNECTED、`attemptReconnect` 耗尽路径 `markFailed(now)` 刷新 `lastFailedAt`，rearm 冷却永久饿死（F4 修复在生产默认配置下失效）；② **期望态列丢失更新（P2）**——`work_mode/dispatch_strategy/failure_policy/task_stale_seconds/desired_state` 标注 `@TableField(updateStrategy=NEVER)`，普通 `update()` 全行写永不覆盖专用接口刚落的值（wcs_application 无 @Version，根治 M8/M10 同类问题）；③ **双重 slots.release（P2）**——看门狗 release 分支改原子条件移除 `remove(appId,mc)`，防与用户 close 双释放击穿槽上限；④ **并发 open 泄槽**——`opening` 集合串行化同一 appId 建连；⑤ 期望态未知（DB 抖动）时 rearm 判定**既不 rearm 也不 release**（不在信息缺失时不可逆拆除）；⑥ open 建连成功后复核 desired，防 close 竞态下已请求关闭的连接却 RUNNING 上线 |
| M11 对抗审查加固 | ✅ 完成 | 4 镜头×2 反驳者审查（确认 2×P1+4×P2+若干 P3）后修复：① **再收养（P1）**——停滞判 failed 期间设备自主完成停 `status_Task=2` 等确认，重派任务 `doCheck` 按设备任务号匹配直接续推（st=2 补发完成确认按完成收尾，st=1 续等），闭合「整台设备队列永久静默死锁」；配套：`clearCommAlarms` 只清 -1（-2/-3/-4 任务侧报警不随连接恢复清除）、doCheck 长期不就绪有界计数后 raise 运维报警、`doConfirmComplete` 加占位、`doClear` 清零前补发确认（崩溃兜底）；② **链段重派占位（P1，M10 同构）**——`tryAutoRetrySegment` 的 resetForRetry 纳入链行版本事务，防已取消链复活孤儿子任务；③ 恢复扫描**耗尽行 SQL 下推**（P2）——冻结 lu 的耗尽任务不入扫描窗，消灭永久饥饿；④ 统计加固（P2×3）：utilization 回溯有界防全表装载、alarmTop 显式排序（PG 不保证插入序）、message_log **分批删除**+V12 补 create_time 索引；⑤ 链段重试对 DB 抖动只跳过本轮不判链终态；测试消偶发（avgExec 固定基准时刻、清理 cron 测试期永不触发） |
| M10 对抗审查加固 | ✅ 完成 | 5 镜头×2 反驳者审查（确认 2×P1+7×P2+若干 P3）后修复：① **物化占位+子行插入同事务**（TransactionTemplate，P1）——否则 /chain/cancel 可在两次 auto-commit 间穿越，已取消链的孤儿子任务照常驱动设备；② **dispatchChain 去 @Transactional**（P1）——PG 上唯一键冲突把事务标记 aborted(25P02)，catch 后兜底重查必然失败（H2 语句级回滚掩盖）；③ `(chain_id,seq_no)` 升级**唯一索引** + 物化 catch DuplicateKey 良性放弃（双编排线程/多实例双物化兜底）；④ 激活超时基准改**上一段完成时间**（原 last_update_time 把上段执行耗时误算进等待）；⑤ 单任务幂等查询加 `chain_id IS NULL`（防误命中撞名链子任务）；⑥ findApp 只容错 NOT_FOUND（DB 抖动不再 fail-open 绕过暂停闸）；⑦ `update()` 缺省沿用 work_mode/dispatch_strategy（防全行写覆盖暂停状态）；⑧ chainNo 长度/选机策略码校验、候选清洗、/task/create 清洗链字段、终态先落库再报警、对账水位线协议文档修正（取最后一行 last_update_time 防 limit 截断漏行） |
| M9 对抗审查加固 | ✅ 完成 | 4 镜头×2 反驳者审查后修复 15 项确认发现：① **claim 版本还原（P1）**——MyBatis-Plus 乐观锁拦截器 updateById 无论命中几行都把实体 version 就地 +1，claim 失败若不还原会令引擎兜底 save 复活已取消任务；现失败时还原 version（同时闭合 M8 stacker 同源缺陷）；② payload 必填参数缺失/非法 → 判失败不用垃圾值命令设备；③ 自动门过渡态不计死等（慢门不误杀）、电梯到层门不开有界等待；④ **故障复位回空闲**——cmd_ResetFault 中止当前任务，防故障失败任务把设备永久卡非空闲阻塞后续；⑤ 仿真 `reset` 原地复位保持实例身份（修 SimAdapter/OPC UA 引用脱钩）；⑥ 缺 status_ErrorCode 点位跳过故障闸不空转；⑦ V10 补上位授权绑定、子查询加 tenant 过滤、注释订正 |

测试：`cd backend && mvn test`（H2，无需外部依赖）。本轮全套 **119 项：0 失败、0 错误、1 跳过**（真实 PG 可选测试另行运行）（schema/连接池/仿真端到端/握手/报警联动/对账/绑定授权/架构约束 + M8/M9 全部加固回归 + M10：链端到端(conveyor→lift 全自动)/chain_no 幂等/崩溃重放/级联取消/每段越权/下发者收敛/fifo·priority·idle_first·round_robin 策略/暂停恢复/重试改优先级）。

> 绑定授权经两轮多智能体对抗式评审加固：`create()`/`update()` 复用或校验软删行避免撞唯一索引(返回干净 CONFLICT)、`grant()` 与 **dispatch 越权判定 `isAllowed`** 均按 `tenant_id` 隔离(写/读两侧一致，杜绝跨租户放行)、`grant()` 声明式收敛 `scope`、appkey 关闭时 dispatch 记 WARN、前端校正已删上位选择、禁止自绑定。

## 安全：下发越权防护（应用绑定授权）

`/open/task/dispatch` 经 `AppKeyAuthFilter` 验签得到**调用方真实身份** `ATTR_APP_ID`(证明)，与 body 中的 `appId`(声明) 一起查 `wcs_app_binding`：仅当存在**启用中的绑定**(上位侧应用→下位侧应用) 才放行，否则 `FORBIDDEN`。

- **模型**：绑定为「上位侧 `upstream_app_id` → 下位侧 `downstream_app_id`」。**不按应用 `direction` 锁方向**——任意应用都可出现在上位侧或下位侧（含「下位→下位」），仅**禁止自绑定**(`upstream==downstream`)。应用的 `direction` 仅作提示。
- **按应用授权（推荐用法）**：种子 `WMS-MAIN`(`ak_wms_main`)用自身 AppKey 调 `/open/**`；在「绑定授权」页**选定一个上位侧应用 → 勾选它可指挥的下位侧应用（多选，已排除自身）→ 保存**即整批授权。该应用只能指挥被勾选的应用。
  - `POST /binding/granted {upstreamAppId}` → 该上位侧已授权的下位侧应用 id 列表（回显勾选）。
  - `POST /binding/grant {upstreamAppId, downstreamAppIds[], scope}` → 声明式整批授权（缺补、撤选软删、自指忽略，幂等）。
- 维护入口：前端「应用绑定授权」页 或 `/binding/{list,all,create,update,delete}`；自绑定在 `create`/`grant` 被拒/忽略。
- 边界：这是 **WCS API 层访问控制**，拦截「经 WCS 越权指挥别的应用/设备」；它**不替代**设备级保护(网络分段把 WCS 做唯一闸口 + 设备侧 OPC UA 安全策略/证书 + 写保护/钥匙开关 + 硬线急停)。
- **body 纳签已闭合（M13 签名 v2）**：`X-Sign-Version: 2` 时 canonical 追加 `sha256Hex(body)`，坐标/任务类型篡改即签名失效；应用 `min_sign_version=2` 可强制（灰度共存，`CachedBodyHttpServletRequest` 让过滤器与控制器共读 body）。v1 仍兼容。
- **对账接口越权已补齐（M8）**：`/open/task/query`、`/open/alarm/query`、`/open/snapshot` 也经 `OpenAccessGuard` 校验——查自己放行，否则须存在启用中的绑定；`appId` 缺省时不再全量返回，收敛为「自身+已授权下位应用」集合；`snapshot` 的 `appId` 必填。

## 前端本地运行

```powershell
cd frontend
npm install
npm run dev          # http://127.0.0.1:5184 ，/api 与 /ws 代理到后端 20021
```

页面（`src/views/`，菜单顺序）：
- **实时看板** [DashboardView](frontend/src/views/DashboardView.vue)（JWT 兑换短期 WS 票据；完整帧/seq/过期检查、断线退避重连；连接和报警在健康 WS 期间每 30 秒 REST 校准，失联时每 2 秒单飞轮询；程序运行与实际应用点位每 2 秒刷新；设备类型/工作模式、进行中程序任务与连接槽；中文点位复选配置、每行两项、固定区域内部滚动）
- **任务编排** [TaskView](frontend/src/views/TaskView.vue)（节点树、协议参数与返回绑定、程序保存、暂停恢复、当前执行步骤与结果提示）
- **任务发布** [TaskPublicationView](frontend/src/views/TaskPublicationView.vue)（调用应用、当前协议、发布和下架任务）
- **参数设置** [ParameterView](frontend/src/views/ParameterView.vue)（任务参数默认值 / 系统参数，类型与版本维护）
- **报警中心** `AlarmView`（活动/历史切换、确认/清除、按设备下发故障复位脉冲）
- **运行统计** `StatsView`（任务量/完成率/平均时长汇总卡、设备利用率、报警 TOP、失败故障码 TOP；设备+时间窗过滤）
- **协议管理** `ProtocolView`（所属应用 → 协议 → 当前点位；历史模板只读、复制时指定目标应用）
- **故障码** `FaultCodeView`（按协议维护故障码 CRUD）
- **应用管理** `ApplicationView`（平台 AppID、AppKey 生成/重置、所属协议与点位、本应用当前启用的协议、设备类型及应用适配器）
- **授权绑定** `BindingGrantView`（选定上位侧应用 → 勾选其可指挥的下位侧应用，批量授权）
- **绑定明细** `BindingDetailView`（全部绑定列表 + 手动新建/编辑/删除 + 按应用搜索）
- **连接监控** [`ConnectionView`](frontend/src/views/ConnectionView.vue)（全部设备应用、建连/断开/重连、按权限的“状态设置”；AGV 连续监测已合并，旧路由跳转此页）
- **采集配置与历史** [`AgvCollectionPanel`](frontend/src/components/AgvCollectionPanel.vue)（连接监控内的面板：车辆接入、三传感器应用注册、默认档案、供电记录、通信与存储健康、分传感器历史曲线；接口见 [`agv.ts`](frontend/src/api/agv.ts) 和 [`deviceState.ts`](frontend/src/api/deviceState.ts)）
- **Webhook** `WebhookView`（订阅 CRUD + 事件类型勾选 + 作用域应用 + 投递记录排障）
- **数据字典** `DictView`（字典类型/字典项两级 CRUD）

绑定不锁 direction、禁自绑定。构建校验：`npm run build`（vite）+ `npm run type-check`（vue-tsc `--noEmit`）均通过。

## WMS 对账闭环（HTTP 下发、Webhook 与 REST 对账）

当前 CayleyWMS 实现使用应用凭据获取 access_token 并通过公共 JSON 封装进行 HTTP 下发、HMAC Webhook 终态回调和定时 REST 对账；回调与对账共用 WMS 的终态 claim 与库存内核。WCS 的 WS 监控是可用的遥测能力，当前 WMS 设备任务闭环不依赖 WS 订阅。既有巷道联调与当前多设备关联边界见 [WMS 对接说明](../cayley_wms/docs/WCS对接说明.md#8-使用现有基础数据联调)。

- **WS 帧**（`/ws/monitor`，每秒）：`{type, seq, ts, connections:[{appId,appCode,state,latest{...}}], slots, alarms:[...]}`。`seq` 单调递增，WMS 据此发现断号。
- **增量对账**（`/open/**`，AppKey 鉴权）：
  - `POST /open/task/query  {appId, sinceMillis, limit}` → `{serverTimeMillis, count, rows}`（last_update_time ≥ sinceMillis 的任务）
  - `POST /open/alarm/query {appId, sinceMillis, limit}` → 同上（报警）
  - `POST /open/snapshot    {appId}` → `{serverTimeMillis, connection, alarms, tasks}`（断线一把全量重同步）

对需要接入 WS 遥测的上位系统，可在稳态读取 WS；发现断号或重连时用 `/open/snapshot` 全量同步，再增量拉取并按 id 去重。关键任务状态仍以 REST 返回的数据库事实为准。

> **水位线取值（重要）**：下次 `sinceMillis` 应取**本次已处理最后一行的 `last_update_time`**，而非响应的 `serverTimeMillis`——当 `count == limit`（结果被截断）时用 serverTimeMillis 会永久漏掉截断行。查询按 `last_update_time >= since` 含等值重拉，配合按 id 去重无重复风险。`/open/chain/query` 同此协议。
