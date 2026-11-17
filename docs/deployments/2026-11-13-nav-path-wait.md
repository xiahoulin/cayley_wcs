# AP12 导航途中未确认与等待预算修正

任务：TASK-20261113-EDD91FD1。用户明确要求修改后重启 Docker、不运行测试。

## 现场证据与原因

本次 AP12 导航在约 60.107 秒返回 `AGV_NAV_UNCONFIRMED`。失败记录显示下发已受理（ret_code=0），车辆仍为 task_status=2 / task_type=3 / is_stop=false，target_id=LM22，unfinished_path=["LM22","AP12"]，没有 errors/fatals。该状态属于沿途导航，尚未到最终目标。

原跟踪器只用 target_id 与 AP12 匹配，未识别路径末站；同时把 timeoutMs=60000 的下发预算用于整段到站过程，产生途中未确认失败。

## 修改

- 路径末站匹配本次目的站的活动导航可关联本次任务，途经点变化继续等待；对前后两次导航采样同时核对路径字段一致。
- 关联后途中失败/取消或新设备故障仍按原生错误返回；明确关联终态并核对停稳后沿用现有释放流程。
- 成功仍要求最终 target_id、current_station 均匹配请求站点，task_status=4、无故障且连续停稳。途经点和旧到站不能直接完成节点。
- 新增 navigationTimeoutMs（0～86400000 毫秒，默认 0 持续等待）；timeoutMs 保留应用/下发或其他协议预算。旧节点无需重写，原 60000 不再中止整段导航。界面显示独立的“到站等待上限”。
- 原失败历史和待核对导航保留，不自动重发。用户重新运行时沿用原空闲核对与旧占用处理。

代码：[跟踪器](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java)、[协议执行器](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)、[节点校验](../../backend/src/main/java/com/cayleywcs/program/ProgramJson.java)、[编程页](../../frontend/src/views/TaskView.vue)。已有测试样例仅同步显式到站上限，本次未执行。

## 构建与部署

后端使用 `mvn -Dmaven.test.skip=true package`，前端使用 `npm run build`，均成功。**未运行单元、集成、模拟器或浏览器测试，实车效果由用户手动验证。**

于 **2026-11-13 19:15:18（Asia/Tokyo）** 更新并强制重建当前 Docker 前后端，镜像为 `cayley_wcs-backend:nav-path-wait-20261113` 和 `cayley_wcs-frontend:nav-path-wait-20261113`。已记录新容器启动时间与 Docker 自带健康状态 healthy；没有主动运行功能验收。

原环境、端口、数据/工程卷和设备配置挂载保持一致，PostgreSQL/Redis 未重启，无数据库迁移、全量备份或实车动作。结果见 [部署记录](2026-11-13-nav-path-wait-receipt.json)，原始反馈留在仓库外。
