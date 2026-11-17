# JS 任务编排 Docker 部署与模拟验收

日期：2026-11-13（Asia/Tokyo）。任务：`TASK-20261113-BCA0C264`。按用户明确指令更新当前 WCS 的前后端；部署和模拟验收完成，未提交 Git。机器可读证据见 [验收结果](2026-11-13-js-program-evidence.json)。

## 实际发布

| 项目 | 结果 |
|---|---|
| 后端镜像 | `cayley_wcs-backend:js-program-20261113` |
| 前端镜像 | `cayley_wcs-frontend:js-program-20261113` |
| 数据库 | 现有 PostgreSQL，Flyway V27 → V28 |
| JS / JVM | Node 22.23.5 / Temurin 25.0.5+8 |
| 后台容器限制 | 8 GiB、4 CPU、512 PIDs、init 启用 |
| JVM | Xms512m、Xmx2g、Xss1m、MaxDirectMemorySize512m |
| 每任务 JS 堆 | 128 MiB，最多十个独立进程 |
| 数据库连接池 | Hikari maximumPoolSize 20 |

后端使用源码验收中已验证的 JAR 与 Node/JRE 运行层；前端使用最新 dist，沿用当前 Nginx 运行层和代理模板。实际容器内 JAR SHA-256 为 `a50f1e81b01a295e08f4adc7047dd0a150446ba4126d01467cda0a94b8e6cec8`；HTTP 下载的全部 **40 个前端文件**与本地 dist 摘要一致。发布没有重新执行未完成的 Docker Maven 在线依赖阶段，不将镜像打包视作额外一次源码编译。

旧后台停止后才启动新后台，始终只有一个活动编排实例。原访问端口、网络、数据库和 Redis 连接、JWT 配置、simulator profile、现场端点只读挂载全部继承。原 JIT 编译日志选项保留，没有禁用 C2 或变更 JRE 版本。

## 备份与数据保留

停旧后台后生成 PostgreSQL 自定义格式完整备份，634,693 字节，`pg_restore --list` 目录校验通过；SHA-256：`45c19d3ff0a9137805811fc9da47fde3b3d3601decec2ae33bbd3e3caec2f86b`。未恢复覆盖原库。

**34 项保留检查通过**，包括：

- PostgreSQL、Redis 原容器 ID 与数据卷挂载保持一致，没有重建这两个容器。
- 原 6 个应用、7 份协议、168 个点位、7 个发布版本、3 条完成任务逐条保留；授权、用户、故障配置、导航历史、传感器档案、看板选择、字典、Webhook 配置等也按原记录 ID 对比。
- 应用比较包含身份、凭据、连接参数、配置代次和连接意图，仅排除运行状态与运行更新时间。端点挂载文件 SHA-256 保持一致。
- Webhook 游标的身份与配置保持一致；运行期间水位允许向前推进，并单独断言不回退，不把正常扫描时间更新误判为数据丢失。
- 升级前无 pending/waiting/dispatched/executing 任务，无原生任务号占用；V28 未取消任何原有任务。

## 模拟器和浏览器结果

部署后的 HTTP 验收 **21 项通过**，另从 Linux `/proc` 确认 **10 个 `wcs-program-0` 至 `wcs-program-9` 平台线程**。测试入口为 [部署模拟验收](../../scripts/program_engine_deployment_acceptance.py)，之后已将该线程断言整合到脚本，后续完整运行输出 22 项。

| 场景 | 观测结果 |
|---|---|
| 同应用互斥 | 第二个任务进入 waiting_application，首任务独占；两个任务依次完成并返回真实模拟站台 9 |
| 协议中暂停 | 完成当前协议握手并释放应用后进入 paused，后续 SET 未执行；恢复后完成 |
| WAIT 暂停恢复 | 当前节点和参数保留，恢复继续执行 |
| 语句及嵌套 | SET、IF/ELSEIF、WHILE、REPEAT、条件 WAIT、CALL、嵌套 SCRIPT 实际执行，输出 count=3、answer=18、calculated=21 |
| 参数 | 运行输入覆盖默认值但不回写程序默认；系统参数保存/修改/运行时 SET 持久化；过期版本写入返回 409 |
| 故障码 | 模拟故障 18 原样返回，来源 application；仅对新建模拟器复位并核对空闲后释放租约 |
| 并发上限 | 10 个独立 Node 进程；第 11 个启动返回 429，无隐藏排队 |
| 并发协议交换 | 10 个任务驱动 10 个不同模拟应用，60 秒每个完成 37 轮，实测同时持有 10 个应用租约 |
| 停止和回收 | 十个任务停止时完成协议交接，租约清零；下一任务成功返回 42 |
| 旧入口 | `/task/create` 返回 404 |

并发窗口取得 30 次 Docker 样本：内存 **919.2–1070.1 MiB**，CPU **30.97–119.99%**（Docker 100% 约为一个核），PIDs **223–227**。容器无 OOM、退出或重启；日志无 JVM 原生致命错误或 JS/JVM 堆耗尽。

真实浏览器通过当前 Nginx 入口完成 **8 项检查**：节点编辑与保存、运行中高亮、暂停/恢复、完成提示、任务参数结果 42、系统参数新增及修改、无浏览器运行错误。脚本为 [program-engine-ui.mjs](../../frontend/tests/program-engine-ui.mjs)，截图与原始响应留在仓库外发布目录。

本轮没有修改后端/前端业务实现，沿用上一任务的构建与全量测试结果；新增验收脚本通过 Python 语法检查，`git diff --check` 通过，23 个技能的生成同步检查通过。工作区 `tools/doctor.py` 仍报告其他项目及旧工作树的 8 处既有 CLAUDE 薄指针问题，本次未跨范围修改。

首轮测试夹具漏填完整枚举，被协议发布校验拒绝；该无引用草稿应用已删除。第二轮复位请求漏传 `code`，返回 400；补全测试请求并对该模拟器安全复位、核对并关闭连接，再执行完整验收。未修改生产业务代码、未降低断言。

最终保留 **11 个 `JS_ACCEPT_` 模拟应用**（包含前次已关闭的故障验收应用）及对应程序、参数和历史，便于检查；总计 17 个应用、18 份协议、300 个点位、18 个发布版本。所有新增模拟连接已关闭，活动程序、应用租约、原生任务号租约均为 0。未向原现场设备下发运动或复位命令。

## 既有现场状态与验证边界

原 OPC UA 仿真连接 RUNNING，心跳推进且有真实采样。原仙工 AGV 存在周期重连：部署前两小时多的日志已记录 1,750 次 DISCONNECTED，最后一次在旧后台停止之前；部署后仍可观测到 RUNNING/DISCONNECTED 交替。原端点文件和全部应用配置校验一致，本次没有修改它的地址或导航记录。真实 AGV 稳定连接及运动验收不由本轮内存模拟结果替代。

[既有 JVM C2 崩溃](2026-11-12-jvm-c2.md) 仍是未闭环的独立问题。本轮观测窗口无崩溃，不等同于长期稳定性或该事故根因修复；增加堆和容器内存只明确了十任务运行的资源预算。

## 本机发布资料和后续启动

发布资料保存在仓库外 `%LOCALAPPDATA%/CayleyWCS/deploy/20261113-js-program/`。其中包括：数据库备份、挂载配置备份、部署前后完整私有快照、原始日志、Compose 合并配置、镜像清单、HTTP/浏览器证据。原始业务数据和凭据不进入仓库。

继续使用完整发布配置启动，可在本机 PowerShell 执行：

```powershell
$releaseDir = Join-Path $env:LOCALAPPDATA 'CayleyWCS/deploy/20261113-js-program'
$releaseManifest = Get-Content (Join-Path $releaseDir 'manifest.private.json') -Raw | ConvertFrom-Json
$composeArgs = @($releaseManifest.compose_command | Select-Object -Skip 1)
& docker @composeArgs up -d --no-deps --no-build backend frontend
```

不要只使用默认 Compose 文件丢弃现场配置继承链。旧镜像保留为 `cayley_wcs-backend:before-js-program-20261113`、`cayley_wcs-frontend:before-js-program-20261113`。回退前需停用运行并核对 V28 新记录与应用引用，不能直接恢复备份覆盖升级后的新数据。

重跑模拟验收需有十个空闲任务名额，明确设置 `WCS_TEST_USERNAME` / `WCS_TEST_PASSWORD`，向脚本提供当前 API 入口及仓库外报告路径。重跑会新增测试应用及历史，不会复用或更改原现场设备。
