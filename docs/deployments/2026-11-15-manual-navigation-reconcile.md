# 手动导航自动核对历史程序占用

任务：TASK-20261115-E06CBF32。用户要求补齐连接监控的手动导航入口，确认车辆空闲后自动解除历史失败程序占用，修改后重启 Docker，不运行测试。

## 实现

将原程序重跑使用的核对逻辑提取到 [ProgramNavigationReconciler](../../backend/src/main/java/com/cayleywcs/program/ProgramNavigationReconciler.java)。[程序执行器](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) 和 [手动导航服务](../../backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java) 共用同一个实现。

用户点击发送新的手动导航时，在应用执行互斥锁内识别 [历史占用](../../backend/src/main/java/com/cayleywcs/program/ProgramApplicationLease.java)。程序工作线程自身持有的占用保留原所有者语义，不会被当成外部历史占用。

自动核对须满足：

- 原运行已结束，状态为 failed/cancelled/interrupted，且属于可核对的导航执行。
- 最新导航创建于旧运行时间范围内，配置代次匹配，没有其他未核对导航。
- 两次直接读取的 1020/1004/1005/1050 反馈来自同一连接，相隔至少 200ms；导航状态、目标及当前站点一致。
- 定位有效、持续零速停稳，任务为空闲或与旧目标匹配的终态，无错误/致命告警。

通过后调用原确认入口解除对应旧导航锁，释放历史占用，再处理本次手动下发。失败历史、错误码、参数与快照保留，在旧运行追加 `manualNavigationReconciled` 事件，包含旧请求、本次手动请求和反馈证据；成功响应附加独立的 `reconciliation` 信息，原生协议响应字段保持原样。程序重跑继续使用 `applicationReconciled` 事件。

真正仍运行的任务、导航中/未停稳、失联、故障、记录或配置不匹配继续阻断；核对失败不会创建新下发记录。自动核对仅由新的手动请求或程序重跑触发，不是后台重发历史指令。

## 构建与部署

仅修改后端。后端使用 `mvn "-Dmaven.test.skip=true" package` 编译打包成功，前端代码及镜像保持，随 WCS 后端一起重启以恢复代理连接。**按用户要求未执行单元、集成、模拟器、浏览器或实车功能测试。**

首次替换容器时 Docker 报旧后端无法停止、未收到退出事件。已核对旧容器身份，对其异常运行时及容器记录做定向处理，再恢复部署；没有重启 Docker Desktop/WSL 或 WMS 等其他服务。

新后端于 **2026-11-15 18:11:23（Asia/Tokyo）** 启动，前后端容器均已重建启动。后端镜像为 `cayley_wcs-backend:manual-nav-reconcile-20261115`，前端沿用 `cayley_wcs-frontend:nav-path-wait-20261113`。Docker 自带健康状态为 healthy；此状态只证明服务启动，不作为本次功能验收。

环境变量、端口、挂载卷、资源配置保留，PostgreSQL/Redis 容器未重建或重启，无数据库迁移、全量数据库备份或导航动作。结果见 [部署回执](2026-11-15-manual-navigation-reconcile-receipt.json)，原始部署与运行时处理记录保存在仓库外。
