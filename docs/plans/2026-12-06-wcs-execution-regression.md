# WCS 执行与原动作回归记录

2026-12-06，任务 `TASK-20261206-F42714B8`。本页记录 WCS 执行组选择的回归。[总验收记录](2026-12-06-protocol-timeout-verification.md)另列 WMS、RM 和现场签收。

## 环境与结果

在独立 Docker 内网运行本次源码编译产物。PostgreSQL、Redis、模拟 SRC 的状态与导航端口、模拟输送机均在该环境内，数据库从空库执行 Flyway。未发布端口，也未打开正式连接。SRC 测试经本容器回环地址发送和读取真实格式的协议报文。以下数量仅指本组选择的用例。

| 套件 | 结果 | 验证内容 |
| --- | --- | --- |
| [连续异常和停止并发](../../backend/src/test/java/com/cayleywcs/adapter/ProtocolRecoveryTest.java) | 6/6 | 正常时长、独立异常段、通信已经用掉的时间、截止同刻严重故障、现场未签收、设备写入阻塞时仍可受理停止 |
| [运行、直派和恢复](../../backend/src/test/java/com/cayleywcs/program/ProgramRuntimeIntegrationTest.java) | 12/12 | 继承及覆盖、已知警告清除、发前超时、发后超时、真实模拟握手和原生回执、旧窗口重启、核对中停止、并行 10 个运行、等待占用不消耗预算、普通操作边界 |
| [SRC 导航、障碍、停止](../../backend/src/test/java/com/cayleywcs/agv/AgvNavigationIntegrationTest.java) | 4/4 | 障碍清除后同一条 3051 完成、暂停后超过原耗时仍可继续、旧站点未变化不能完成、慢停回执时业务终态立即可见 |

以上 22 项在同次执行中全部通过，耗时 143.079 秒。慢回执用例通过闩锁扣住 3003 回答，此时模拟车仍在动，数据库执行者尚未释放占用。前端所读状态已报告失败，故障码为 `AGV_EMERGENCY_STOP`，实物状态为 `RECONCILIATION_REQUIRED`，未开启后继节点。

另在新数据库运行 [OpenAPI 截止时的双入口查询](../../backend/src/test/java/com/cayleywcs/program/ProgramRuntimeIntegrationTest.java)，1/1 通过，耗时 81.946 秒。此用例在数据库中分别保留编排和直派的未结束执行行，通过 HTTP 查询两个业务号，验证一个运行截止不会改变另一个运行，节点路径及原码可见；两者在各自截止时返回失败，未收到停稳证据时保留实物未知。合计 23 个不同用例通过。

## 未作现场结论

- 真车雷达清障、原车原任务号及制动时延需现场签收。模拟结果不能开启真实 AGV 的自动恢复。
- H5U 的原生作业号、执行/完成沿和现场货物到位需实物核对。未做现场写入。
- 真实 RM 多客户端排他、失联后原动作归属以及跨系统库存数量一致性按总表签收。执行者重启导致任意 JS 调用栈丢失时，不自动重新运行脚本。只能沿用原操作、原截止及可核对的实物证据。
