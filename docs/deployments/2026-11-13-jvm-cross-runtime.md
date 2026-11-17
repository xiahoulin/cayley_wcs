# 跨 JVM 原生编译崩溃调查（2026-11-13）

任务：`TASK-20261112-52D24ADC`。调查对象是运行期间的 JIT 原生崩溃；Java 源码编译及后端打包已成功，不能将原生编译线程崩溃归为导航参数或 Java 语法错误。

## 当前结论

**故障已解决，按用户确认关闭任务（2026-11-13）。**处理措施为升级 WSL 2.4.13 → 3.0.5、Linux 5.15 → 6.18.58.1，并恢复 Docker。升级后完整 JIT、10 任务并发与现场连续观测通过，用户确认 JVM 崩溃不再出现；本次核对后端仍为 healthy，启动时间不变、无自动重启及 OOM。

具体底层缺陷未定位，证据中的 `rootCauseConfirmed=false` 保留，不再作为继续挂起故障任务的条件。升级 WSL 前，Temurin 的 HotSpot C2 和 OpenJ9/OMR 都曾崩溃，单独更换 JRE 没有解决问题；该历史记录继续保留。源码默认仍为 Temurin，当前现场镜像仍为 OpenJ9，`backend/Dockerfile` 的 HTTP 健康检查保留。

## 实际证据

| 环境 | 结果 |
|---|---|
| 原现场 Temurin 25.0.5+8 | 13:00 启动后 106.397 秒在 `Assembler::locate_operand` 断言失败；14:34 再启动后 71.196 秒在 `PhaseIdealLoop::split_thru_phi` SIGSEGV；均退出 134，非 OOM |
| 原 Temurin 隔离 V30 副本 | 600.2 秒，1,537 轮只读采样，AGV 模拟器及 OPC UA 均持续 RUNNING；未复现 |
| OpenJ9 隔离 V30 副本 | 600.2 秒，1,479 轮只读采样，AGV 模拟器及 OPC UA 均持续 RUNNING；未退出 |
| OpenJ9 优化编译探针 | 实际打包 MyBatis 3.5.19，1,600 万轮参数校验、20 万组动态 SQL；60 项 MyBatis 编译、371 项 hot 优化编译；PASS |
| OpenJ9 编排模拟验收 | 22 项通过，10 个平台线程及 10 个 Node 进程，180 秒并发，各完成 114–115 轮协议交换，峰值 10 个应用占用，88 次资源采样约 509.9–672.5 MiB |
| OpenJ9 导航模拟验收 | 13 项通过：四个独立协议、受理不等于到站、暂停恢复、原生故障与拒绝码，以及旧 CP18 锁拦截时不残留新运行占用 |
| OpenJ9 现场部署 | 14:59:01 启动；初次 70 项数据/配置/运行检查通过，之后 14:59:54 在 `OMR::ValuePropagation::getValueNumber` SIGSEGV；15:00:33 退出 255，非 OOM |

OpenJ9 崩溃时正在编译 MyBatis `DefaultResultSetHandler.createAutomaticMappings`，访问地址 `0x8`。转储内再次编译以 `rc=0` 结束，不能据此保证正常运行时编译稳定。`javacore`、`Snap` 和 `jitdump` 已保全；Linux 的 core 转储由 WSL 外部捕获，JVM 未找到预期 core 文件，不能声称取得完整系统 core。

Temurin 同版回放中，PLC4X 目标方法两次成功完成 C2 第 4 层编译且没有解析错误；另一份 ThreadPoolExecutor 回放存在常量池标签不匹配，不能作为忠实复现。第二次事故的实际回放在 `/tmp/replay_pid7.log`，原 `/app/replay_pid7.log` 未更新；本轮已更正取证位置，旧副本不能计为第二次事故的回放。

上述 JAR 均为 `439782a243f7df4482e54f0e56acfbeb44d0a170f16a3c6c996ee8d473bff679`。候选基础镜像固定为 `ibm-semeru-runtimes@sha256:03d2cb39ee2ab81500fa10ba648fa103b336b02fd4540b9bfd3b635c7416d005`，未通过禁止 JIT 或 C1 限制实现测试通过。探针单独强制 hot 层以验证优化编译，服务使用默认自适应 JIT。

## 保留范围

升级前生成 V30 完整 PostgreSQL 备份并检查目录；70 项检查覆盖持久业务表、设备文件哈希、端口、内存/CPU、历史运行、导航锁和应用占用。19 应用、32 协议、546 点位、32 发布版本、25 程序、8 条参数保留。原 AP0 程序、旧 CP18 已确认状态及失败运行的空占用保持不变，现场导航记录增量为 0。

正式后端仍为 8 GiB、4 CPU、512 PID，`-Xms512m -Xmx2g -Xss1m -XX:MaxDirectMemorySize=512m`。当前实验镜像为 `cayley_wcs-backend:openj9-20261113`，移除了仅 HotSpot 支持的 JIT 日志选项，保留其他业务环境。

最初替换 JRE 阶段曾观察到 Docker Engine 重启；当时本任务尚未执行全局 Docker/WSL 重启。既有 WCS PostgreSQL、Redis 原容器已启动，数据卷不变。前端此前在 14:43 因 `host not found in upstream "backend"` 退出，后端恢复后于 14:59–15:00 启动原前端容器；镜像、静态资源和配置保持不变，页面及 `/api/health` 链路已验证。隔离实验容器均按专属标签停止，数据和取证文件保留。随后另经用户授权执行的全局维护见本文末尾。

私有备份、完整配置、设备地址和原始日志只存于仓库外 `%LOCALAPPDATA%/CayleyWCS/deploy/20261113-jvm-recovery/`，不得上传为公共故障附件。

## 宿主环境与资料核对

首次事故时，宿主为 i9-14900HX，ThinkBook 16p G5 IRX，BIOS P5CN30WW，Windows 注册表报告微码 `0x12E`；WSL 2.4.13 / Linux 5.15.167.4，Docker Desktop 4.40.0 / Engine 28.0.4。Windows 在 13:16:40 记录过 WHEA 19 处理器内部校验错误，既往还存在 TLB 报告。该证据支持进一步排查宿主 CPU/固件/虚拟化，**没有证明硬件故障是唯一原因**；用户已说明未做手动超频、降压或 XMP 调整。后续 WSL 升级单独记录，其他上述版本未改动。

- [OpenJDK Split-if 修复讨论](https://github.com/openjdk/jdk/pull/33515) 涉及相近 C2 阶段，但未建立与本例的对应关系，不能宣称某个补丁已经修复本例。
- [IBM Semeru 发布说明](https://www.ibm.com/support/pages/semeru-runtimes-release-notes) 与 [OpenJ9 JIT 选项](https://eclipse.dev/openj9/docs/xjit/) 用于核对候选版本及优化编译能力；候选已在正式环境失败，不作为修复建议。
- [微软 PERFBOOSTMODE 文档](https://learn.microsoft.com/en-us/windows-hardware/customize/power-settings/options-for-perf-state-engine-perfboostmode) 确认 0 表示禁用睿频；此设置影响整机性能，不应作为应用代码改动悄悄长期保留。
- [微软 WSL 发布记录](https://github.com/microsoft/WSL/releases) 显示本机虚拟化组件落后于当前版本，但未找到与本次崩溃明确对应的修复；升级会影响其他容器，需要单独安排。
- [联想本机型 BIOS 发布页](https://support.lenovo.com/gb/en/downloads/ds568471-bios-update-for-windows-11-64-bit-thinkbook-16p-g5-irx) 提供 2026-06-17 的 P5CN31WW，本机仍为 P5CN30WW；说明主要列安全及提示信息更新，没有明确承诺修复本例，未执行刷写。
- [微软 WHEA 说明](https://learn.microsoft.com/windows-hardware/drivers/whea/hardware-errors-and-error-sources) 区分硬件/固件已纠正的错误与未纠正错误；本例事件仅作为排查依据，不推断某一条已纠正事件直接造成 JVM 崩溃。

## 可重跑入口

- [OpenJ9 探针](../../scripts/jvm_openj9_probe.py) 提取实际业务 JAR 中的 MyBatis，在无网络容器中运行 [Java 参数/SQL 校验](../../scripts/jvm/MyBatisJitProbe.java)。原 [C2 探针](../../scripts/jvm_c2_probe.py) 保留用于 HotSpot 比较。
- [导航验收](../../scripts/seer_navigation_acceptance.py) 已按 V30 四协议结构取导航版本和完成信息映射；只创建新的带前缀模拟应用，验证旧锁拦截后的占用释放；内部网络可通过显式 loopback `--control-url` 访问控制端。
- [编排验收](../../scripts/program_engine_deployment_acceptance.py) 覆盖参数、JS 控制流、子程序、暂停恢复、同应用串行、10 任务并发和第 11 个任务拒绝。实验数据仅在隔离数据库副本中创建。

## 经用户授权的睿频对照

用户明确批准一次 600 秒的整机对照。实验复制当前电源方案，只在副本上把交流/直流睿频值从 2 改为 0，计时后自动恢复原方案，原方案始终不被修改。没有管理员二进制导出权限，已保存完整参数文本和原方案 GUID。未刷 BIOS、未重启 Windows/WSL、未调整电压、未发送实车导航。

临时方案于 15:05:14 生效，15:15:19 自动还原并删除。原平衡方案及 AC/DC 睿频值 2/2 已核对恢复，未长期保留任何 CPU 调整。

同一 OpenJ9 后端于 15:05:28 启动，70 项保留与运行检查通过；关闭睿频期间 483.3 秒连续观测的 88 轮健康、前端代理、AGV/OPC UA 新鲜反馈全部通过，零自动重启、无 OOM。服务的 `jvm.compilation.time` 显示 `j9jit29` 已累计编译 63,138 ms，没有通过停用 JIT 获得通过。

恢复原方案后，于 15:15:31 再次启动同一容器，70 项保留检查再次通过；303.1 秒、56 轮观测全部通过，JIT 编译累计 26,338 ms，容器识别到 4 个可用 CPU。**正常频率下这次也没有复现**，因此不能认定睿频是唯一触发条件，也不能把临时降频当作已验证的长期修复。当时继续排查 WSL，后续升级及关闭结论见下文。

睿频对照结束时，后端 `openj9-20261113` 为 healthy，前端、PostgreSQL、Redis 运行，未发现场导航。只报告实际观测窗口内的可用状态，不承诺之后不会再次崩溃。[白名单实验结果](2026-11-13-jvm-cross-runtime-evidence.json) 保留原失败结果以及两次对照通过结果，未以通过覆盖失败。

用户随后明确授权 WSL 升级及 Docker/WSL 全局重启，并停止所有容器。15:44:44，官方更新器成功完成 WSL 2.4.13 → 3.0.5；Docker 已实际运行在 `6.18.58.1-microsoft-standard-WSL2`。升级前后的原 VHDX 大小、修改时间及首尾 1 MiB SHA256 一致；这是磁盘检查点，不是全盘备份或全盘哈希。未重启 Windows、未刷 BIOS，原电源方案和睿频 2/2 保持恢复。

新内核下，Temurin 与 OpenJ9 的隔离环境各通过 22 项编排及 13 项导航检查；10 个任务持续并发 180 秒，均无 OOM/重启，峰值 10 个应用占用。原 9 个持久卷已归档，原 13 个服务均恢复；正式 OpenJ9 后端 73 项数据/配置检查与 602.2 秒、111 轮健康及设备反馈观测通过，无 OOM/自动重启。用户随后确认升级后崩溃不再出现，并要求按已解决关闭任务。完整记录见 [WSL 维护记录](2026-11-13-wsl-maintenance.md)；具体底层缺陷未定位，不宣称已匹配到某项官方修复。

本轮 Python 语法检查与 Git 空白检查通过；技能同步检查通过。根目录 doctor 仍报告 8 个既有薄指针问题，位于其他项目及旧工作树，本轮未修改。
