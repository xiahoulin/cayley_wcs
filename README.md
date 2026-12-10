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
| [任务编排](frontend/src/program/) | 将设备指令、参数和流程控制组合成程序，支持本地编辑、导入导出和发布可调用任务。 |
| [任务执行](backend/src/main/java/com/cayleywcs/program/) | 执行程序步骤，管理设备占用、暂停、恢复、停止和异常后的状态核对。 |
| 设备控制 | 对接仙工 AGV、RM、汇川 H5U 堆垛机及通用协议设备，统一呈现执行回执和设备状态。 |
| 共享采集与看板 | 通过采集网关读取传感器，展示连接、点位质量及报警，向已授权的上位应用提供状态数据。 |
| 连接监控、告警与统计 | 监控设备连接，维护设备故障码，统计任务完成情况、设备利用率和报警分布。 |
| 对外调用与运行追踪 | 受理上位任务与查询，交付结果通知，关联任务事件、通信日志和告警记录。 |
