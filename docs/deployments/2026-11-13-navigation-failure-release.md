# 导航失败释放占用与 AP0 等待超时修复

任务 `TASK-20261113-601D6B26`。用户确认：失败后手动重新运行，不自动重发。

## 此次故障

最新 AP0 运行约 60 秒后返回 `PROTOCOL_TIMEOUT`。核对四次运行及导航记录，确认均未发出 AP0 指令：此前 APO 导航的失败运行仍持有 `uncertain` 应用占用；新任务一直等应用，尚未进入导航发送。旧逻辑把“历史结果待核对”与“其他任务正常执行”同样排队，最终又用通用协议超时提示，掩盖了实际原因。

只读查询确认车辆在 LM19、导航状态 4、速度为零、`is_stop=true`，errors/fatals 为空。已通过现有导航确认及应用释放 API 解除指定旧 APO 导航锁和失败运行占用，原失败历史保留，未发送导航、取消导航或清错命令。

## 调整后的行为

- 已关联本次导航，1020 前后状态一致且为失败 5 或取消 6、目标为本次目标或关联后被设备清空、1005 明确停稳：再次确认空闲，自动解除本次导航锁和应用占用。失败错误码和证据保持原样，不执行下一个节点。
- 用户修正站点、排除车辆故障后，手动发起新运行；没有自动重试，不复用旧下发请求。
- 导航仍执行/仍运动、回执丢失、无法关联本次、连接被替换、目标被外部改变或再次核对失败：保留待核对锁，不能把未知结果当成已结束。
- 遇到 `uncertain` 占用或已结束运行残留占用，新运行立即返回 `APPLICATION_RECONCILIATION_REQUIRED`，保存占用运行 ID，并说明本次协议未发送。
- 其他正常运行占用同一应用时继续串行等待；等待预算耗尽返回 `APPLICATION_WAIT_TIMEOUT`。已开始的设备协议超时仍使用 `PROTOCOL_TIMEOUT`，AGV 到站超时沿用专用错误码。

实现：[ProgramApplicationLease](../../backend/src/main/java/com/cayleywcs/program/ProgramApplicationLease.java)、[ProgramProtocolExecutor](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java)、[SeerNavigationTracker](../../backend/src/main/java/com/cayleywcs/adapter/seer/SeerNavigationTracker.java)。不改数据库结构、用户程序或前端代码。

## 验证

相关 Java 测试 38 项全部通过，无失败、错误或跳过：导航 HTTP/真实 TCP 集成 17 项、终态跟踪 6 项、JS 程序运行集成 15 项。覆盖失败释放、保留原生 52701/52202、不自动重发、APO 失败后改 AP0 手动执行完成、未结束运动仍锁定、未知旧占用立即提示、正常同应用串行以及应用等待独立超时。

[Docker 导航验收脚本](../../scripts/seer_navigation_acceptance.py) 同步断言新行为，包括不调用人工解锁接口即可从 APO 失败转为 AP0 新运行。独立模拟环境中的旧不确定导航仍要求核对，不通过放宽到站判定消除锁定。

当前 Docker 后端已于 2026-11-13 17:05:26（Asia/Tokyo）更新启动，镜像 `cayley_wcs-backend:navigation-failure-release-20261113`。16 项隔离 Docker 导航检查全部通过；正式后端健康接口及前端代理正常，旧导航锁和应用占用已清除，原用户程序、参数、协议及历史运行完整保留。验证结果见 [脱敏证据](2026-11-13-navigation-failure-release-evidence.json)。测试容器已停止，保留测试记录。

本次直接替换后端业务 JAR，沿用当前运行时和配置。用户明确 JVM 问题已解决，本次不重复调查、不做全量数据库备份；所有原始响应和配置留在仓库外的私有部署目录。
