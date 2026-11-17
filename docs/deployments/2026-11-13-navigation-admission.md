# 导航发送前拦截占用修复（2026-11-13）

任务：`TASK-20261113-4EC3E5B5`。用户授权核对并解除旧 CP18 导航锁、本次 AP0 失败运行的应用占用，修复后更新当前 Docker，由用户重新测试 AP0。

## 原因与处理

AP0 运行在调用导航服务前，执行器已经把本次应用占用标记为需要保留。导航服务随后被旧 CP18 指令的未确认记录拦截，返回 `engine / 409`；虽然没有发送 AP0，也没有新增导航记录，异常收尾仍留下了应用占用。

本次先读取新鲜车辆状态：CP18、无任务、定位有效、已停稳且各轴速度为零。随后通过已有 `/agv/navigation/acknowledge` 和 `/program/release-app` 接口分别解除指定旧导航锁及失败运行占用；接口再次查询车辆空闲条件。保留原始 CP18 下发记录、返回码和 AP0 失败运行，不改写历史成功/失败结果，不重发运动。

代码改动：

- [AgvNavigationService](../../backend/src/main/java/com/cayleywcs/device/agv/AgvNavigationService.java) 增加内部带回调的发送方法，既有 HTTP 接口不变。
- [AgvNavigationServiceImpl](../../backend/src/main/java/com/cayleywcs/device/agv/impl/AgvNavigationServiceImpl.java) 在权限、版本、配置、旧锁、车辆空闲检查通过后，在应用行锁内准备持久登记时触发回调。持久提交结果不明也进入保留范围。
- [ProgramProtocolExecutor](../../backend/src/main/java/com/cayleywcs/program/ProgramProtocolExecutor.java) 据此决定异常收尾：发送前拦截释放本次占用；登记/发送后结果未知保持占用；原有明确拒绝、未建立导航连接和正常到站释放规则不变。旧导航锁不会因新节点失败被自动解除。

## 验证

先在修复前复现两个失败测试：旧锁拦截、车辆忙碌拦截均未发送新导航，却残留 1 条应用占用。修复后运行以下四组，共 **41 项通过，0 失败、0 跳过**：

| 测试类 | 项数 | 覆盖 |
|---|---:|---|
| AgvNavigationIntegrationTest | 13 | HTTP、数据库、真实 TCP 双端口模拟器；新增旧锁拦截、忙碌拦截、回执丢失三个回归场景；解除旧锁后可重新运行 |
| SeerNavigationTest | 9 | 原生导航报文、拒绝、异常回执、超时、去重 |
| SeerNavigationTrackerTest | 5 | 本次任务关联、停稳和故障判定 |
| ProgramRuntimeIntegrationTest | 14 | 参数、暂停恢复、同应用互斥、10 任务并发、未知结果占用保护 |

测试使用回环模拟器，没有向现场车辆发送导航。Maven 打包成功，部署后以容器内 JAR SHA-256 核对实际运行产物。源码差异通过空白检查。

## Docker 与数据

本次后端镜像为 `cayley_wcs-backend:navigation-admission-20261113`。前端继续使用 `cayley_wcs-frontend:station-input-20261113`，保留站点直接输入和返回映射说明。没有新增数据库迁移，版本仍为 V30。

沿用当前完整 Compose 配置链，只覆盖后端镜像；保留 JVM 环境及 8 GiB / 4 CPU / 512 PID / init 资源配置。现有设备配置挂载、端口、PostgreSQL、Redis、前端容器及数据卷保留。原后端镜像另存 `cayley_wcs-backend:before-navigation-admission-20261113`。

切换前停止后台后生成完整 PostgreSQL 备份，956,712 字节，归档目录验证通过。SHA-256：`3228463e9d38a6f4bff740af615aa77100a2b382b49ba70f31a7bd42a70b7030`。备份、原始状态、容器配置及完整部署清单仅存于仓库外 `%LOCALAPPDATA%/CayleyWCS/deploy/20261113-navigation-admission/`；公开证据只收录白名单字段。

部署后 **62 项检查通过**：19 应用、32 协议、546 点位、32 发布版本、25 程序、8 条参数及历史运行/事件/导航记录保留；CP18 锁已解除且 AP0 失败运行占用为空，原程序仍指向 AP0。前端、数据库、Redis 容器 ID 不变，设备配置文件哈希不变，后台正常运行、无新增重启或 OOM，AGV 状态连接恢复。导航记录增量为 0。

容器 JAR 与通过测试后打包产物一致，SHA-256：`439782a243f7df4482e54f0e56acfbeb44d0a170f16a3c6c996ee8d473bff679`。健康入口需要登录鉴权；检查脚本最初未带凭证得到 401，改用管理员 Bearer 后健康状态为 UP，没有更改服务鉴权。各项结果见 [验收证据](2026-11-13-navigation-admission-evidence.json)。本次未改变已有 JDK/JIT 配置，也不声称解决另行跟踪的历史 JVM 问题。

刷新任务编排页后，选择原 AP0 程序重新点击“开始”，产生新的运行；历史失败运行仍显示原来的 409。新节点仍需实际到达 AP0 并停稳才会完成。实车 AP0 测试由用户执行。

## 后续退出与恢复（Asia/Tokyo）

用户随后追问 Docker 重启情况。实际新后端于 13:00:35 重建启动，部署短时检查通过后，JVM 在运行 106.397 秒时触发 `assembler_x86.cpp:1175 / ShouldNotReachHere()`，Docker 记录 13:02:50 退出、退出码 134、`OOMKilled=false`。发生故障的是 `C2 CompilerThread0`，正在编译 PLC4X 的 `DataReaderSimpleUnsignedByte::read`；原生故障点为 `Assembler::locate_operand`。这确认了原生编译器故障位置，不能据此认定 PLC4X 或导航业务代码就是根因。

已保全崩溃日志和编译回放，并于 14:34 重新启动同一个后端容器，未改镜像、JVM 参数、设备配置或数据；前端、PostgreSQL 和 Redis 保持运行。原始材料位于仓库外 `%LOCALAPPDATA%/CayleyWCS/diagnostics/20261113-navigation-admission-exit/`。这次重启属于服务恢复，原 JVM 调查 `TASK-20261112-52D24ADC` 继续未完成，前述部署检查不代表已消除后续 JVM 崩溃。

恢复观测未通过：14:34:49 启动后，前三轮健康、前端、AGV 状态连接、CP18 解锁和失败运行占用检查通过；71.196 秒时 C2 在编译 `ThreadPoolExecutor::getTask` 期间发生 `PhaseIdealLoop::split_thru_phi` SIGSEGV，14:36:24 容器再次退出（134，非 OOM）。第二份崩溃日志与回放同样保全。当前后台仍停止，不能将重启称为恢复成功，也不能继续交付实车 AP0 验证；原任务重新保持 `in_progress`，JVM 根因另案继续追踪。白名单结果见 [复发与恢复失败证据](2026-11-13-jvm-recurrence-evidence.json)。
